package com.chavaillaz.appender.log4j.elastic;

import static com.chavaillaz.appender.log4j.elastic.ElasticsearchLogDelivery.isTooLarge;
import static com.chavaillaz.appender.log4j.elastic.ElasticsearchLogDelivery.toResult;
import static java.time.OffsetDateTime.now;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLServerSocket;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.core.bulk.FailureStoreStatus;
import co.elastic.clients.elasticsearch.core.bulk.OperationType;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.EntityDetails;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.http.Message;
import org.apache.hc.core5.http.URIScheme;
import org.apache.hc.core5.http.impl.bootstrap.HttpAsyncServer;
import org.apache.hc.core5.http.impl.io.DefaultBHttpServerConnection;
import org.apache.hc.core5.http.io.HttpRequestHandler;
import org.apache.hc.core5.http.io.entity.EntityTemplate;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.apache.hc.core5.http.nio.AsyncRequestConsumer;
import org.apache.hc.core5.http.nio.AsyncServerRequestHandler;
import org.apache.hc.core5.http.nio.entity.DiscardingEntityConsumer;
import org.apache.hc.core5.http.nio.support.AsyncResponseBuilder;
import org.apache.hc.core5.http.nio.support.BasicRequestConsumer;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.http.protocol.HttpCoreContext;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.http2.impl.nio.bootstrap.H2ServerBootstrap;
import org.apache.hc.core5.http2.ssl.H2ServerTlsStrategy;
import org.apache.hc.core5.io.CloseMode;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.status.StatusConsoleListener;
import org.apache.logging.log4j.status.StatusLogger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.chavaillaz.appender.DeliveryOptions;
import com.chavaillaz.appender.DocumentSizeEstimator;
import com.chavaillaz.appender.TransmissionResult;

@DisplayName("ElasticsearchLogDelivery")
class ElasticsearchLogDeliveryTest {

    private static final Map<String, Object> FIRST = Map.of("logmessage", "first");
    private static final Map<String, Object> SECOND = Map.of("logmessage", "second");
    private static final Map<String, Object> THIRD = Map.of("logmessage", "third");

    /**
     * A document holding itself, which cannot be written.
     */
    private static final Map<String, Object> CYCLIC = new HashMap<>();

    /**
     * A document whose writing fails with an error rather than an exception.
     */
    private static final Map<String, Object> OVERFLOWING = Map.of("values", (Iterable<?>) () -> {
        throw new StackOverflowError();
    });

    static {
        CYCLIC.put("self", CYCLIC);
    }

    private static BulkResponseItem indexed() {
        return BulkResponseItem.of(item -> item
                .operationType(OperationType.Create)
                .index("ha")
                .status(201));
    }

    private static BulkResponseItem rejected() {
        return BulkResponseItem.of(item -> item
                .operationType(OperationType.Create)
                .index("ha")
                .status(400)
                .error(error -> error
                        .type("document_parsing_exception")
                        .reason("failed to parse field [datetime]")));
    }

    private static BulkResponseItem conflicting() {
        return BulkResponseItem.of(item -> item
                .operationType(OperationType.Create)
                .index("ha")
                .status(409)
                .error(error -> error
                        .type("version_conflict_engine_exception")
                        .reason("version conflict, document already exists")));
    }

    private static BulkResponse response(boolean errors, BulkResponseItem... items) {
        return BulkResponse.of(response -> response
                .errors(errors)
                .took(1)
                .items(List.of(items)));
    }

    @Test
    @DisplayName("Reports a success when the cluster reports no error")
    void testSuccessWithoutErrors() {
        // When
        var result = toResult(List.of(FIRST, SECOND), response(false, indexed(), indexed()));

        // Then
        assertThat(result).isInstanceOf(TransmissionResult.Success.class);
    }

    @Test
    @DisplayName("Hands back only the documents rejected, as sent, with the reason given")
    void testPartialFailureRetriesOnlyTheRejectedDocuments() {
        // When
        var result = toResult(List.of(FIRST, SECOND, THIRD), response(true, indexed(), rejected(), indexed()));

        // Then: only the rejected document is handed back, as the very instance sent, with the reason given
        assertThat(result).isInstanceOf(TransmissionResult.PartialFailure.class);
        var partial = (TransmissionResult.PartialFailure<Map<String, Object>>) result;
        assertThat(partial.rejected()).singleElement().isSameAs(SECOND);
        assertThat(partial.cause())
                .isInstanceOf(ElasticsearchException.class)
                .hasMessageContaining("document_parsing_exception");
    }

