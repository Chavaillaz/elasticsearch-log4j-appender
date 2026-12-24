package com.chavaillaz.appender.log4j.elastic;

import static org.apache.hc.client5.http.impl.ChainElement.CONNECT;

import java.util.concurrent.CancellationException;

import org.apache.hc.client5.http.async.AsyncExecChain.Scope;
import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.core5.concurrent.CancellableDependency;
import org.apache.hc.core5.concurrent.ComplexCancellable;

/**
 * Has the cancellation of a request end its exchange with the node, closing their connection.
 * <p>
 * The HTTP client passes a cancellation on to the last step registered for the request: the lease of a
 * connection, its opening, or the exchange. On a connection used before, this is the lease, registered once the
 * exchange it allows has begun, and the exchange itself ignores a cancellation once the node began to answer with
 * an error: a node sending something now and then, without ever completing its answer, would hold the connection
 * for good. The cancellation fails the exchange here, at once or as soon as it begins, the opening of a connection
 * ending by itself.
 */
final class RequestCancellation {

    /**
     * The name of the attribute of a request holding what cancels its exchange.
     */
    private static final String EXCHANGE = RequestCancellation.class.getName();

    private RequestCancellation() {
        // Static methods only
    }

    /**
     * Has the requests of an HTTP client end when cancelled.
     *
     * @param httpClient The builder of the HTTP client
     */
    static void addTo(HttpAsyncClientBuilder httpClient) {
        httpClient.addExecInterceptorBefore(CONNECT.name(), "cancellation", (request, entity, scope, chain, callback) -> {
            CancellableDependency exchange = new ComplexCancellable();
            scope.cancellableDependency.setDependency(exchange);
            scope.clientContext.setAttribute(EXCHANGE, exchange);
            // The lease and the opening of the connection are registered elsewhere, not to take its place
            Scope connecting = new Scope(scope.exchangeId, scope.route, scope.originalRequest, new ComplexCancellable(),
                    scope.clientContext, scope.execRuntime, scope.scheduler, scope.execCount);
            chain.proceed(request, entity, connecting, callback);
        });
        // Called once the connection is open, right before the exchange
        httpClient.addExecInterceptorLast("exchange", (request, entity, scope, chain, callback) -> {
            CancellableDependency exchange = (CancellableDependency) scope.clientContext.getAttribute(EXCHANGE);
            chain.proceed(request, entity, scope, callback);
            exchange.setDependency(() -> {
                callback.failed(new CancellationException("The request was cancelled"));
                return true;
            });
        });
    }

}
