package com.chavaillaz.appender.log4j.elastic;

import static com.chavaillaz.appender.log4j.elastic.ElasticsearchUtils.createClient;
import static java.net.InetAddress.getLocalHost;
import static java.time.Duration.ofSeconds;
import static org.apache.logging.log4j.Level.INFO;
import static org.apache.logging.log4j.LogManager.getRootLogger;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.security.cert.CertPathBuilderException;
import java.util.List;
import java.util.UUID;
import javax.net.ssl.SSLContext;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.security.CreateApiKeyRequest;
import co.elastic.clients.transport.Version;
import org.apache.hc.core5.http.io.HttpRequestHandler;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.ThreadContext;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

import com.chavaillaz.appender.DeliveryMetrics;

@DisplayName("ElasticsearchAppender")
class ElasticsearchAppenderTest {

    // Default user and password for the docker image from Elastic
    public static final String ELASTICSEARCH_USERNAME = "elastic";
    public static final String ELASTICSEARCH_PASSWORD = "changeme";
    // The version of the client, set in the POM
    public static final DockerImageName ELASTICSEARCH_IMAGE = DockerImageName
            .parse("docker.elastic.co/elasticsearch/elasticsearch")
            .withTag(Version.VERSION.toString());

    // A single cluster for every test, starting one taking most of their time. It creates its security index by itself
    // just after its start, and refuses a login meanwhile unless it accepted one before, which this waits for
    private static final ElasticsearchContainer CONTAINER = new ElasticsearchContainer(ELASTICSEARCH_IMAGE)
            .waitingFor(Wait.forHttps("/")
                    .forPort(9200)
                    .allowInsecure()
                    .withBasicCredentials(ELASTICSEARCH_USERNAME, ELASTICSEARCH_PASSWORD));

    protected static String createApiKey(ElasticsearchClient client) throws IOException {
        return client.security()
                .createApiKey(new CreateApiKeyRequest.Builder()
                        .name("TestKey")
                        .refresh(Refresh.False)
                        .build())
                .encoded();
    }

    protected static ElasticsearchAppender createAppender(String application, String hostname, String elastic) {
        ElasticsearchAppender.Builder builder = ElasticsearchAppender.builder();
        builder.setName("ElasticAppender");
        builder.setApplication(application);
        builder.setHost(hostname);
        builder.setUrl(elastic);
        builder.setUrlTrusted(true);
        builder.setUser(ELASTICSEARCH_USERNAME);
        builder.setPassword(ELASTICSEARCH_PASSWORD);
        builder.setFlushInterval(500);
        builder.setFlushThreshold(5);
        return builder.build();
    }

    protected static List<ElasticsearchLog> searchLog(ElasticsearchClient client, String index, String id) throws IOException {
        return client.search(search -> search
                                .index(index + "*")
                                .query(query -> query
                                        .match(term -> term
                                                .field("logmessage")
                                                .query(value -> value.stringValue(id)))),
                        ElasticsearchLog.class)
                .hits()
                .hits()
                .stream()
                .map(Hit::source)
                .toList();
    }

    @BeforeAll
    static void startContainer() {
        CONTAINER.start();
    }

    @AfterAll
    static void stopContainer() {
        CONTAINER.stop();
    }

    @Test
    @DisplayName("Ships an event to the cluster with its fields, its MDC entries and its stack trace")
    void systemTestWithElasticsearch() throws Exception {
        // Given
        String id = UUID.randomUUID().toString();
        String logger = getRootLogger().getClass().getCanonicalName();
        String address = "https://" + CONTAINER.getHttpHostAddress();
        SSLContext ssl = CONTAINER.createSslContextFromCa();
        ElasticsearchClient client = new ElasticsearchClient(createClient(address, ssl, ELASTICSEARCH_USERNAME, ELASTICSEARCH_PASSWORD)._transport());
        ElasticsearchClient apiClient = new ElasticsearchClient(createClient(address, ssl, createApiKey(client))._transport());
        ElasticsearchAppender appender = createAppender("myApplication", getLocalHost().getHostName(), address);
        ThreadContext.put("key", "value");

        // When
        appender.start();
        Log4jLogEvent event = Log4jLogEvent.newBuilder()
                .setMessage(new SimpleMessage(id))
                .setLoggerFqcn(logger)
                .setThrown(new RuntimeException())
                .setLevel(INFO)
                .build();
        appender.append(event);
        Thread.sleep(ofSeconds(5));
        appender.stop();

        // Then
        List<ElasticsearchLog> logs = searchLog(apiClient, appender.getLogConfiguration().getIndex(), id);
        assertThat(logs).hasSize(1);
        ElasticsearchLog log = logs.get(0);
        assertThat(log.host()).isEqualTo(appender.getLogConfiguration().getHost());
        assertThat(log.environment()).isEqualTo(appender.getLogConfiguration().getEnvironment());
        assertThat(log.application()).isEqualTo(appender.getLogConfiguration().getApplication());
        assertThat(log.logger()).isEqualTo(logger);
        assertThat(log.level()).isEqualTo(INFO.toString());
        assertThat(log.logmessage()).isEqualTo(id);
        assertThat(log.key()).isEqualTo("value");
        assertThat(log.stacktrace()).isNotNull();
    }

