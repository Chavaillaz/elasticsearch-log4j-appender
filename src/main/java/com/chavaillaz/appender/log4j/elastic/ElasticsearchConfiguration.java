package com.chavaillaz.appender.log4j.elastic;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.apache.logging.log4j.core.net.ssl.SslConfiguration;
import org.apache.logging.log4j.core.util.NetUtils;
import org.jspecify.annotations.Nullable;

import com.chavaillaz.appender.DeliveryOptions;
import com.chavaillaz.appender.LogConfiguration;

/**
 * Configuration for logs transmissions using Elasticsearch, immutable once built through {@link #builder()}.
 */
public final class ElasticsearchConfiguration implements LogConfiguration {

    /**
     * The delivery options of the appender, unless configured otherwise: those of the common library, but for
     * documents sent 100 at a time, and bulk requests split past 5 MiB, as the bulk helper of the Elasticsearch
     * client does, well under the 100 MB of {@code http.max_content_length} over which Elasticsearch refuses a
     * request by default.
     */
    public static final DeliveryOptions DEFAULT_DELIVERY_OPTIONS = DeliveryOptions.defaults().with()
            .flushThreshold(100)
            .maxRequestBytes(5L * 1024 * 1024)
            .build();

    /**
     * The settings, in a builder nothing else holds, which keeps them from changing.
     */
    private final ElasticsearchConfigurationBuilder settings;

    /**
     * The name of the host, the one of the machine only being looked up when none is set, as this can take seconds.
     */
    private final String host;

    /**
     * Creates the configuration a builder describes.
     *
     * @param builder The builder holding the settings, copied as it may change afterwards
     */
    private ElasticsearchConfiguration(ElasticsearchConfigurationBuilder builder) {
        this.settings = new ElasticsearchConfigurationBuilder(builder);
        this.host = builder.host != null ? builder.host : NetUtils.getLocalHostname();
    }

    /**
     * Creates a builder, with the defaults of the appender: the application {@code unknown}, the name of the machine
     * as the host, the environment {@code local}, the index {@code ha} and the delivery options
     * {@link #DEFAULT_DELIVERY_OPTIONS}, every other setting unset.
     *
     * @return The new builder
     */
    public static ElasticsearchConfigurationBuilder builder() {
        return new ElasticsearchConfigurationBuilder();
    }

    /**
     * Creates a builder starting from the settings of this configuration.
     *
     * @return The new builder
     */
    public ElasticsearchConfigurationBuilder toBuilder() {
        // With the host looked up when none was set, for its copies to name the same one
        return new ElasticsearchConfigurationBuilder(settings).host(host);
    }

    @Override
    public String getApplication() {
        return settings.application;
    }

    @Override
    public String getHost() {
        return host;
    }

    @Override
    public String getEnvironment() {
        return settings.environment;
    }

    /**
     * Gets the name of the index to which the documents are sent.
     *
     * @return The index name
     */
    public String getIndex() {
        return settings.index;
    }

    /**
     * Gets the suffix of the name of the index, formatted with the date of each event.
     *
     * @return The suffix, or {@code null} for none
     */
    public @Nullable DateTimeFormatter getIndexSuffix() {
        return settings.indexSuffix;
    }

    /**
     * Gets the address of Elasticsearch, in the format {@code scheme://host:port}, followed by the path a proxy
     * serves it under, if any.
     *
     * @return The address, or {@code null} for none, as only a delivery given its client can do without
     */
    public @Nullable String getUrl() {
        return settings.url;
    }

    /**
     * Tells whether to trust any certificate Elasticsearch presents over HTTPS, a self-signed one for instance,
     * without verifying its host name either.
     *
     * @return {@code true} to trust any certificate
     */
    public boolean isUrlTrusted() {
        return settings.urlTrusted;
    }

    /**
     * Gets the certificates to trust rather than those of the JVM, and the one to present to Elasticsearch, if any.
     * The host name is verified whatever this configuration says of it. Not used at all when any certificate is
     * trusted.
     *
     * @return The SSL configuration, or {@code null} for the one of the JVM
     */
    public @Nullable SslConfiguration getSsl() {
        return settings.ssl;
    }

    /**
     * Gets the username to use as credentials, along with the password, unless an API key is set.
     *
     * @return The username, or {@code null} for none
     */
    public @Nullable String getUser() {
        return settings.user;
    }

    /**
     * Gets the password of the user.
     *
     * @return The password, or {@code null} for none
     */
    public @Nullable String getPassword() {
        return settings.password;
    }

