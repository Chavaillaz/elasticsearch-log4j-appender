package com.chavaillaz.appender.log4j.elastic;

import static com.chavaillaz.appender.log4j.elastic.ElasticsearchUtils.answerTimeout;
import static com.chavaillaz.appender.log4j.elastic.ElasticsearchUtils.createClient;
import static java.time.OffsetDateTime.now;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.stream.Collectors.partitioningBy;

import java.io.IOException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.ErrorResponse;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.core.bulk.FailureStoreStatus;
import co.elastic.clients.transport.TransportException;
import co.elastic.clients.util.BinaryData;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.io.Closer;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.status.StatusLogger;
import org.jspecify.annotations.Nullable;

import com.chavaillaz.appender.TransmissionResult;
import com.chavaillaz.appender.log4j.AbstractBatchLogDelivery;

/**
 * Implementation of logs transmission for Elasticsearch, through its asynchronous client: a bulk request
 * holds no thread while waiting for its answer, which completes the future the library handles.
 */
public class ElasticsearchLogDelivery extends AbstractBatchLogDelivery<ElasticsearchConfiguration> {

    /**
     * The status logger of Log4j2 rather than an application logger, which would feed what it reports back into the
     * appender.
     */
    private static final Logger log = StatusLogger.getLogger();

    /**
     * Bytes the action preceding each document adds to a bulk request, the name of the index aside:
     * {@code {"create":{"_index":""}}} and the line feeds ending both lines.
     */
    private static final int ACTION_OVERHEAD = 26;

    /**
     * The client to send the requests with, only read through {@link #runningClient()}.
     */
    private ElasticsearchAsyncClient client;

    /**
     * The threads of the client this delivery creates, interrupted on close, that client being replaced once one of
     * them ended. Empty for a client given to it, which is left as it is.
     */
    private Queue<Thread> clientThreads = new ConcurrentLinkedQueue<>();

    /**
     * The length of the name of the index the documents are sent to, taken once, a date suffix keeping it
     * the same from one day to the next.
     */
    private final int indexNameLength;

    /**
     * Creates a new logs delivery handler for Elasticsearch.
     *
     * @param configuration The configuration to use
     */
    public ElasticsearchLogDelivery(ElasticsearchConfiguration configuration) {
        super(configuration);
        this.client = createClient(configuration, clientThreads::add);
        this.indexNameLength = configuration.generateIndexName(now()).length();
    }

    /**
     * Creates a new logs delivery handler for Elasticsearch.
     *
     * @param configuration The configuration to use
     * @param client        The asynchronous Elasticsearch client to use, closed along with this delivery, whose
     *                      requests should fail by themselves when never answered, for their connections to
     *                      serve again
     */
    public ElasticsearchLogDelivery(ElasticsearchConfiguration configuration, ElasticsearchAsyncClient client) {
        super(configuration);
        this.client = client;
        this.indexNameLength = configuration.generateIndexName(now()).length();
    }

    @Override
    protected CompletableFuture<TransmissionResult<Map<String, Object>>> sendBulk(List<Map<String, Object>> documents) {
        return new RequestSplitting<>(documents, this::sendRequest, ElasticsearchLogDelivery::isTooLarge,
                answerTimeout(getConfiguration().getDeliveryOptions()), System::nanoTime).send();
    }

    /**
     * Sends documents in a single bulk request.
     *
     * @param documents The documents to send
     * @return The future of the outcome, whose cancellation ends the request
     */
    private CompletableFuture<TransmissionResult<Map<String, Object>>> sendRequest(List<Map<String, Object>> documents) {
        try {
            ElasticsearchAsyncClient running = runningClient();
            BulkRequest.Builder builder = new BulkRequest.Builder();
            for (Map<String, Object> document : documents) {
                String index = indexOf(document);
                // Written here as the client would, for a failure to do so to be told from one of the request
                BinaryData json = BinaryData.of(document, running._jsonpMapper());
                // Created rather than indexed, the only operation a data stream accepts
                builder.operations(operation -> operation
                        .create(action -> action
                                .index(index)
                                .document(json)));
            }

            // Completed by a thread of the client once answered, the library handling the result on its own
            CompletableFuture<BulkResponse> request = running.bulk(builder.build());
            CompletableFuture<TransmissionResult<Map<String, Object>>> result = request
                    .thenApply(response -> toResult(documents, response));
            // Cancelled by the library giving up on the transmission, which does not reach the request by itself
            result.whenComplete((outcome, failure) -> request.cancel(true));
            return result;
        } catch (Throwable e) {
            // Throwable: writing a document may overflow the stack, or fail with any error of the objects it holds
            return sendWritable(documents, e);
        }
    }

