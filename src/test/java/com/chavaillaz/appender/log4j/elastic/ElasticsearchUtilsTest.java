package com.chavaillaz.appender.log4j.elastic;

import static com.chavaillaz.appender.log4j.elastic.ElasticsearchUtils.answerTimeout;
import static com.chavaillaz.appender.log4j.elastic.ElasticsearchUtils.createClient;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.stream.Stream;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import io.opentelemetry.api.GlobalOpenTelemetry;
import org.apache.hc.core5.util.Timeout;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.chavaillaz.appender.DeliveryOptions;

@DisplayName("ElasticsearchUtils")
class ElasticsearchUtilsTest {

    @Test
    @DisplayName("Creates a client with neither a user nor an API key")
    void testCreateClientWithoutCredentials() throws Exception {
        // Given: a cluster without security, reached with neither a user nor an API key
        ElasticsearchConfiguration configuration = ElasticsearchConfiguration.builder()
                .url("http://localhost:9200")
                .build();

        // When
        try (ElasticsearchAsyncClient client = createClient(configuration)) {

            // Then
            assertThat(client).isNotNull();
        }
    }

    @Test
    @DisplayName("Leaves it to the application to register OpenTelemetry")
    void testOpenTelemetryIsLeftToTheApplication() throws Exception {
        // Given: an application whose logging starts before it registers its instance
        GlobalOpenTelemetry.resetForTest();
        ElasticsearchConfiguration configuration = ElasticsearchConfiguration.builder()
                .url("http://localhost:9200")
                .build();

        // When
        createClient(configuration).close();

        // Then: it still can, the instance being set once at most
        assertThat(GlobalOpenTelemetry.isSet()).isFalse();
    }

    @Test
    @DisplayName("Refuses a configuration without an address, saying so")
    void testMissingAddress() {
        // Given: a configuration built in code, where nothing requires the address as Log4j2 does for a file
        ElasticsearchConfiguration configuration = ElasticsearchConfiguration.builder().build();

        // When / Then
        assertThatIllegalArgumentException()
                .isThrownBy(() -> createClient(configuration))
                .withMessage("No URL of Elasticsearch provided")
                .withNoCause();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"https://shop:s3cret@localhost:9200", "https://s3cret@localhost:9200", "shop:s3cret@localhost"})
    @DisplayName("Refuses an address with credentials without printing them")
    void testAddressWithCredentials(String url) {
        // Given
        ElasticsearchConfiguration configuration = ElasticsearchConfiguration.builder()
                .url(url)
                .build();

        // When / Then
        assertThatIllegalArgumentException()
                .isThrownBy(() -> createClient(configuration))
                .withMessage("Invalid URL of Elasticsearch: the credentials go to User and Password, or ApiKey")
                .withNoCause();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "http://localhost:9200/search?pretty",
            "http://localhost/#search",
            "localhost/my search",
            "https:/localhost:9200",
            "http:///search",
            "http://localhost:9200//search"
    })
    @DisplayName("Refuses an address with anything but a host and a path")
    void testInvalidAddress(String url) {
        // Given
        ElasticsearchConfiguration configuration = ElasticsearchConfiguration.builder()
                .url(url)
                .build();

        // When / Then
        assertThatIllegalArgumentException()
                .isThrownBy(() -> createClient(configuration))
                .withMessage("Invalid URL of Elasticsearch: " + url);
    }

    @ParameterizedTest(name = "{0} for {1}")
    @MethodSource("answerTimeouts")
    @DisplayName("Waits for an answer a little less than the library does")
    void testAnswerTimeout(Timeout expected, @Nullable Duration transmissionTimeout) {
        // Given
        DeliveryOptions options = DeliveryOptions.builder()
                .transmissionTimeout(transmissionTimeout)
                .build();

        // When
        Timeout timeout = answerTimeout(options);

        // Then
        assertThat(timeout).isEqualTo(expected);
    }

    static Stream<Arguments> answerTimeouts() {
        return Stream.of(
                Arguments.of(Timeout.ofSeconds(48), Duration.ofMinutes(1)),
                Arguments.of(Timeout.ofMicroseconds(800), Duration.ofMillis(1)),
                // Without a limit, or with one the client could not add to the current time
                Arguments.of(Timeout.ofMinutes(1), null),
                Arguments.of(Timeout.ofDays(292), ChronoUnit.FOREVER.getDuration()));
    }

}