    @Test
    @DisplayName("Reports a failure when every document is rejected")
    void testFailureWhenEveryDocumentIsRejected() {
        // When
        var result = toResult(List.of(FIRST, SECOND), response(true, rejected(), rejected()));

        // Then
        assertThat(result).isInstanceOf(TransmissionResult.Failure.class);
        assertThat(((TransmissionResult.Failure<Map<String, Object>>) result).cause())
                .isInstanceOf(ElasticsearchException.class);
    }

    @Test
    @DisplayName("Retries every document when the items answered do not match those sent")
    void testFailureWhenTheItemsDoNotMatchTheDocuments() {
        // When: fewer items than documents, which leaves no telling which one was indexed
        var result = toResult(List.of(FIRST, SECOND), response(true, rejected()));

        // Then: all of them are retried rather than some lost
        assertThat(result).isInstanceOf(TransmissionResult.Failure.class);
    }

    @Test
    @DisplayName("Does not send again a document the cluster holds already, under the identifier a pipeline gave it")
    void testDocumentCreatedAlreadyIsDelivered() {
        // When
        var result = toResult(List.of(FIRST, SECOND), response(true, indexed(), conflicting()));
        var withRejection = toResult(List.of(FIRST, SECOND, THIRD), response(true, rejected(), indexed(), conflicting()));

        // Then
        assertThat(result).isInstanceOf(TransmissionResult.Success.class);
        assertThat(((TransmissionResult.PartialFailure<Map<String, Object>>) withRejection).rejected()).containsExactly(FIRST);
    }

    @Test
    @DisplayName("Reports the documents the cluster put in a failure store, without sending them again")
    void testFailureStoreIsReported() {
        // Given: an answer without errors, as the cluster gives in that case
        BulkResponseItem stored = BulkResponseItem.of(item -> item
                .operationType(OperationType.Create)
                .index(".fs-logs")
                .status(201)
                .failureStore(FailureStoreStatus.Used));
        ByteArrayOutputStream status = new ByteArrayOutputStream();
        StatusConsoleListener listener = new StatusConsoleListener(Level.ERROR, new PrintStream(status));
        StatusLogger.getLogger().registerListener(listener);

        // When
        var result = toResult(List.of(FIRST, SECOND), response(false, indexed(), stored));
        StatusLogger.getLogger().removeListener(listener);

        // Then
        assertThat(result).isInstanceOf(TransmissionResult.Success.class);
        assertThat(status.toString()).contains("1 document(s)", ".fs-logs");
    }

    @Test
    @DisplayName("Counts the line of the action along with the document in its size")
    void testSizeCountsTheActionOfTheDocument() throws Exception {
        // Given
        ElasticsearchConfiguration configuration = ElasticsearchConfiguration.builder()
                .url("http://localhost:1")
                .index("logs")
                .build();
        ElasticsearchLogDelivery delivery = new ElasticsearchLogDelivery(configuration);

        // When
        long size = delivery.estimateDocumentSize(FIRST);

        // Then: the document, and the action preceding it, with the line feeds ending both lines
        assertThat(size).isEqualTo(DocumentSizeEstimator.estimate(FIRST) + "{\"create\":{\"_index\":\"logs\"}}".length() + 2);
        delivery.close();
    }

    @Test
    @DisplayName("Reports a failure when the cluster reports errors that no item names")
    void testFailureWhenNoItemNamesTheError() {
        // When
        var result = toResult(List.of(FIRST, SECOND), response(true, indexed(), indexed()));

        // Then
        assertThat(result).isInstanceOf(TransmissionResult.Failure.class);
    }

    @Test
    @DisplayName("Sends a request without a thread waiting for its answer")
    void testSendingDoesNotWaitForTheAnswer() throws Exception {
        ElasticsearchLogDelivery delivery;
        CompletableFuture<TransmissionResult<Map<String, Object>>> result;

        // Given: a server accepting connections and never answering
        try (ServerSocket server = new ServerSocket(0)) {
            ElasticsearchConfiguration configuration = ElasticsearchConfiguration.builder()
                    .url("http://localhost:" + server.getLocalPort())
                    .build();
            delivery = new ElasticsearchLogDelivery(configuration);

            // When
            long start = System.nanoTime();
            result = delivery.sendBulk(List.of(FIRST));
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

            // Then: the request is sent without any thread waiting for its answer
            assertThat(elapsed).isLessThan(Duration.ofSeconds(5));
            assertThat(result).isNotDone();
        }

        // Cleanup: the server gone first, the request failing rather than being left for the close to wait on
        assertThat(result).failsWithin(Duration.ofSeconds(10));
        delivery.close(Duration.ZERO);
    }

