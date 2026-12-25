package com.chavaillaz.appender.log4j.elastic;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import org.apache.hc.core5.util.Timeout;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.chavaillaz.appender.TransmissionResult;

@DisplayName("RequestSplitting")
class RequestSplittingTest {

    private static final Exception TOO_LARGE = new IOException("413");

    /**
     * The documents of each request sent.
     */
    private final List<List<String>> requests = new ArrayList<>();

    /**
     * The current time, which only a test moves on.
     */
    private Duration now = Duration.ZERO;

    @Test
    @DisplayName("Sends the halves of a request refused for its size, in order, down to what is accepted")
    void testHalvesAreSentInOrder() {
        // Given: a cluster accepting two documents at most
        Function<List<String>, CompletableFuture<TransmissionResult<String>>> cluster = documents ->
                documents.size() > 2 ? failedFuture(TOO_LARGE) : completedFuture(TransmissionResult.success());

        // When
        var result = send(List.of("a", "b", "c", "d", "e"), cluster);

        // Then
        assertThat(result).isCompletedWithValue(TransmissionResult.success());
        assertThat(requests).containsExactly(
                List.of("a", "b", "c", "d", "e"),
                List.of("a", "b"),
                List.of("c", "d", "e"),
                List.of("c"),
                List.of("d", "e"));
    }

    @Test
    @DisplayName("Hands back the documents refused in every half, with the reason of the first")
    void testRefusedDocumentsAreHandedBack() {
        // Given: a cluster refusing b for its size, and d for another reason
        Function<List<String>, CompletableFuture<TransmissionResult<String>>> cluster = documents -> {
            if (documents.contains("b")) {
                return failedFuture(TOO_LARGE);
            }
            return completedFuture(documents.contains("d")
                    ? TransmissionResult.partialFailure(List.of("d"), new IOException("400"))
                    : TransmissionResult.success());
        };

        // When
        var result = send(List.of("a", "b", "c", "d"), cluster);

        // Then
        assertThat(result).isCompletedWithValue(TransmissionResult.partialFailure(List.of("b", "d"), TOO_LARGE));
    }

    @Test
    @DisplayName("Hands back every document of a request whose failure names none")
    void testFailureNamingNoDocument() {
        // Given
        TransmissionResult<String> failure = TransmissionResult.failure(new IOException("400"));

        // When
        var result = send(List.of("a", "b"), documents -> completedFuture(failure));

        // Then
        assertThat(result).isCompletedWithValue(failure);
    }

    @Test
    @DisplayName("Ends the request in flight and begins no other once given up on")
    void testNothingIsSentOnceGivenUpOn() {
        // Given: a cluster refusing the request, then not answering its first half
        CompletableFuture<TransmissionResult<String>> unanswered = new CompletableFuture<>();
        Iterator<CompletableFuture<TransmissionResult<String>>> answers =
                List.of(CompletableFuture.<TransmissionResult<String>>failedFuture(TOO_LARGE), unanswered).iterator();
        var result = send(List.of("a", "b"), documents -> answers.next());

        // When
        result.cancel(true);

        // Then
        assertThat(unanswered).isCancelled();
        assertThat(requests).containsExactly(List.of("a", "b"), List.of("a"));
    }

    @Test
    @DisplayName("Begins no other request once one fails for another reason than its size")
    void testNothingIsSentOnceARequestFails() {
        // Given: a cluster gone once it refused the request
        IOException gone = new IOException("Connection refused");
        Function<List<String>, CompletableFuture<TransmissionResult<String>>> cluster = documents ->
                failedFuture(documents.size() > 2 ? TOO_LARGE : gone);

        // When
        var result = send(List.of("a", "b", "c", "d"), cluster);

        // Then
        assertThat(result).isCompletedWithValue(TransmissionResult.failure(gone));
        assertThat(requests).containsExactly(List.of("a", "b", "c", "d"), List.of("a", "b"));
    }

    @Test
    @DisplayName("Hands back what a request would not deliver in time, judging by the last one")
    void testNothingIsSentWithoutTimeForIt() {
        // Given: a cluster accepting a document at a time, in 25 of the 60 seconds there are
        Function<List<String>, CompletableFuture<TransmissionResult<String>>> cluster = documents -> {
            if (documents.size() > 1) {
                return failedFuture(TOO_LARGE);
            }
            now = now.plusSeconds(25);
            return completedFuture(TransmissionResult.success());
        };

        // When
        var result = send(List.of("a", "b", "c", "d"), cluster);

        // Then
        assertThat(result).isCompletedWithValue(TransmissionResult.partialFailure(List.of("c", "d"), TOO_LARGE));
        assertThat(requests).containsExactly(List.of("a", "b", "c", "d"), List.of("a", "b"), List.of("a"), List.of("b"));
    }

    private CompletableFuture<TransmissionResult<String>> send(List<String> documents,
                                                               Function<List<String>, CompletableFuture<TransmissionResult<String>>> cluster) {
        return new RequestSplitting<>(documents, part -> {
            requests.add(part);
            return cluster.apply(part);
        }, TOO_LARGE::equals, Timeout.ofMinutes(1), () -> now.toNanos()).send();
    }

}
