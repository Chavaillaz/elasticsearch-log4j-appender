package com.chavaillaz.appender.log4j.elastic;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.EntityDetails;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.http.URIScheme;
import org.apache.hc.core5.http.impl.BasicEntityDetails;
import org.apache.hc.core5.http.impl.bootstrap.HttpAsyncServer;
import org.apache.hc.core5.http.message.BasicHttpResponse;
import org.apache.hc.core5.http.nio.AsyncServerExchangeHandler;
import org.apache.hc.core5.http.nio.CapacityChannel;
import org.apache.hc.core5.http.nio.DataStreamChannel;
import org.apache.hc.core5.http.nio.ResponseChannel;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.http2.impl.nio.bootstrap.H2ServerBootstrap;
import org.apache.hc.core5.http2.ssl.H2ServerTlsStrategy;
import org.apache.hc.core5.io.CloseMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("EarlyAnswer")
class EarlyAnswerTest {

    @ParameterizedTest(name = "with a body: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("Fails a request refused over HTTP/2 before it is sent in full, giving its connection back")
    void testRequestRefusedOverHttp2BeforeItsEnd(boolean body, @TempDir Path directory) throws Exception {
        // Given
        HttpAsyncServer proxy = H2ServerBootstrap.bootstrap()
                .setCanonicalHostName("localhost")
                .setVersionPolicy(HttpVersionPolicy.FORCE_HTTP_2)
                .setTlsStrategy(new H2ServerTlsStrategy(FakeNode.createSslContext(directory, "localhost")))
                .register("*", () -> new Refusal(body))
                .create();
        proxy.start();
        InetSocketAddress address = (InetSocketAddress) proxy.listen(new InetSocketAddress(0), URIScheme.HTTPS).get().getAddress();
        try (ElasticsearchLogDelivery delivery = new ElasticsearchLogDelivery(ElasticsearchConfiguration.builder()
                .url("https://localhost:" + address.getPort())
                .urlTrusted(true)
                .build())) {

            // When: more than the 64 KiB the client sends before the proxy lets it go on, its refusal coming first, in
            // more requests than the client opens connections
            CompletableFuture<?>[] results = Stream
                    .generate(() -> delivery.sendBulk(List.of(Map.of("logmessage", "x".repeat(200_000)))))
                    .limit(12)
                    .toArray(CompletableFuture[]::new);

            // Then
            assertThat(CompletableFuture.allOf(results)).failsWithin(Duration.ofSeconds(10))
                    .withThrowableThat()
                    .withMessageContaining("413");
        } finally {
            proxy.close(CloseMode.IMMEDIATE);
        }
    }

    /**
     * Refuses a request as soon as it begins, and ends the body of its answer, if any, once the client ended the
     * request.
     */
    private static final class Refusal implements AsyncServerExchangeHandler {

        private final boolean body;
        private DataStreamChannel answer;

        private Refusal(boolean body) {
            this.body = body;
        }

        @Override
        public void handleRequest(HttpRequest request, EntityDetails entity, ResponseChannel channel, HttpContext context)
                throws HttpException, IOException {
            channel.sendResponse(new BasicHttpResponse(HttpStatus.SC_REQUEST_TOO_LONG),
                    body ? new BasicEntityDetails(-1, ContentType.TEXT_HTML) : null, context);
        }

        @Override
        public void produce(DataStreamChannel channel) {
            answer = channel;
        }

        @Override
        public int available() {
            return 0;
        }

        @Override
        public void updateCapacity(CapacityChannel channel) throws IOException {
            channel.update(Integer.MAX_VALUE);
        }

        @Override
        public void consume(ByteBuffer data) {
            data.position(data.limit());
        }

        @Override
        public void streamEnd(List<? extends Header> trailers) throws IOException {
            if (body) {
                answer.endStream();
            }
        }

        @Override
        public void failed(Exception cause) {
            // Nothing left to answer
        }

        @Override
        public void releaseResources() {
            // Nothing to release
        }

    }

}