    @Test
    @DisplayName("Ships an event to a data stream, with an API key only allowed to create documents in it")
    void testDataStream() throws Exception {
        // Given: a data stream dating its documents with the date of their event
        String index = "my-logs";
        ElasticsearchClient client = new ElasticsearchClient(createClient("https://" + CONTAINER.getHttpHostAddress(),
                CONTAINER.createSslContextFromCa(), ELASTICSEARCH_USERNAME, ELASTICSEARCH_PASSWORD)._transport());
        client.indices().putIndexTemplate(template -> template
                .name(index)
                .indexPatterns(index)
                .dataStream(stream -> stream)
                .template(settings -> settings
                        .mappings(mappings -> mappings
                                .properties("datetime", field -> field
                                        .date(date -> date.copyTo("@timestamp"))))));
        String apiKey = client.security().createApiKey(key -> key
                .name(index)
                .roleDescriptors("appender", role -> role
                        .indices(privileges -> privileges
                                .names(index)
                                .privileges("create_doc", "auto_configure")))).encoded();
        ElasticsearchAppender appender = ElasticsearchAppender.builder()
                .setName("ElasticAppender")
                .setUrl("https://" + CONTAINER.getHttpHostAddress())
                .setUrlTrusted(true)
                .setApiKey(apiKey)
                .setIndex(index)
                .setCloseTimeout(30_000)
                .build();
        appender.start();

        // When
        appender.append(Log4jLogEvent.newBuilder()
                .setMessage(new SimpleMessage("message"))
                .setLevel(INFO)
                .build());
        appender.stop();

        // Then
        client.indices().refresh(refresh -> refresh.index(index));
        assertThat(client.count(count -> count.index(index)).count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Refuses a certificate the JVM does not trust, unless told to trust any")
    void testCertificateIsVerifiedUnlessTrusted() throws Exception {
        // Given: the self-signed certificate of the container, which the JVM does not trust
        ElasticsearchConfiguration configuration = ElasticsearchConfiguration.builder()
                .url("https://" + CONTAINER.getHttpHostAddress())
                .user(ELASTICSEARCH_USERNAME)
                .password(ELASTICSEARCH_PASSWORD)
                .build();

        // When / Then: the connection is refused, unless trusting any certificate
        try (ElasticsearchAsyncClient client = createClient(configuration)) {
            assertThat(client.info()).failsWithin(ofSeconds(30))
                    .withThrowableThat()
                    .havingRootCause()
                    .isInstanceOf(CertPathBuilderException.class);
        }
        try (ElasticsearchAsyncClient client = createClient(configuration.toBuilder().urlTrusted(true).build())) {
            assertThat(client.info()).succeedsWithin(ofSeconds(30));
        }
    }

    @ParameterizedTest(name = "with the root logger at {0}")
    @ValueSource(strings = {"INFO", "DEBUG", "TRACE"})
    @DisplayName("Sends an event alone, without what the client logs as it sends it")
    void testLogsOfTheClientAreLeftOut(String level) throws Exception {
        // Given: an appender receiving every log, and a node whose answer the client logs warnings about
        HttpRequestHandler handler = (request, response, context) -> {
            response.setHeader("Set-Cookie", "session=1; Domain=example.com");
            response.setHeader("Warning", "299 Elasticsearch \"deprecated\"");
            response.setEntity(FakeNode.SUCCESS);
        };
        try (FakeNode node = new FakeNode(handler)) {
            ElasticsearchAppender appender = createAppender("application", "localhost", node.url());
            appender.start();
            LoggerConfig root = LoggerContext.getContext(false).getConfiguration().getRootLogger();
            root.removeAppender("Console");
            root.addAppender(appender, null, null);
            Configurator.setRootLevel(Level.valueOf(level));

            // When
            LogManager.getLogger("application").info("message");
            appender.stop();

            // Then: the only event the appender was left with, sent or not
            DeliveryMetrics metrics = appender.getMetrics();
            assertThat(metrics.transmittedDocuments() + metrics.droppedDocuments()).isEqualTo(1);
        } finally {
            Configurator.reconfigure();
        }
    }

    @ParameterizedTest(name = "{1} of {0} on {2}: {3}")
    @CsvSource({
            "org.apache.hc.client5.http.headers, DEBUG, main, false",
            "co.elastic.clients.transport.rest5_client.low_level.Request, TRACE, main, false",
            "jakarta.json.spi.JsonProvider, DEBUG, main, false",
            "org.apache.hc.client5.http.protocol.ResponseProcessCookies, INFO, main, true",
            "org.apache.hc.client5.http.protocol.ResponseProcessCookies, WARN, log-delivery-client-opensearch-1, false",
            "jdk.event.security, DEBUG, main, true",
            "jdk.event.security, DEBUG, log-delivery-client-elasticsearch-1, false",
            "application, INFO, log-delivery-client-elasticsearch-1, true",
            "application, TRACE, main, true"
    })
    @DisplayName("Sends what an application logs, from INFO on for the libraries and the threads of the client")
    void testLogsOfTheApplicationAreSent(String logger, String level, String thread, boolean sent) throws Exception {
        // Given
        try (FakeNode node = new FakeNode((request, response, context) -> response.setEntity(FakeNode.SUCCESS))) {
            ElasticsearchAppender appender = createAppender("application", "localhost", node.url());
            appender.start();

            // When
            appender.append(Log4jLogEvent.newBuilder()
                    .setLoggerName(logger)
                    .setLevel(Level.valueOf(level))
                    .setThreadName(thread)
                    .setMessage(new SimpleMessage("message"))
                    .build());
            appender.stop();

            // Then
            assertThat(appender.getMetrics().transmittedDocuments()).isEqualTo(sent ? 1 : 0);
        }
    }

}