    /**
     * Gets the API key, already encoded, used rather than the user and password when set.
     *
     * @return The API key, or {@code null} for none
     */
    public @Nullable String getApiKey() {
        return settings.apiKey;
    }

    @Override
    public DeliveryOptions getDeliveryOptions() {
        return settings.deliveryOptions;
    }

    /**
     * Generates the index name using the suffix if present.
     *
     * @param dateTime The date and time of the event in the format {@link DateTimeFormatter#ISO_OFFSET_DATE_TIME}
     *                 or {@code null} to avoid using the index suffix if defined
     * @return The computed index name
     */
    public String generateIndexName(@Nullable String dateTime) {
        return generateIndexName(Optional.ofNullable(dateTime)
                .map(OffsetDateTime::parse)
                .orElse(null));
    }

    /**
     * Generates the index name using the suffix if present.
     *
     * @param dateTime The date and time of the event or {@code null} to avoid using the index suffix if defined
     * @return The computed index name
     */
    public String generateIndexName(@Nullable OffsetDateTime dateTime) {
        if (dateTime != null && settings.indexSuffix != null) {
            return settings.index + dateTime.format(settings.indexSuffix);
        } else {
            return settings.index;
        }
    }

    /**
     * Compares the settings: two configurations are equal when every setting is.
     *
     * @param other The object to compare with
     * @return {@code true} for a configuration with the same settings
     */
    @Override
    public boolean equals(@Nullable Object other) {
        return other instanceof ElasticsearchConfiguration configuration && values().equals(configuration.values());
    }

    @Override
    public int hashCode() {
        return values().hashCode();
    }

    /**
     * Lists what two configurations are compared by.
     *
     * @return The value of every setting
     */
    private List<@Nullable Object> values() {
        return Arrays.asList(settings.application, host, settings.environment, settings.index,
                describe(settings.indexSuffix), settings.url, settings.urlTrusted, describe(settings.ssl),
                settings.user, settings.password, settings.apiKey, settings.deliveryOptions);
    }

    /**
     * Lists what a suffix formats a date with, a formatter being equal to no other one, not even of the same pattern.
     * Two of them differing only by what their text leaves out, such as the names given to
     * {@code appendText(field, map)}, count as the same.
     *
     * @param suffix The suffix, or {@code null} for none
     * @return The values to compare the suffix by
     */
    private static List<@Nullable Object> describe(@Nullable DateTimeFormatter suffix) {
        return suffix == null ? List.of() : Arrays.asList(suffix.toString(), suffix.getLocale(),
                suffix.getDecimalStyle(), suffix.getChronology(), suffix.getZone());
    }

    /**
     * Lists what an SSL configuration is made of, two equal ones having different hash codes.
     *
     * @param ssl The SSL configuration, or {@code null} for the one of the JVM
     * @return The values to compare the SSL configuration by
     */
    private static List<@Nullable Object> describe(@Nullable SslConfiguration ssl) {
        return ssl == null ? List.of() : Arrays.asList(ssl.getProtocol(), ssl.isVerifyHostName(),
                ssl.getKeyStoreConfig(), ssl.getTrustStoreConfig());
    }

    /**
     * Lists every setting with its value, but the SSL configuration, which has no readable text, and the password, the
     * API key and the credentials an address may hold by mistake, which a log printing the configuration would
     * otherwise give away.
     *
     * @return The settings, as {@code ElasticsearchConfiguration[application=myApplication, ...]}
     */
    @Override
    public String toString() {
        return "ElasticsearchConfiguration[application=" + settings.application
                + ", host=" + host
                + ", environment=" + settings.environment
                + ", index=" + settings.index
                + ", indexSuffix=" + settings.indexSuffix
                + ", url=" + String.valueOf(settings.url).replaceFirst("^.*@", "*****@")
                + ", urlTrusted=" + settings.urlTrusted
                + ", user=" + settings.user
                + ", deliveryOptions=" + settings.deliveryOptions + "]";
    }

    /**
     * Builder for {@link ElasticsearchConfiguration}, created through {@link ElasticsearchConfiguration#builder()},
     * or from the settings of a configuration through {@link ElasticsearchConfiguration#toBuilder()}.
     */
    public static final class ElasticsearchConfigurationBuilder {

        private String application = "unknown";
        private @Nullable String host;
        private String environment = "local";
        private String index = "ha";
        private @Nullable DateTimeFormatter indexSuffix;
        private @Nullable String url;
        private boolean urlTrusted;
        private @Nullable SslConfiguration ssl;
        private @Nullable String user;
        private @Nullable String password;
        private @Nullable String apiKey;
        private DeliveryOptions deliveryOptions = DEFAULT_DELIVERY_OPTIONS;

