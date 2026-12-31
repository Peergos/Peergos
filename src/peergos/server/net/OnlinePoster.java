package peergos.server.net;

import peergos.shared.*;
import peergos.shared.user.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** For calls that nothing on this device can answer. While the server can't be reached they say so straight away,
 *  rather than after their time limit: the page makes a dozen as it starts, and they use up a browser's connections.
 *  Not for blocks, whose retries see a transfer through a restart of the server.
 */
public class OnlinePoster implements HttpPoster {
    private final HttpPoster target;
    private final OnlineState online;

    public OnlinePoster(HttpPoster target, OnlineState online) {
        this.target = target;
        this.online = online;
    }

    private CompletableFuture<byte[]> call(Supplier<CompletableFuture<byte[]>> call) {
        return online.orElse(call, OnlineState::notHere);
    }

    @Override
    public CompletableFuture<byte[]> post(String url, byte[] payload, boolean unzip, int timeoutMillis) {
        return call(() -> target.post(url, payload, unzip, timeoutMillis));
    }

    @Override
    public CompletableFuture<byte[]> postUnzip(String url, byte[] payload, int timeoutMillis) {
        return call(() -> target.postUnzip(url, payload, timeoutMillis));
    }

    @Override
    public CompletableFuture<byte[]> put(String url, byte[] payload, Map<String, String> headers) {
        return call(() -> target.put(url, payload, headers));
    }

    @Override
    public CompletableFuture<byte[]> get(String url, Map<String, String> headers) {
        return call(() -> target.get(url, headers));
    }

    @Override
    public CompletableFuture<byte[]> get(String url) {
        return call(() -> target.get(url));
    }
}
