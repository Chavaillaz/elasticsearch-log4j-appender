package com.chavaillaz.appender.log4j.elastic;

import static co.elastic.clients.transport.rest5_client.low_level.Rest5ClientBuilder.DEFAULT_MAX_CONN_PER_ROUTE;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.net.URISyntaxException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;
import javax.net.ssl.SSLContext;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.json.jackson.Jackson3JsonpMapper;
import co.elastic.clients.transport.instrumentation.NoopInstrumentation;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import co.elastic.clients.transport.rest5_client.low_level.Rest5ClientBuilder;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.HttpsSupport;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.ssl.TrustAllStrategy;
import org.apache.hc.core5.concurrent.DefaultThreadFactory;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.hc.core5.http.nio.ssl.TlsStrategy;
import org.apache.hc.core5.ssl.SSLContexts;
import org.apache.hc.core5.util.Timeout;
import org.apache.logging.log4j.core.net.ssl.SslConfiguration;
import org.jspecify.annotations.Nullable;

import com.chavaillaz.appender.DeliveryOptions;

/**
 * Elasticsearch specific utility methods.
 */
public final class ElasticsearchUtils {

    /**
     * The time a connection has to open, and as much for its TLS handshake. The Elasticsearch client gives them a
     * second each: too short for a slow handshake, and for a machine out of reach for a minute, the attempts to
     * send a document being over, and the document discarded, before it is back.
     */
    private static final Timeout CONNECT_TIMEOUT = Timeout.ofSeconds(10);

    /**
     * The start of the name of the threads of a client, by which the appender knows what its own one logs. Those
     * of the appender for OpenSearch start alike, for neither to send what the client of the other logs.
     */
    static final String THREAD_PREFIX = "log-delivery-client-";

    private ElasticsearchUtils() {
        // Static methods only
    }

    /**
     * Creates a new asynchronous Elasticsearch client, verifying the certificate Elasticsearch presents unless
     * the configuration trusts its URL, and authenticating with the API key, or the user when there is none, or
     * not at all for a cluster without security. It sends as many requests at once as the delivery options allow
     * transmissions, each failing without an answer a little before the library gives up on it.
     *
     * @param configuration The configuration to use
     * @return The Elasticsearch client with the given configuration
     */
    public static ElasticsearchAsyncClient createClient(ElasticsearchConfiguration configuration) {
        return createClient(configuration, thread -> {});
    }

    /**
     * Creates a new asynchronous Elasticsearch client, as {@link #createClient(ElasticsearchConfiguration)} does.
     *
     * @param configuration The configuration to use
     * @param threads       The recipient of its threads, each as it is created
     * @return The Elasticsearch client with the given configuration
     */
    static ElasticsearchAsyncClient createClient(ElasticsearchConfiguration configuration, Consumer<Thread> threads) {
        String url = configuration.getUrl();
        if (url == null) {
            throw new IllegalArgumentException("No URL of Elasticsearch provided");
        }
        DeliveryOptions options = configuration.getDeliveryOptions();
        Rest5ClientBuilder builder = createClientBuilder(url,
                createTlsStrategy(configuration.isUrlTrusted() ? createPermissiveContext() : null,
                        configuration.getSsl()),
                Math.max(options.maxConcurrentTransmissions(), DEFAULT_MAX_CONN_PER_ROUTE),
                answerTimeout(options), threads);
        String apiKey = configuration.getApiKey();
        String user = configuration.getUser();
        if (apiKey != null && !apiKey.isBlank()) {
            builder.setDefaultHeaders(new Header[]{apiKeyAuthorization(apiKey)});
        } else if (user != null) {
            builder.setDefaultHeaders(new Header[]{basicAuthorization(user, configuration.getPassword())});
        }
        return createClient(builder.build());
    }

    /**
     * Creates a new asynchronous Elasticsearch client.
     *
     * @param url        The URL of the Elasticsearch instance to reach
     * @param sslContext The secure socket protocol implementation, used without verifying the host name
     * @param username   The username to authenticate
     * @param password   The password corresponding to the given username
     * @return The Elasticsearch client with the given configuration
     */
    public static ElasticsearchAsyncClient createClient(String url, SSLContext sslContext, String username, String password) {
        return createClient(createClientBuilder(url, createTlsStrategy(sslContext, null), DEFAULT_MAX_CONN_PER_ROUTE,
                Timeout.DISABLED, thread -> {})
                .setDefaultHeaders(new Header[]{basicAuthorization(username, password)})
                .build());
    }

