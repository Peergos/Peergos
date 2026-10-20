package peergos.shared.user;

import java.util.*;
import java.util.concurrent.*;

public interface HttpPoster {

    CompletableFuture<byte[]> post(String url, byte[] payload, boolean unzip, int timeoutMillis);

    default CompletableFuture<byte[]> post(String url, byte[] payload, boolean unzip) {
        return post(url, payload, unzip, 15_000);
    }

    CompletableFuture<byte[]> postUnzip(String url, byte[] payload, int timeoutMillis);

    /** Neither decompresses the response nor reads more than maxBytes of it, for a server that might send anything. */
    default CompletableFuture<byte[]> postBounded(String url, byte[] payload, int timeoutMillis, int maxBytes) {
        return post(url, payload, false, timeoutMillis).thenApply(res -> {
            if (res.length > maxBytes)
                throw new IllegalStateException("Response exceeds " + maxBytes + " bytes");
            return res;
        });
    }

    int DEFAULT_TIMEOUT_MILLIS = 15_000;

    default CompletableFuture<byte[]> postUnzip(String url, byte[] payload) {
        return postUnzip(url, payload, DEFAULT_TIMEOUT_MILLIS);
    }

    CompletableFuture<byte[]> put(String url, byte[] payload, Map<String, String> headers);

    /** How many requests to one host this poster runs at once, beyond which they queue in no order we control */
    default int maxConnectionsPerHost() {
        return Integer.MAX_VALUE;
    }

    /** Send puts to the origin of this page through it, where that saves a CORS preflight each */
    default void useS3Uploader(String pageUrl) {}

    default CompletableFuture<byte[]> put(String url, byte[] payload, Map<String, String> headers, int timeoutMillis) {
        return put(url, payload, headers);
    }

    CompletableFuture<byte[]> get(String url, Map<String, String> headers);

    default CompletableFuture<byte[]> get(String url) {
        // This changes to a POST with an empty body
        // The reason for this is browsers allow any website to do a get request to localhost
        // but they block POST requests. So this prevents random websites from calling APIs on localhost
        return postUnzip(url, new byte[0]);
    }

}
