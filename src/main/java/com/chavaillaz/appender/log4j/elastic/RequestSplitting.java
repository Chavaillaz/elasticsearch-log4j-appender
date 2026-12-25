package com.chavaillaz.appender.log4j.elastic;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import org.apache.hc.core5.util.Timeout;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.status.StatusLogger;
import org.jspecify.annotations.Nullable;

import com.chavaillaz.appender.TransmissionResult;

/**
 * Sends documents in one request or, once it proves too large, in two, one after the other, each with half of them,
 * and so on down to a single document.
 * <p>
 * The library gives them the time of a single transmission, past which it sends every document again, those accepted
 * meanwhile included. All of them therefore have the time a single request has to be answered: the documents of one
 * which would not be over by then, judging by the last one, are handed back along with those refused, for the library
 * to send them again later. So are the ones left as soon as a request fails for another reason, a node gone meanwhile
 * for instance, which the next requests would only meet in turn.
 *
 * @param <T> The type of document
 */
final class RequestSplitting<T> {

    /**
     * The status logger of Log4j2 rather than an application logger, which would feed what it reports back into the
     * appender.
     */
    private static final Logger log = StatusLogger.getLogger();

    private final List<T> documents;
    private final Function<List<T>, CompletableFuture<TransmissionResult<T>>> transport;
    private final Predicate<Throwable> tooLarge;
    private final long timeoutNanos;
    private final LongSupplier nanoTime;
    private final long startNanos;

    /**
     * The outcome of all the requests, which the library cancels to give up on them.
     */
    private final CompletableFuture<TransmissionResult<T>> transmission = new CompletableFuture<>();

    /**
     * The time the last request took to be answered, those refused because of their size aside.
     */
    private long answerNanos;

    /**
     * Whether a request failed for another reason than its size.
     */
    private boolean failed;

    /**
     * The documents refused so far, in their order.
     */
    private final List<T> rejected = new ArrayList<>();

    /**
     * The reason why the first of them was refused.
     */
    private @Nullable Throwable cause;

    /**
     * Creates what sends documents once.
     *
     * @param documents The documents to send
     * @param transport Sends documents in one request, which the cancellation of the future it returns ends
     * @param tooLarge  Tells whether a request failed because of its size
     * @param timeout   The time a request has to be answered
     * @param nanoTime  The source of the current time, {@link System#nanoTime()}
     */
    RequestSplitting(List<T> documents, Function<List<T>, CompletableFuture<TransmissionResult<T>>> transport,
                     Predicate<Throwable> tooLarge, Timeout timeout, LongSupplier nanoTime) {
        this.documents = documents;
        this.transport = transport;
        this.tooLarge = tooLarge;
        this.timeoutNanos = timeout.toNanoseconds();
        this.nanoTime = nanoTime;
        this.startNanos = nanoTime.getAsLong();
    }

    /**
     * Sends the documents.
     *
     * @return The future of the outcome, whose cancellation ends the request in flight, no other beginning
     */
    CompletableFuture<TransmissionResult<T>> send() {
        send(documents).whenComplete((sent, failure) -> {
            if (failure != null) {
                transmission.completeExceptionally(failure);
            } else if (rejected.isEmpty()) {
                transmission.complete(TransmissionResult.success());
            } else {
                transmission.complete(rejected.size() == documents.size()
                        ? TransmissionResult.failure(cause)
                        : TransmissionResult.partialFailure(rejected, cause));
            }
        });
        return transmission;
    }

    /**
     * Sends some of the documents in one request, or in halves once it is refused because of its size.
     *
     * @param part The documents to send
     * @return The future of the last answer, failing when the only request does
     */
    private CompletableFuture<Void> send(List<T> part) {
        long begun = nanoTime.getAsLong();
        CompletableFuture<TransmissionResult<T>> request = transport.apply(part);
        transmission.whenComplete((result, failure) -> request.cancel(true));
        return request
                .thenAccept(result -> {
                    answerNanos = nanoTime.getAsLong() - begun;
                    if (result instanceof TransmissionResult.PartialFailure<T> partial) {
                        reject(partial.rejected(), partial.cause());
                    } else if (result instanceof TransmissionResult.Failure<T> failure) {
                        reject(part, failure.cause());
                    }
                })
                .exceptionallyCompose(failure -> {
                    Throwable reason = failure.getCause();
                    if (part.size() == 1 || !tooLarge.test(reason)) {
                        return failedFuture(reason);
                    }
                    if (part == documents) {
                        log.warn("A request of {} document(s) seems too large, sending them in smaller ones, which a "
                                + "lower MaxRequestBytes avoids: {}", documents.size(), reason.getMessage());
                    }
                    int half = part.size() / 2;
                    return sendHalf(part.subList(0, half), reason)
                            .thenCompose(sent -> sendHalf(part.subList(half, part.size()), reason));
                });
    }

    /**
     * Sends half of the documents of a refused request, unless given up on, once another failed, or for lack of time.
     *
     * @param half    The documents to send
     * @param refusal The reason why the request was refused
     * @return The future of the last answer
     */
    private CompletableFuture<Void> sendHalf(List<T> half, Throwable refusal) {
        if (failed || transmission.isDone() || nanoTime.getAsLong() - startNanos + answerNanos >= timeoutNanos) {
            reject(half, refusal);
            return completedFuture(null);
        }
        return send(half).exceptionally(failure -> {
            failed |= !tooLarge.test(failure.getCause());
            reject(half, failure.getCause());
            return null;
        });
    }

    private void reject(List<T> refused, @Nullable Throwable reason) {
        if (rejected.isEmpty()) {
            cause = reason;
        }
        rejected.addAll(refused);
    }

}
