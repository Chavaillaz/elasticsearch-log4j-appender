package com.chavaillaz.appender.log4j.elastic;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;

import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.nio.AsyncEntityProducer;
import org.apache.hc.core5.http.nio.DataStreamChannel;
import org.apache.hc.core5.http.nio.entity.AsyncEntityProducerWrapper;
import org.jspecify.annotations.Nullable;

/**
 * Has a request announce its length, which the Elasticsearch client leaves out, for a node to refuse one larger than it
 * accepts without reading it.
 * <p>
 * Elasticsearch otherwise refuses it once it has received that much, and may have created its first documents by then
 * when it is short of memory: sent again, they would be created once more.
 * <p>
 * Over HTTP/2, which a proxy in front of Elasticsearch may speak, the HTTP client leaves the length out all the same: a
 * request it ends as soon as it is refused would be malformed with it.
 */
final class RequestLength implements DataStreamChannel {

    /**
     * The number of bytes of the body, produced a first time without being sent.
     */
    private long length;

    /**
     * Whether the body is over.
     */
    private boolean ended;

    private RequestLength() {
        // Created for each request
    }

    /**
     * Has the requests of an HTTP client announce their length.
     *
     * @param httpClient The builder of the HTTP client
     */
    static void addTo(HttpAsyncClientBuilder httpClient) {
        httpClient.addExecInterceptorFirst("length", (request, entity, scope, chain, callback) ->
                chain.proceed(request, measure(entity), scope, callback));
    }

    /**
     * Measures the body of a request, unless its length is known already or it can only be produced once.
     *
     * @param entity The body, if any
     * @return The body, along with its length
     * @throws IOException If it cannot be produced
     */
    private static @Nullable AsyncEntityProducer measure(@Nullable AsyncEntityProducer entity) throws IOException {
        if (entity == null || entity.getContentLength() >= 0 || !entity.isRepeatable()) {
            return entity;
        }
        RequestLength body = new RequestLength();
        while (!body.ended) {
            entity.produce(body);
        }
        // From the start again, to be sent
        entity.releaseResources();
        return new AsyncEntityProducerWrapper(entity) {
            @Override
            public long getContentLength() {
                return body.length;
            }

            @Override
            public boolean isChunked() {
                return false;
            }
        };
    }

    @Override
    public int write(ByteBuffer data) {
        int written = data.remaining();
        data.position(data.limit());
        length += written;
        return written;
    }

    @Override
    public void endStream() {
        ended = true;
    }

    @Override
    public void endStream(@Nullable List<? extends Header> trailers) {
        endStream();
    }

    @Override
    public void requestOutput() {
        // Produced without waiting
    }

}
