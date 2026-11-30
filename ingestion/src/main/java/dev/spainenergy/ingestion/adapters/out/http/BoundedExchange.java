package dev.spainenergy.ingestion.adapters.out.http;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Sends a request with a hard deadline on the whole exchange. {@link HttpRequest#timeout} only covers the wait for
 * the response headers, not the body, so a server that trickles the body would otherwise hang the Lambda
 * (verified by experiment in #3).
 */
public final class BoundedExchange {

    private BoundedExchange() {}

    /**
     * @throws HttpTimeoutException if the exchange does not finish within {@code deadline}
     * @throws IOException on any other transport error
     * @throws InterruptedException if the thread is interrupted (the request is cancelled)
     */
    public static HttpResponse<byte[]> send(HttpClient http, HttpRequest request, Duration deadline)
            throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<byte[]>> pending =
                http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            return pending.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            HttpTimeoutException timeout = new HttpTimeoutException("timeout after " + deadline);
            timeout.initCause(e);
            throw timeout;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof HttpTimeoutException timeout) {
                throw timeout;
            }
            if (cause instanceof IOException io) {
                throw io;
            }
            throw new IOException(String.valueOf(cause.getMessage()), cause);
        } catch (InterruptedException e) {
            pending.cancel(true);
            throw e;
        }
    }
}