    /**
     * Gets the client to send a request with, replacing the one this delivery created once a thread of it ended, with
     * an {@link OutOfMemoryError} the application survived for instance: HttpClient does not start it again, and leaves
     * the requests without an answer from then on.
     *
     * @return The client
     */
    private synchronized ElasticsearchAsyncClient runningClient() {
        if (clientThreads.stream().anyMatch(thread -> thread.getState() == Thread.State.TERMINATED)) {
            Queue<Thread> threads = new ConcurrentLinkedQueue<>();
            ElasticsearchAsyncClient ended = client;
            client = createClient(getConfiguration(), threads::add);
            clientThreads = threads;
            log.warn("Replaced the Elasticsearch client, a thread of which ended, for lack of memory for instance");
            // Apart, as it waits up to five seconds for the answers its other threads may still receive
            Thread.startVirtualThread(() -> Closer.closeQuietly(ended));
        }
        return client;
    }

    /**
     * Sends the documents of a request that could not be written, without those at fault, which are refused on their
     * own rather than along with all the others.
     *
     * @param documents The documents of the request
     * @param failure   The reason why it could not be written
     * @return The future of the outcome, whose cancellation ends the request
     */
    private CompletableFuture<TransmissionResult<Map<String, Object>>> sendWritable(List<Map<String, Object>> documents,
                                                                                   Throwable failure) {
        Map<Boolean, List<Map<String, Object>>> parts = documents.stream().collect(partitioningBy(this::isWritable));
        List<Map<String, Object>> writable = parts.get(true);
        List<Map<String, Object>> refused = parts.get(false);
        if (writable.isEmpty() || refused.isEmpty()) {
            // Logged with its cause and retried by the library
            return completedFuture(TransmissionResult.failure(failure));
        }

        CompletableFuture<TransmissionResult<Map<String, Object>>> request = sendRequest(writable);
        CompletableFuture<TransmissionResult<Map<String, Object>>> result = request.thenApply(sent -> {
            if (sent instanceof TransmissionResult.Failure) {
                return sent;
            }
            List<Map<String, Object>> rejected = new ArrayList<>(refused);
            if (sent instanceof TransmissionResult.PartialFailure<Map<String, Object>> partial) {
                rejected.addAll(partial.rejected());
            }
            return TransmissionResult.partialFailure(rejected, failure);
        });
        result.whenComplete((outcome, cause) -> request.cancel(true));
        return result;
    }

