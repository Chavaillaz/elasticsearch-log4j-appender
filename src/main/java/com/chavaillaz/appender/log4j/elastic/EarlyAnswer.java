package com.chavaillaz.appender.log4j.elastic;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;

import org.apache.hc.client5.http.async.AsyncExecCallback;
import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.core5.http.EntityDetails;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.nio.AsyncDataConsumer;
import org.apache.hc.core5.http.nio.CapacityChannel;
import org.apache.hc.core5.http.nio.entity.DiscardingEntityConsumer;
import org.jspecify.annotations.Nullable;

/**
 * Has a request fail with the error a node, or a proxy in front of it, answers before it is sent in full, refusing it
 * because of its size for instance.
 * <p>
 * Over HTTP/2, the HTTP client up to its version 5.6 then ends the request, and declares the exchange complete before it
 * has read the answer, which it lets go of: the request would neither succeed nor fail. It declares the exchange
 * complete once more at the end of the answer, the only time it is passed on here.
 */
final class EarlyAnswer implements AsyncExecCallback, AsyncDataConsumer {

    private final AsyncExecCallback callback;

    /**
     * What reads the body of the answer, which nobody may be interested in.
     */
    private AsyncDataConsumer body = new DiscardingEntityConsumer<>();

    /**
     * Whether the body is being read. Not shared between threads, the one of the connection making all the calls.
     */
    private boolean reading;

    private EarlyAnswer(AsyncExecCallback callback) {
        this.callback = callback;
    }

    /**
     * Has the exchanges of an HTTP client complete once their answer is read.
     *
     * @param httpClient The builder of the HTTP client
     */
    static void addTo(HttpAsyncClientBuilder httpClient) {
        httpClient.addExecInterceptorLast("answer", (request, entity, scope, chain, callback) ->
                chain.proceed(request, entity, scope, new EarlyAnswer(callback)));
    }

    @Override
    public @Nullable AsyncDataConsumer handleResponse(HttpResponse response, @Nullable EntityDetails entity)
            throws HttpException, IOException {
        AsyncDataConsumer consumer = callback.handleResponse(response, entity);
        if (entity == null) {
            // No body to wait for the end of
            return consumer;
        }
        if (consumer != null) {
            body = consumer;
        }
        reading = true;
        return this;
    }

    @Override
    public void updateCapacity(CapacityChannel channel) throws IOException {
        body.updateCapacity(channel);
    }

    @Override
    public void consume(ByteBuffer data) throws IOException {
        body.consume(data);
    }

    @Override
    public void streamEnd(List<? extends Header> trailers) throws HttpException, IOException {
        reading = false;
        body.streamEnd(trailers);
    }

    @Override
    public void completed() {
        if (!reading) {
            callback.completed();
        }
    }

    @Override
    public void handleInformationResponse(HttpResponse response) throws HttpException, IOException {
        callback.handleInformationResponse(response);
    }

    @Override
    public void failed(Exception cause) {
        callback.failed(cause);
    }

    @Override
    public void releaseResources() {
        reading = false;
        body.releaseResources();
    }

}