    @ParameterizedTest(name = "over HTTP/2: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("Ends a request the node never answers, closing its connection")
    void testRequestNeverAnsweredEnds(boolean http2, @TempDir Path directory) throws Exception {
        // Given: a node accepting requests without ever answering
        DeliveryOptions options = DeliveryOptions.builder()
                .transmissionTimeout(Duration.ofMillis(100))
                .build();
        String scheme = http2 ? "https" : "http";
        try (ServerSocket node = http2 ? listenToHttp2(FakeNode.createSslContext(directory, "localhost")) : new ServerSocket(0);
             ElasticsearchLogDelivery delivery = createDelivery(scheme + "://localhost:" + node.getLocalPort(), options)) {

            // When
            CompletableFuture<TransmissionResult<Map<String, Object>>> result = delivery.sendBulk(List.of(FIRST));

            // Then
            try (Socket connection = node.accept()) {
                awaitClose(connection);
            }
            assertThat(result).failsWithin(Duration.ofSeconds(10));
        }
    }

    @ParameterizedTest(name = "answering with {0}")
    @ValueSource(ints = {200, 503})
    @DisplayName("Ends the request of a transmission given up on, even once its answer has begun")
    void testRequestGivenUpOnEnds(int status) throws Exception {
        // Given: a node completing its first answer, then one without end over the same connection
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        HttpEntity endless = new EntityTemplate(ContentType.APPLICATION_JSON, output -> {
            begun.countDown();
            try {
                while (true) {
                    output.write(' ');
                    output.flush();
                    LockSupport.parkNanos(1_000_000);
                }
            } finally {
                closed.countDown();
            }
        });
        Iterator<HttpRequestHandler> answers = List.<HttpRequestHandler>of(
                (request, response, context) -> response.setEntity(FakeNode.SUCCESS),
                (request, response, context) -> {
                    response.setCode(status);
                    response.setEntity(endless);
                }).iterator();
        try (FakeNode node = new FakeNode((request, response, context) -> answers.next().handle(request, response, context));
             ElasticsearchLogDelivery delivery = createDelivery(node.url(), DeliveryOptions.defaults())) {
            assertThat(delivery.sendBulk(List.of(FIRST))).succeedsWithin(Duration.ofSeconds(10));
            CompletableFuture<TransmissionResult<Map<String, Object>>> result = delivery.sendBulk(List.of(SECOND));
            assertThat(begun.await(10, TimeUnit.SECONDS)).isTrue();

            // When: given up on, as the library does
            result.cancel(true);

            // Then: the node can no longer write its answer
            assertThat(closed.await(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    @DisplayName("Sends each request over a connection of its own, for one given up on to leave the others alone")
    void testConnectionIsNotShared(@TempDir Path directory) throws Exception {
        // Given: a node answering a first request over HTTP/2, which leaves a connection open, and no other one
        BlockingQueue<SocketAddress> connections = new LinkedBlockingQueue<>();
        HttpAsyncServer node = H2ServerBootstrap.bootstrap()
                .setCanonicalHostName("localhost")
                .setVersionPolicy(HttpVersionPolicy.FORCE_HTTP_2)
                .setTlsStrategy(new H2ServerTlsStrategy(FakeNode.createSslContext(directory, "localhost")))
                .register("*", new AsyncServerRequestHandler<Message<HttpRequest, Void>>() {

                    private final AtomicBoolean answered = new AtomicBoolean();

                    @Override
                    public AsyncRequestConsumer<Message<HttpRequest, Void>> prepare(HttpRequest request, EntityDetails entity,
                                                                                HttpContext context) {
                        return new BasicRequestConsumer<>(new DiscardingEntityConsumer<>());
                    }

                    @Override
                    public void handle(Message<HttpRequest, Void> request, ResponseTrigger trigger, HttpContext context)
                            throws HttpException, IOException {
                        connections.add(HttpCoreContext.cast(context).getEndpointDetails().getRemoteAddress());
                        if (answered.compareAndSet(false, true)) {
                            trigger.submitResponse(AsyncResponseBuilder.create(HttpStatus.SC_OK)
                                    .addHeader("X-Elastic-Product", "Elasticsearch")
                                    .setEntity("{\"errors\":false,\"took\":1,\"items\":[]}", ContentType.APPLICATION_JSON)
                                    .build(), context);
                        }
                    }

                })
                .create();
        node.start();
        InetSocketAddress address = (InetSocketAddress) node.listen(new InetSocketAddress(0), URIScheme.HTTPS).get().getAddress();
        try (ElasticsearchLogDelivery delivery = createDelivery("https://localhost:" + address.getPort(), DeliveryOptions.defaults())) {
            assertThat(delivery.sendBulk(List.of(FIRST))).succeedsWithin(Duration.ofSeconds(10));
            connections.take();

            // When
            delivery.sendBulk(List.of(SECOND));
            SocketAddress second = connections.poll(10, TimeUnit.SECONDS);
            delivery.sendBulk(List.of(THIRD));
            SocketAddress third = connections.poll(10, TimeUnit.SECONDS);

            // Then
            assertThat(third).isNotNull().isNotEqualTo(second);
        } finally {
            node.close(CloseMode.IMMEDIATE);
        }
    }

    @Test
    @DisplayName("Waits for a TLS handshake taking seconds")
    void testSlowHandshake(@TempDir Path directory) throws Exception {
        // Given: a node accepting a connection
        try (ServerSocket node = FakeNode.createSslContext(directory, "localhost").getServerSocketFactory().createServerSocket(0);
             ElasticsearchLogDelivery delivery = createDelivery("https://localhost:" + node.getLocalPort(), DeliveryOptions.defaults())) {
            delivery.sendBulk(List.of(FIRST));
            try (Socket connection = node.accept()) {

                // When: it begins the handshake later than the second the client of Elasticsearch waits by default
                Thread.sleep(3_000);

                // Then: the request comes once the handshake is over
                assertThat(connection.getInputStream().read()).isNotNegative();
            }
        }
    }

    @Test
    @DisplayName("Closes the connection of a transmission given up on while it opened")
    void testConnectionGivenUpOnEnds(@TempDir Path directory) throws Exception {
        // Given: a node accepting a connection, without beginning the TLS handshake
        try (ServerSocket node = FakeNode.createSslContext(directory, "localhost").getServerSocketFactory().createServerSocket(0);
             ElasticsearchLogDelivery delivery = createDelivery("https://localhost:" + node.getLocalPort(), DeliveryOptions.defaults())) {
            CompletableFuture<TransmissionResult<Map<String, Object>>> result = delivery.sendBulk(List.of(FIRST));
            try (Socket connection = node.accept()) {

                // When
                result.cancel(true);

                // Then: reading it completes the handshake first
                awaitClose(connection);
            }
        }
    }

    @ParameterizedTest(name = "over HTTP/2: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("Closes without giving a request in flight more time")
    void testCloseEndsTheRequestInFlight(boolean http2, @TempDir Path directory) throws Exception {
        // Given: a node never answering the request it received
        String scheme = http2 ? "https" : "http";
        try (ServerSocket node = http2 ? listenToHttp2(FakeNode.createSslContext(directory, "localhost")) : new ServerSocket(0);
             ElasticsearchLogDelivery delivery = createDelivery(scheme + "://localhost:" + node.getLocalPort(), DeliveryOptions.defaults())) {
            delivery.sendBulk(List.of(FIRST));
            try (Socket connection = node.accept()) {
                assertThat(connection.getInputStream().read()).isNotNegative();

                // When
                long start = System.nanoTime();
                delivery.close(Duration.ZERO);
                Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

                // Then: before the five seconds HttpClient gives it by itself
                assertThat(elapsed).isLessThan(Duration.ofSeconds(5));
            }
        }
    }

    @ParameterizedTest(name = "for {0}, trusting any: {1}")
    @CsvSource({
            "localhost, false, true",
            "other.example, false, false",
            "other.example, true, true"
    })
    @DisplayName("Refuses a certificate naming another host, unless told to trust any")
    void testHostNameIsVerifiedUnlessTrusted(String host, boolean trusted, boolean accepted, @TempDir Path directory)
            throws Exception {
        // Given: a node on this machine whose certificate, naming that host, the JVM trusts
        SSLContext sslContext = FakeNode.createSslContext(directory, host);
        HttpRequestHandler handler = (request, response, context) -> response.setEntity(FakeNode.SUCCESS);
        SSLContext initial = SSLContext.getDefault();
        SSLContext.setDefault(sslContext);
        try (FakeNode node = new FakeNode(handler, sslContext);
             ElasticsearchLogDelivery delivery = new ElasticsearchLogDelivery(ElasticsearchConfiguration.builder()
                     .url(node.url())
                     .urlTrusted(trusted)
                     .build())) {

            // When
            CompletableFuture<TransmissionResult<Map<String, Object>>> result = delivery.sendBulk(List.of(FIRST));

            // Then: refused by HttpClient itself, the JDK raising another exception
            if (accepted) {
                assertThat(result).succeedsWithin(Duration.ofSeconds(10));
            } else {
                assertThat(result).failsWithin(Duration.ofSeconds(10))
                        .withThrowableThat()
                        .havingRootCause()
                        .isInstanceOf(SSLPeerUnverifiedException.class);
            }
        } finally {
            SSLContext.setDefault(initial);
        }
    }

    @Test
    @DisplayName("Sends as many requests at once as the delivery options allow")
    void testRequestsSentAtOnce() throws Exception {
        // Given: a node answering once it received all of them, more than the client opens connections by default
        int transmissions = 12;
        Phaser received = new Phaser(transmissions);
        HttpRequestHandler handler = (request, response, context) -> {
            received.arriveAndAwaitAdvance();
            response.setEntity(FakeNode.SUCCESS);
        };
        DeliveryOptions options = DeliveryOptions.builder()
                .maxConcurrentTransmissions(transmissions)
                .build();
        try (FakeNode node = new FakeNode(handler);
             ElasticsearchLogDelivery delivery = createDelivery(node.url(), options)) {

            // When
            CompletableFuture<?>[] results = Stream.generate(() -> delivery.sendBulk(List.of(FIRST)))
                    .limit(transmissions)
                    .toArray(CompletableFuture[]::new);

            // Then
            assertThat(CompletableFuture.allOf(results)).succeedsWithin(Duration.ofSeconds(10));
        }
    }

    @Test
    @DisplayName("Announces the length of a request, for the cluster to refuse one too large without reading it")
    void testRequestAnnouncesItsLength() throws Exception {
        // Given
        AtomicLong announced = new AtomicLong();
        AtomicReference<String> received = new AtomicReference<>();
        HttpRequestHandler handler = (request, response, context) -> {
            announced.set(request.getEntity().getContentLength());
            received.set(EntityUtils.toString(request.getEntity(), 1 << 20));
            response.setEntity(FakeNode.SUCCESS);
        };
        try (FakeNode node = new FakeNode(handler);
             ElasticsearchLogDelivery delivery = createDelivery(node.url(), DeliveryOptions.defaults())) {

            // When
            assertThat(delivery.sendBulk(List.of(FIRST, SECOND))).succeedsWithin(Duration.ofSeconds(10));

            // Then
            assertThat(received.get())
                    .endsWith("{\"logmessage\":\"second\"}\n")
                    .hasSize(announced.intValue());
        }
    }

    @ParameterizedTest(name = "{1} for \"{0}\"")
    @CsvSource({
            "'', /_bulk",
            "/, /_bulk",
            "/search, /search/_bulk",
            "/search/, /search/_bulk"
    })
    @DisplayName("Sends the requests under the path of the address, if any")
    void testPathOfTheAddress(String path, String expected) throws Exception {
        // Given
        AtomicReference<String> received = new AtomicReference<>();
        HttpRequestHandler handler = (request, response, context) -> {
            received.set(request.getPath());
            response.setEntity(FakeNode.SUCCESS);
        };
        try (FakeNode node = new FakeNode(handler);
             ElasticsearchLogDelivery delivery = createDelivery(node.url() + path, DeliveryOptions.defaults())) {

            // When
            assertThat(delivery.sendBulk(List.of(FIRST))).succeedsWithin(Duration.ofSeconds(10));

            // Then
            assertThat(received).hasValue(expected);
        }
    }

    @Test
    @DisplayName("Leaves it to the library to send a refused request again")
    void testRefusedRequestIsSentOnce() throws Exception {
        // Given: a node refusing every request for now
        AtomicInteger requests = new AtomicInteger();
        HttpRequestHandler handler = (request, response, context) -> {
            requests.incrementAndGet();
            response.setCode(HttpStatus.SC_TOO_MANY_REQUESTS);
        };
        try (FakeNode node = new FakeNode(handler);
             ElasticsearchLogDelivery delivery = createDelivery(node.url(), DeliveryOptions.defaults())) {

            // When
            CompletableFuture<TransmissionResult<Map<String, Object>>> result = delivery.sendBulk(List.of(FIRST, SECOND));

            // Then
            assertThat(result).failsWithin(Duration.ofSeconds(10));
            assertThat(requests).hasValue(1);
        }
    }

    @ParameterizedTest(name = "answering {0}")
    @CsvSource(delimiter = '|', value = {
            "application/json | {\"error\": {\"type\": \"content_too_long_exception\"}, \"status\": 413}",
            "text/html | <html>413 Request Entity Too Large</html>"
    })
    @DisplayName("Sends a request refused because of its size again in halves, be it by the cluster or by a proxy")
    void testRequestTooLargeIsSentInHalves(String contentType, String answer) throws Exception {
        // Given: a node not accepting both documents at once
        List<String> accepted = new CopyOnWriteArrayList<>();
        HttpRequestHandler handler = (request, response, context) -> {
            String body = EntityUtils.toString(request.getEntity(), 1 << 20);
            if (body.contains("first") && body.contains("second")) {
                response.setCode(HttpStatus.SC_REQUEST_TOO_LONG);
                response.setEntity(new StringEntity(answer, ContentType.create(contentType)));
            } else {
                accepted.add(body);
                response.setEntity(FakeNode.SUCCESS);
            }
        };
        try (FakeNode node = new FakeNode(handler);
             ElasticsearchLogDelivery delivery = createDelivery(node.url(), DeliveryOptions.defaults())) {

            // When
            CompletableFuture<TransmissionResult<Map<String, Object>>> result = delivery.sendBulk(List.of(FIRST, SECOND));

            // Then
            assertThat(result).succeedsWithin(Duration.ofSeconds(10)).isEqualTo(TransmissionResult.success());
            assertThat(accepted).satisfiesExactly(
                    body -> assertThat(body).contains("first"),
                    body -> assertThat(body).contains("second"));
        }
    }

    @Test
    @DisplayName("Sends a request again in halves when the connection is closed along with its refusal")
    void testRequestCutShortIsSentInHalves() throws Exception {
        // Given: 8 MB for a node accepting 1 MiB, which closes the connection without reading the rest
        List<Map<String, Object>> documents = Collections.nCopies(80, Map.of("logmessage", "x".repeat(100_000)));
        try (ServerSocket node = new ServerSocket(0);
             ElasticsearchLogDelivery delivery = createDelivery("http://localhost:" + node.getLocalPort(), DeliveryOptions.defaults())) {
            Thread.startVirtualThread(() -> acceptSmallRequests(node, 1 << 20));

            // When
            CompletableFuture<TransmissionResult<Map<String, Object>>> result = delivery.sendBulk(documents);

            // Then: whether the client reads the refusal, or first fails to send the rest
            assertThat(result).succeedsWithin(Duration.ofSeconds(30)).isEqualTo(TransmissionResult.success());
        }
    }

    @Test
    @DisplayName("Refuses the documents that cannot be written on their own, sending the others")
    void testUnwritableDocumentsAreRefusedAlone() throws Exception {
        // Given
        List<String> received = new CopyOnWriteArrayList<>();
        HttpRequestHandler handler = (request, response, context) -> {
            received.add(EntityUtils.toString(request.getEntity(), 1 << 20));
            response.setEntity(FakeNode.SUCCESS);
        };
        try (FakeNode node = new FakeNode(handler);
             ElasticsearchLogDelivery delivery = createDelivery(node.url(), DeliveryOptions.defaults())) {

            // When
            var result = delivery.sendBulk(List.of(OVERFLOWING, FIRST, CYCLIC, SECOND)).get(10, TimeUnit.SECONDS);

            // Then: the others in a single request, as usual
            assertThat(result).isInstanceOf(TransmissionResult.PartialFailure.class);
            var partial = (TransmissionResult.PartialFailure<Map<String, Object>>) result;
            assertThat(partial.rejected()).containsExactly(OVERFLOWING, CYCLIC);
            assertThat(partial.cause()).isInstanceOf(StackOverflowError.class);
            assertThat(received).singleElement().asString().contains("first", "second");
        }
    }

    @Test
    @DisplayName("Hands back the documents the cluster refuses along with those that cannot be written")
    void testUnwritableDocumentsAmongRefusedOnes() throws Exception {
        // Given: a node refusing the second of the others, then both of them
        String created = "{\"create\": {\"_index\": \"ha\", \"status\": 201}}";
        String refused = "{\"create\": {\"_index\": \"ha\", \"status\": 400, \"error\": {\"type\": \"document_parsing_exception\"}}}";
        Iterator<String> items = List.of(created + "," + refused, refused + "," + refused).iterator();
        HttpRequestHandler handler = (request, response, context) -> response.setEntity(new StringEntity(
                "{\"errors\": true, \"took\": 1, \"items\": [" + items.next() + "]}", ContentType.APPLICATION_JSON));
        try (FakeNode node = new FakeNode(handler);
             ElasticsearchLogDelivery delivery = createDelivery(node.url(), DeliveryOptions.defaults())) {

            // When
            var partly = delivery.sendBulk(List.of(CYCLIC, FIRST, SECOND)).get(10, TimeUnit.SECONDS);
            var altogether = delivery.sendBulk(List.of(CYCLIC, FIRST, SECOND)).get(10, TimeUnit.SECONDS);

            // Then
            assertThat(((TransmissionResult.PartialFailure<Map<String, Object>>) partly).rejected()).containsExactly(CYCLIC, SECOND);
            assertThat(altogether).isInstanceOf(TransmissionResult.Failure.class);
        }
    }

    @Test
    @DisplayName("Ends the request of the others once their transmission is given up on")
    void testRequestWithoutUnwritableDocumentsEnds() throws Exception {
        // Given: a node never answering
        try (ServerSocket node = new ServerSocket(0);
             ElasticsearchLogDelivery delivery = createDelivery("http://localhost:" + node.getLocalPort(), DeliveryOptions.defaults())) {
            node.setSoTimeout(10_000);
            CompletableFuture<TransmissionResult<Map<String, Object>>> result = delivery.sendBulk(List.of(CYCLIC, FIRST));
            try (Socket connection = node.accept()) {

                // When
                result.cancel(true);

                // Then
                awaitClose(connection);
            }
        }
    }

    @Test
    @DisplayName("Takes a connection closed as a request is being sent for a refusal because of its size")
    void testConnectionClosedAsARequestIsSent() {
        // Given: the failures of the JDK, writing to a connection the node closed, and reading from it
        IOException sending = new IOException("Broken pipe");
        IOException waiting = new SocketException("Connection reset");

        // When / Then
        assertThat(isTooLarge(sending)).isTrue();
        assertThat(isTooLarge(waiting)).isFalse();
    }

    @Test
    @DisplayName("Sends the requests on threads letting the JVM exit")
    void testThreadsOfTheClientAreDaemons() throws Exception {
        // Given
        try (FakeNode node = new FakeNode((request, response, context) -> response.setEntity(FakeNode.SUCCESS));
             ElasticsearchLogDelivery delivery = createDelivery(node.url(), DeliveryOptions.defaults())) {

            // When
            assertThat(delivery.sendBulk(List.of(FIRST))).succeedsWithin(Duration.ofSeconds(10));

            // Then
            assertThat(Thread.getAllStackTraces().keySet())
                    .filteredOn(thread -> thread.getName().contains("elasticsearch-"))
                    .isNotEmpty()
                    .allMatch(Thread::isDaemon);
        }
    }

    @Test
    @DisplayName("Sends the next requests once the threads of its client ended")
    void testClientIsReplacedOnceItsThreadsEnded() throws Exception {
        // Given
        try (FakeNode node = new FakeNode((request, response, context) -> response.setEntity(FakeNode.SUCCESS));
             ElasticsearchLogDelivery delivery = createDelivery(node.url(), DeliveryOptions.defaults())) {
            assertThat(delivery.sendBulk(List.of(FIRST))).succeedsWithin(Duration.ofSeconds(10));

            // When: as with an OutOfMemoryError the application survives, leaving out the idle one that started them
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (thread.getName().startsWith(ElasticsearchUtils.THREAD_PREFIX) && thread.getState() == Thread.State.RUNNABLE) {
                    thread.interrupt();
                    thread.join(10_000);
                }
            }

            // Then
            assertThat(delivery.sendBulk(List.of(SECOND))).succeedsWithin(Duration.ofSeconds(10))
                    .isEqualTo(TransmissionResult.success());
        }
    }

    @Test
    @DisplayName("Names the index after the date of the event, whenever it is sent")
    void testIndexIsNamedAfterTheDateOfTheEvent() throws Exception {
        // Given: a daily index, and an event of a day long gone
        ElasticsearchLogDelivery delivery = new ElasticsearchLogDelivery(dailyIndexConfiguration());

        // When
        String index = delivery.indexOf(Map.of("datetime", "2020-01-15T12:00:00.000Z"));

        // Then: the day of the event, whenever it is sent
        assertThat(index).isEqualTo("logs-2020.01.15");
        delivery.close();
    }

    @Test
    @DisplayName("Names the index after the day a document is sent when its date cannot be read")
    void testIndexOfADocumentWithoutItsDateIsTheOneOfTheDayItIsSent() throws Exception {
        // Given
        ElasticsearchLogDelivery delivery = new ElasticsearchLogDelivery(dailyIndexConfiguration());

        // When: no date, or one in a format of its own
        String withoutDate = delivery.indexOf(Map.of("logmessage", "first"));
        String withOtherDate = delivery.indexOf(Map.of("datetime", "15/01/2020"));

        // Then
        String today = "logs" + now().format(DateTimeFormatter.ofPattern("-yyyy.MM.dd"));
        assertThat(withoutDate).isEqualTo(today);
        assertThat(withOtherDate).isEqualTo(today);
        delivery.close();
    }

    private static ElasticsearchLogDelivery createDelivery(String url, DeliveryOptions options) {
        return new ElasticsearchLogDelivery(ElasticsearchConfiguration.builder()
                .url(url)
                .urlTrusted(true)
                .deliveryOptions(options)
                .build());
    }

    /**
     * Listens to HTTP/2 connections, over TLS.
     *
     * @param sslContext The SSL context with the certificate to present
     * @return The server socket, on a free port
     * @throws IOException If it cannot listen
     */
    private static ServerSocket listenToHttp2(SSLContext sslContext) throws IOException {
        SSLServerSocket server = (SSLServerSocket) sslContext.getServerSocketFactory().createServerSocket(0);
        SSLParameters parameters = server.getSSLParameters();
        parameters.setApplicationProtocols(new String[]{"h2"});
        server.setSSLParameters(parameters);
        return server;
    }

    /**
     * Answers requests, one per connection, which it closes at once: those of up to a given size with a success, and
     * the others with a refusal, the rest of them unread.
     *
     * @param node  The server socket to answer the requests of, until it is closed
     * @param limit The size to accept in bytes
     */
    private static void acceptSmallRequests(ServerSocket node, int limit) {
        while (!node.isClosed()) {
            try (DefaultBHttpServerConnection connection = new DefaultBHttpServerConnection(null, null)) {
                connection.bind(node.accept());
                ClassicHttpRequest request = connection.receiveRequestHeader();
                connection.receiveRequestEntity(request);
                boolean accepted = request.getEntity().getContent().readNBytes(limit + 1).length <= limit;

                ClassicHttpResponse response = new BasicClassicHttpResponse(accepted ? HttpStatus.SC_OK : HttpStatus.SC_REQUEST_TOO_LONG);
                response.setEntity(accepted ? FakeNode.SUCCESS : new StringEntity(""));
                response.setHeader("X-Elastic-Product", "Elasticsearch");
                response.setHeader(HttpHeaders.CONNECTION, "close");
                response.setHeader(HttpHeaders.CONTENT_TYPE, response.getEntity().getContentType());
                response.setHeader(HttpHeaders.CONTENT_LENGTH, response.getEntity().getContentLength());
                connection.sendResponseHeader(response);
                connection.sendResponseEntity(response);
            } catch (HttpException | IOException e) {
                // The client is gone, or the test over
            }
        }
    }

    /**
     * Reads a connection until the client closes it, whatever the way it does.
     *
     * @param connection The connection to read
     * @throws IOException If the client leaves it open for 10 seconds
     */
    private static void awaitClose(Socket connection) throws IOException {
        connection.setSoTimeout(10_000);
        try {
            connection.getInputStream().readAllBytes();
        } catch (SocketTimeoutException e) {
            throw e;
        } catch (IOException e) {
            // Closed by a reset, or before the end of the TLS handshake
        }
    }

    private static ElasticsearchConfiguration dailyIndexConfiguration() {
        return ElasticsearchConfiguration.builder()
                .url("http://localhost:1")
                .index("logs")
                .indexSuffix(DateTimeFormatter.ofPattern("-yyyy.MM.dd"))
                .build();
    }

}