    /**
     * Tells whether a document can be written in a request, along with the name of its index: not one holding itself
     * for instance.
     *
     * @param document The document to write
     * @return {@code true} if it can
     */
    private boolean isWritable(Map<String, Object> document) {
        try {
            indexOf(document);
            BinaryData.of(document, runningClient()._jsonpMapper());
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * Tells whether a request failed because of its size, past the one Elasticsearch accepts, or a proxy in front of
     * it, which answers in a format of its own.
     * <p>
     * Elasticsearch closes the connection along with its answer, and the client may find it closed as it sends the
     * rest of the request, before it reads the answer. The JDK then fails with a plain {@link IOException}, "Broken
     * pipe" for instance, the other failures of a connection having a type of their own.
     *
     * @param failure The failure of the request
     * @return {@code true} if it did, or was cut short that way
     */
    static boolean isTooLarge(Throwable failure) {
        return switch (failure) {
            case ElasticsearchException exception -> exception.status() == HttpStatus.SC_REQUEST_TOO_LONG;
            case TransportException exception -> exception.statusCode() == HttpStatus.SC_REQUEST_TOO_LONG;
            default -> failure.getClass() == IOException.class;
        };
    }

    /**
     * The index a document goes to, suffixed with the date of its event in the default time zone of the system,
     * rather than the date it is sent at: a document logged just before midnight, or retried after it, belongs
     * with the others of its day. A document without a {@code datetime} field in the ISO-8601 format, which a
     * converter of its own may leave out, is dated when sent.
     *
     * @param document The document to send
     * @return The name of its index
     */
    String indexOf(Map<String, Object> document) {
        ElasticsearchConfiguration configuration = getConfiguration();
        if (configuration.getIndexSuffix() == null) {
            return configuration.getIndex();
        }
        OffsetDateTime date = null;
        if (document.get("datetime") instanceof String datetime) {
            try {
                date = OffsetDateTime.parse(datetime).atZoneSameInstant(ZoneId.systemDefault()).toOffsetDateTime();
            } catch (DateTimeParseException e) {
                // Written by a converter of its own in another format
            }
        }
        return configuration.generateIndexName(date != null ? date : now());
    }

    /**
     * Turns the response to a bulk request into the outcome of its transmission: only the documents
     * Elasticsearch rejected, for a mapping conflict or a full queue for instance, are retried, the others
     * being created already, and all of them are when the response does not tell them apart.
     *
     * @param documents The documents sent, in the order of the request
     * @param response  The response to the request
     * @return The outcome of the transmission
     */
    static TransmissionResult<Map<String, Object>> toResult(List<Map<String, Object>> documents, BulkResponse response) {
        List<BulkResponseItem> items = response.items();
        reportFailureStore(items);
        if (!response.errors()) {
            return TransmissionResult.success();
        }
        if (items.size() != documents.size()) {
            return TransmissionResult.failure(new IllegalStateException(
                    "Elasticsearch answered " + items.size() + " items to a bulk of " + documents.size() + " documents"));
        }
        if (items.stream().allMatch(item -> item.error() == null)) {
            return TransmissionResult.failure(new IllegalStateException(
                    "Elasticsearch reported errors for a bulk without naming the documents in error"));
        }

        List<Map<String, Object>> rejected = new ArrayList<>();
        BulkResponseItem firstRejection = null;
        for (int i = 0; i < items.size(); i++) {
            BulkResponseItem item = items.get(i);
            // A conflict tells that the document is there already, under the _id an ingest pipeline gives it
            if (item.error() != null && item.status() != HttpStatus.SC_CONFLICT) {
                rejected.add(documents.get(i));
                if (firstRejection == null) {
                    firstRejection = item;
                }
            }
        }
        if (firstRejection == null) {
            return TransmissionResult.success();
        }

        BulkResponseItem rejection = firstRejection;
        ElasticsearchException cause = new ElasticsearchException("bulk", ErrorResponse.of(error -> error
                .error(rejection.error())
                .status(rejection.status())));
        return rejected.size() == documents.size()
                ? TransmissionResult.failure(cause)
                : TransmissionResult.partialFailure(rejected, cause);
    }

    /**
     * Reports the documents a data stream refused and Elasticsearch put in its failure store, answering as if they
     * were created. Sent again, they would only end up there once more.
     *
     * @param items The items of the response to a bulk request
     */
    private static void reportFailureStore(List<BulkResponseItem> items) {
        List<String> stores = items.stream()
                .filter(item -> item.failureStore() == FailureStoreStatus.Used)
                .map(BulkResponseItem::index)
                .toList();
        if (!stores.isEmpty()) {
            log.error("Elasticsearch put {} document(s) refused by their data stream in its failure store, which holds the reason: {}",
                    stores.size(), Set.copyOf(stores));
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Counts the action preceding the document in a bulk request as well.
     */
    @Override
    protected long estimateDocumentSize(Map<String, Object> document) {
        return super.estimateDocumentSize(document) + ACTION_OVERHEAD + indexNameLength;
    }

    @Override
    public void close(@Nullable Duration timeout) throws IOException {
        try {
            super.close(timeout);
        } finally {
            synchronized (this) {
                // Ends the connections at once, for which HttpClient waits up to five seconds otherwise
                clientThreads.forEach(Thread::interrupt);
                // Forgotten, for a request still sent after this not to create another client
                clientThreads.clear();
            }
            runningClient().close();
        }
    }

}