    /**
     * Creates a new asynchronous Elasticsearch client.
     *
     * @param url        The URL of the Elasticsearch instance to reach
     * @param sslContext The secure socket protocol implementation, used without verifying the host name
     * @param apiKey     The encoded API key to authenticate
     * @return The Elasticsearch client with the given configuration
     */
    public static ElasticsearchAsyncClient createClient(String url, SSLContext sslContext, String apiKey) {
        return createClient(createClientBuilder(url, createTlsStrategy(sslContext, null), DEFAULT_MAX_CONN_PER_ROUTE,
                Timeout.DISABLED, thread -> {})
                .setDefaultHeaders(new Header[]{apiKeyAuthorization(apiKey)})
                .build());
    }

    /**
     * Creates a new asynchronous Elasticsearch client sending its requests through the given REST client, and
     * mapping the documents to JSON with Jackson. Its requests are not traced with OpenTelemetry, as they are by
     * default: taking the global instance while logging starts would keep the application from registering its own.
     *
     * @param restClient The REST client to use
     * @return The Elasticsearch client with the given configuration
     */
    public static ElasticsearchAsyncClient createClient(Rest5Client restClient) {
        return new ElasticsearchAsyncClient(new Rest5ClientTransport(restClient, new Jackson3JsonpMapper(), null,
                NoopInstrumentation.INSTANCE));
    }

    /**
     * Creates a permissive SSL context trusting everything.
     *
     * @return The SSL context
     * @throws IllegalStateException If the JDK cannot create it
     */
    public static SSLContext createPermissiveContext() {
        try {
            return SSLContexts.custom()
                    .loadTrustMaterial(null, TrustAllStrategy.INSTANCE)
                    .build();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("No SSL context trusting every certificate could be created", e);
        }
    }

    /**
     * Creates the builder of a REST client, whose requests give their connection back when they are cancelled.
     *
     * @param url         The URL of the Elasticsearch instance to reach
     * @param tlsStrategy The strategy opening the connections over TLS
     * @param connections The number of connections, each serving a request at a time
     * @param timeout     The time a request waits for its answer before failing, if any
     * @param threads     The recipient of its threads, each as it is created
     * @return The builder of the REST client, without credentials
     */
    private static Rest5ClientBuilder createClientBuilder(String url, TlsStrategy tlsStrategy, int connections,
                                                          Timeout timeout, Consumer<Thread> threads) {
        String path = toPath(url);
        return Rest5Client.builder(toHost(url))
                .setPathPrefix(path.isEmpty() ? "/" : path)
                // The timeout of the request applies over HTTP/1.1, the one of the connection over HTTP/2
                .setRequestConfigCallback(request -> request.setResponseTimeout(timeout))
                .setConnectionConfigCallback(connection -> connection
                        .setConnectTimeout(CONNECT_TIMEOUT)
                        .setSocketTimeout(timeout))
                .setConnectionManagerCallback(connectionManager -> connectionManager
                        .setMaxConnPerRoute(connections)
                        .setMaxConnTotal(connections)
                        // Giving up on a request closes its connection, which must serve no other one: since HttpClient
                        // 5.7, those over HTTP/2 share theirs by default
                        .setMessageMultiplexing(false)
                        .setTlsStrategy(tlsStrategy))
                .setHttpClientConfigCallback(httpClient -> {
                    RequestCancellation.addTo(httpClient);
                    EarlyAnswer.addTo(httpClient);
                    RequestLength.addTo(httpClient);
                    // Daemon threads, those of the builder keeping the JVM from exiting once main has returned
                    ThreadFactory factory = new DefaultThreadFactory(THREAD_PREFIX + "elasticsearch", true);
                    httpClient.setThreadFactory(task -> {
                        Thread thread = factory.newThread(task);
                        threads.accept(thread);
                        return thread;
                    });
                    if (timeout.isEnabled()) {
                        // The library sends a refused request again, which a response timeout has the client do too
                        httpClient.disableAutomaticRetries();
                    }
                });
    }