        private ElasticsearchConfigurationBuilder() {
            // Instantiated only through ElasticsearchConfiguration.builder()
        }

        /**
         * Creates a builder starting from the settings of another one.
         *
         * @param builder The builder to copy
         */
        private ElasticsearchConfigurationBuilder(ElasticsearchConfigurationBuilder builder) {
            this.application = builder.application;
            this.host = builder.host;
            this.environment = builder.environment;
            this.index = builder.index;
            this.indexSuffix = builder.indexSuffix;
            this.url = builder.url;
            this.urlTrusted = builder.urlTrusted;
            this.ssl = builder.ssl;
            this.user = builder.user;
            this.password = builder.password;
            this.apiKey = builder.apiKey;
            this.deliveryOptions = builder.deliveryOptions;
        }

        /**
         * Sets the name of the application generating the logs.
         *
         * @param application The application name
         * @return This builder
         */
        public ElasticsearchConfigurationBuilder application(String application) {
            this.application = application;
            return this;
        }

        /**
         * Sets the name of the host on which the application is running, the one of the machine unless set.
         *
         * @param host The host name
         * @return This builder
         */
        public ElasticsearchConfigurationBuilder host(String host) {
            this.host = host;
            return this;
        }

        /**
         * Sets the name of the environment in which the application is running.
         *
         * @param environment The environment name
         * @return This builder
         */
        public ElasticsearchConfigurationBuilder environment(String environment) {
            this.environment = environment;
            return this;
        }

        /**
         * Sets the name of the index to which the documents are sent.
         *
         * @param index The index name
         * @return This builder
         */
        public ElasticsearchConfigurationBuilder index(String index) {
            this.index = index;
            return this;
        }

        /**
         * Sets the suffix of the name of the index, formatted with the date of each event.
         *
         * @param indexSuffix The suffix, or {@code null} for none
         * @return This builder
         */
        public ElasticsearchConfigurationBuilder indexSuffix(@Nullable DateTimeFormatter indexSuffix) {
            this.indexSuffix = indexSuffix;
            return this;
        }

        /**
         * Sets the address of Elasticsearch, {@code null} for none.
         *
         * @param url The address, in the format {@code scheme://host:port}, followed by the path a proxy serves it
         *            under, if any
         * @return This builder
         */
        public ElasticsearchConfigurationBuilder url(@Nullable String url) {
            this.url = url;
            return this;
        }

        /**
         * Sets whether to trust any certificate Elasticsearch presents over HTTPS, without verifying its host
         * name either.
         *
         * @param urlTrusted {@code true} to trust any certificate
         * @return This builder
         */
        public ElasticsearchConfigurationBuilder urlTrusted(boolean urlTrusted) {
            this.urlTrusted = urlTrusted;
            return this;
        }

        /**
         * Sets the certificates to trust rather than those of the JVM, and the one to present to Elasticsearch, if
         * any. The host name is verified whatever this configuration says of it. Not used at all when any certificate
         * is trusted.
         *
         * @param ssl The SSL configuration, or {@code null} for the one of the JVM
         * @return This builder
         */
        public ElasticsearchConfigurationBuilder ssl(@Nullable SslConfiguration ssl) {
            this.ssl = ssl;
            return this;
        }

        /**
         * Sets the username to use as credentials, along with the password.
         *
         * @param user The username, or {@code null} for none
         * @return This builder
         */
        public ElasticsearchConfigurationBuilder user(@Nullable String user) {
            this.user = user;
            return this;
        }

        /**
         * Sets the password of the user.
         *
         * @param password The password, or {@code null} for none
         * @return This builder
         */
        public ElasticsearchConfigurationBuilder password(@Nullable String password) {
            this.password = password;
            return this;
        }

        /**
         * Sets the API key, already encoded, used rather than the user and password when set.
         *
         * @param apiKey The API key, or {@code null} for none
         * @return This builder
         */
        public ElasticsearchConfigurationBuilder apiKey(@Nullable String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /**
         * Sets how the logs are batched, retried and shipped.
         *
         * @param deliveryOptions The delivery options
         * @return This builder
         */
        public ElasticsearchConfigurationBuilder deliveryOptions(DeliveryOptions deliveryOptions) {
            this.deliveryOptions = deliveryOptions;
            return this;
        }

        /**
         * Builds the configuration.
         *
         * @return The new configuration
         */
        public ElasticsearchConfiguration build() {
            return new ElasticsearchConfiguration(this);
        }

    }

}
