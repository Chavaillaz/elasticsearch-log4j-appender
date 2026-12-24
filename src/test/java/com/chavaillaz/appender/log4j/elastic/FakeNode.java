package com.chavaillaz.appender.log4j.elastic;

import java.io.IOException;
import java.nio.file.Path;
import javax.net.ssl.SSLContext;

import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.impl.bootstrap.HttpServer;
import org.apache.hc.core5.http.impl.bootstrap.ServerBootstrap;
import org.apache.hc.core5.http.io.HttpRequestHandler;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.ssl.SSLContexts;

/**
 * A node of Elasticsearch answering each request as a test tells it to, which a cluster cannot be told.
 */
final class FakeNode implements AutoCloseable {

    /**
     * The answer to a bulk request without any error.
     */
    static final HttpEntity SUCCESS =
            new StringEntity("{\"errors\":false,\"took\":1,\"items\":[]}", ContentType.APPLICATION_JSON);

    private final HttpServer server;

    /**
     * Starts a node on a free port of this machine.
     *
     * @param handler Answers the requests, each connection having a thread of its own
     * @throws IOException If the node cannot listen
     */
    FakeNode(HttpRequestHandler handler) throws IOException {
        this.server = ServerBootstrap.bootstrap()
                // Its own name otherwise, refusing the requests for localhost on a machine with another one
                .setCanonicalHostName("localhost")
                .register("*", (request, response, context) -> {
                    // Without which the client refuses any answer
                    response.setHeader("X-Elastic-Product", "Elasticsearch");
                    handler.handle(request, response, context);
                })
                .create();
        this.server.start();
    }

    /**
     * Creates an SSL context with a certificate of its own for this machine, which it trusts as well.
     *
     * @param directory The directory to create the certificate in
     * @return The SSL context
     * @throws Exception If the certificate cannot be created or read
     */
    static SSLContext createSslContext(Path directory) throws Exception {
        Path keyStore = directory.resolve("node.p12");
        String password = "changeit";
        new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-keyalg", "EC", "-dname", "CN=localhost", "-ext", "san=dns:localhost",
                "-keystore", keyStore.toString(), "-storepass", password)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
                .waitFor();
        return SSLContexts.custom()
                .loadKeyMaterial(keyStore, password.toCharArray(), password.toCharArray())
                .loadTrustMaterial(keyStore, password.toCharArray())
                .build();
    }

    String url() {
        return "http://localhost:" + server.getLocalPort();
    }

    @Override
    public void close() {
        server.close(CloseMode.IMMEDIATE);
    }

}