    /**
     * Creates the strategy opening the connections over TLS.
     *
     * @param sslContext The secure socket protocol implementation, used without verifying the host name, or
     *                   {@code null} for the one of the SSL configuration, verifying it
     * @param ssl        The SSL configuration, or {@code null} for the one of the JVM
     * @return The TLS strategy
     * @throws IllegalStateException If the JDK cannot create the one of the JVM
     */
    private static TlsStrategy createTlsStrategy(@Nullable SSLContext sslContext, @Nullable SslConfiguration ssl) {
        if (sslContext != null) {
            // HttpClient alone verifies the host name, and accepts any, where the JDK would refuse another one
            return new DefaultClientTlsStrategy(sslContext, HostnameVerificationPolicy.CLIENT, NoopHostnameVerifier.INSTANCE);
        }
        try {
            // HttpClient verifies the host name rather than the JDK, which its versions 5.6 to 5.6.3 do not ask to
            // (CVE-2026-71290), and which refuses any host with an underscore, whatever its certificate
            return new DefaultClientTlsStrategy(getSslContext(ssl), HostnameVerificationPolicy.CLIENT,
                    HttpsSupport.getDefaultHostnameVerifier());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("No SSL context could be created", e);
        }
    }

    /**
     * Gets the SSL context verifying the certificates of Elasticsearch, with the authorities to trust.
     *
     * @param ssl The SSL configuration to take it from, or {@code null} for the one of the JVM
     * @return The SSL context
     * @throws GeneralSecurityException If the JDK cannot create its own one
     */
    private static SSLContext getSslContext(@Nullable SslConfiguration ssl) throws GeneralSecurityException {
        SSLContext context = ssl != null ? ssl.getSslContext() : null;
        // Log4j2 holds none when it could not even create the one of the JVM, which then fails here, saying why
        return context != null ? context : SSLContext.getDefault();
    }

    /**
     * Gets how long a request waits for its answer: 80% of the time the library gives its transmission, for it
     * to fail with a cause of its own rather than being given up on.
     *
     * @param options The delivery options
     * @return The time to wait, a minute when the library waits indefinitely
     */
    static Timeout answerTimeout(DeliveryOptions options) {
        Duration timeout = options.transmissionTimeout();
        if (timeout == null) {
            return Timeout.ofMinutes(1);
        }
        // Within a year, as the library counts it, since the client adds it to the current time
        Duration bounded = timeout.compareTo(Duration.ofDays(365)) < 0 ? timeout : Duration.ofDays(365);
        return Timeout.of(bounded.multipliedBy(8).dividedBy(10));
    }

    /**
     * Parses the address of Elasticsearch.
     *
     * @param url The address, in the format {@code scheme://host:port}, the scheme defaulting to {@code http},
     *            followed by the path a proxy serves Elasticsearch under, if any
     * @return The host to send the requests to
     * @throws IllegalArgumentException If the address is not in that format
     */
    private static HttpHost toHost(String url) {
        if (url.contains("@")) {
            // Without the address, whose credentials would be printed
            throw new IllegalArgumentException("Invalid URL of Elasticsearch: the credentials go to User and Password, or ApiKey");
        }
        String path = toPath(url);
        try {
            // No colon before the path, for the scheme of http:/localhost not to be taken for the host, and no double
            // slash in it, for what follows not to be taken for another host by HttpClient
            if (!url.matches("([^/]*://)?[^/]*([^/:]/[^?#\\s]*)?") || path.contains("//")) {
                throw new URISyntaxException(url, "Expected a host, and only a path after it");
            }
            return HttpHost.create(url.substring(0, url.length() - path.length()));
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid URL of Elasticsearch: " + url, e);
        }
    }

    /**
     * Gets the path of the address of Elasticsearch, what follows the scheme, if any, and the host.
     *
     * @param url The address
     * @return The path, empty for none
     */
    private static String toPath(String url) {
        return url.replaceFirst("^([^/]*://)?[^/]*", "");
    }

    /**
     * Creates the header authenticating with the given user. Sent with every request, rather than in answer to
     * the challenge of Elasticsearch, which the REST client would otherwise meet anew for each of them, not
     * keeping the authentication from one request to the next.
     *
     * @param username The username to authenticate
     * @param password The password corresponding to the given username, or {@code null} for none
     * @return The authorization header
     */
    private static Header basicAuthorization(String username, @Nullable String password) {
        String credentials = username + ":" + (password != null ? password : "");
        return new BasicHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(UTF_8)));
    }

    /**
     * Creates the header authenticating with the given API key.
     *
     * @param apiKey The encoded API key to authenticate
     * @return The authorization header
     */
    private static Header apiKeyAuthorization(String apiKey) {
        return new BasicHeader("Authorization", "ApiKey " + apiKey);
    }

}
