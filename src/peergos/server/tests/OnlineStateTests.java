package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.net.*;
import peergos.server.sql.*;
import peergos.server.util.Sqlite;
import peergos.shared.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.io.*;
import java.net.*;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** When the desktop and Android apps use what is on the device in place of the server */
public class OnlineStateTests {
    private static final PublicKeyHash KEY = PublicKeyHash.NULL;
    private static final byte[] OLD = {1}, NEW = {2};

    /** What the server says when asked whether it is there: nothing at all while this is pending */
    private volatile CompletableFuture<Boolean> there = Futures.of(true);
    private final AtomicInteger asked = new AtomicInteger();
    private final OnlineState online = new OnlineState(() -> {
        asked.incrementAndGet();
        return there;
    });

    private CompletableFuture<String> read(CompletableFuture<String> server) {
        return online.orElse(() -> server, () -> Futures.of("device"));
    }

    /** Why there is no answer: a TimeoutException while there may still be one */
    private static Throwable failure(CompletableFuture<?> call) {
        try {
            throw new AssertionError("Answered " + call.get(4, TimeUnit.SECONDS));
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            return e;
        }
    }

    private static Throwable timeout() {
        return new SocketTimeoutException("Socket timeout on: https://example.org/peergos/v0/core/getChain");
    }

    /** As the java and Android clients report them, wrapped as a future passes them on */
    private static List<Throwable> unanswered() {
        return Arrays.asList(timeout(), new RateLimitException(), new CompletionException(timeout()),
                new IOException("HTTP 502: Bad Gateway retrieving core/getChain"),
                new IOException("unexpected end of stream"));
    }

    @Test
    public void unansweredCallsMeanOfflineOnlyIfTheServerIsGone() {
        for (Throwable t : unanswered()) {
            there = Futures.of(true);
            Assert.assertFalse(t + " with the server there", online.isUnreachable(t).join());
            Assert.assertTrue(online.isOnline());
            there = Futures.of(false);
            Assert.assertTrue(t + " with the server gone", online.isUnreachable(t).join());
            Assert.assertFalse(online.isOnline());
            there = Futures.of(true);
            Assert.assertEquals("server", read(Futures.of("server")).join());
            Assert.assertTrue(online.isOnline());
        }
    }

    @Test
    public void aRefusedConnectionNeedsNoCheck() {
        Assert.assertTrue(online.isUnreachable(new ConnectException("Connection refused")).join());
        Assert.assertTrue(online.isUnreachable(new RuntimeException("java.net.UnknownHostException: example.org")).join());
        Assert.assertFalse(online.isOnline());
        Assert.assertEquals(0, asked.get());
    }

    /** A page goes on without its server only once it is refused */
    @Test
    public void aPageGoesByARefusedConnectionOnly() {
        there = Futures.of(false);
        OnlineState page = new OnlineState(() -> there, true);
        for (Throwable t : unanswered())
            Assert.assertTrue(failure(page.orElse(() -> Futures.errored(t), () -> Futures.of("device"))) instanceof ExecutionException);
        CompletableFuture<String> slow = new CompletableFuture<>();
        Assert.assertTrue(failure(page.orElse(() -> slow, () -> Futures.of("device"))) instanceof TimeoutException);
        Assert.assertTrue(page.isOnline());
        Throwable refused = new RuntimeException("ConnectException: Unable to connect");
        Assert.assertEquals("device", page.orElse(() -> Futures.errored(refused), () -> Futures.of("device")).join());
        Assert.assertFalse(page.isOnline());
    }

    @Test
    public void whatTheServerSaysIsNeverOffline() {
        there = Futures.of(false);
        Assert.assertFalse(online.isUnreachable(new RuntimeException("Incorrect password")).join());
        Assert.assertFalse(online.isUnreachable(new MajorRateLimitException("Rate Limit: too many")).join());
        Assert.assertTrue(online.isOnline());
        Assert.assertEquals(0, asked.get());
    }

    @Test
    public void aServerThatSaysNothingIsAskedOnceAndCountsAsGone() throws Exception {
        there = new CompletableFuture<>();
        CompletableFuture<Boolean> first = online.isUnreachable(timeout()), second = online.isUnreachable(timeout());
        Assert.assertTrue(first.get(20, TimeUnit.SECONDS));
        Assert.assertTrue(second.get(1, TimeUnit.SECONDS));
        Assert.assertEquals(1, asked.get());

        // a read doesn't wait long for it, and only the first one waits at all
        Assert.assertEquals("device", read(Futures.of("server")).get(4, TimeUnit.SECONDS));
        Assert.assertEquals("device", read(Futures.of("server")).get(100, TimeUnit.MILLISECONDS));

        // and it is believed when it does answer
        there.complete(true);
        Assert.assertTrue(online.isOnline());
    }

    @Test
    public void aSlowCallWaitsOnlyForAServerThatIsThere() throws Exception {
        CompletableFuture<String> slow = new CompletableFuture<>();
        CompletableFuture<String> res = read(slow);
        Assert.assertTrue(failure(res) instanceof TimeoutException);
        Assert.assertEquals(1, asked.get());
        slow.complete("server");
        Assert.assertEquals("server", res.join());

        there = Futures.of(false);
        Assert.assertEquals("device", read(new CompletableFuture<>()).get(4, TimeUnit.SECONDS));
        Assert.assertFalse(online.isOnline());

        // with nothing on the device it is still the server's to answer
        there = Futures.of(true);
        CompletableFuture<String> only = new CompletableFuture<>();
        CompletableFuture<String> notHere = online.orElse(() -> only, () -> Futures.errored(new IllegalStateException("Not on this device")));
        there = Futures.of(false);
        Assert.assertTrue(failure(notHere) instanceof TimeoutException);
        only.complete("server");
        Assert.assertEquals("server", notHere.join());
    }

    @Test
    public void aSlowServerIsNotTakenForGone() throws Exception {
        there = new CompletableFuture<>();
        CompletableFuture<String> slow = new CompletableFuture<>();
        CompletableFuture<String> notHere = online.orElse(() -> slow, OnlineState::notHere);
        Assert.assertEquals("device", read(slow).get(8, TimeUnit.SECONDS));
        Assert.assertEquals("device", read(slow).get(2, TimeUnit.SECONDS));
        Assert.assertEquals("server", read(Futures.of("server")).join());
        Assert.assertTrue(failure(notHere) instanceof TimeoutException);
        Assert.assertTrue(online.isOnline());
        slow.complete("server");
        Assert.assertEquals("server", notHere.join());
    }

    @Test
    public void whoeverWaitsMayWaitAgain() throws Exception {
        there = new CompletableFuture<>();
        CompletableFuture<String> twice = read(new CompletableFuture<>())
                .thenApply(first -> first + " " + read(new CompletableFuture<>()).join());
        Assert.assertEquals("device device", twice.get(12, TimeUnit.SECONDS));
    }

    @Test
    public void callsThatNeedTheServerAreNotMadeWhileItIsGone() {
        AtomicInteger made = new AtomicInteger();
        AtomicReference<CompletableFuture<byte[]>> answer = new AtomicReference<>(Futures.errored(timeout()));
        HttpPoster server = new HttpPoster() {
            private CompletableFuture<byte[]> answer() {
                made.incrementAndGet();
                return answer.get();
            }
            public CompletableFuture<byte[]> post(String url, byte[] payload, boolean unzip, int timeoutMillis) {
                return answer();
            }
            public CompletableFuture<byte[]> postUnzip(String url, byte[] payload, int timeoutMillis) {
                return answer();
            }
            public CompletableFuture<byte[]> put(String url, byte[] payload, Map<String, String> headers) {
                return answer();
            }
            public CompletableFuture<byte[]> get(String url, Map<String, String> headers) {
                return answer();
            }
        };
        HttpPoster poster = new OnlinePoster(server, online);
        there = Futures.of(false);
        for (int i=0; i < 3; i++) {
            Throwable t = failure(poster.get("storage/usage"));
            Assert.assertTrue("" + t, RetryStorage.isOffline(t));
        }
        Assert.assertEquals(1, made.get());

        // one that fails with the server there says what the server said, and isn't made twice
        there = Futures.of(true);
        answer.set(Futures.errored(new RuntimeException("No")));
        Throwable t = failure(poster.postUnzip("storage/quota", new byte[0]));
        Assert.assertEquals("No", t.getCause().getMessage());
        Assert.assertEquals(2, made.get());
        answer.set(Futures.of(NEW));
        Assert.assertArrayEquals(NEW, poster.get("storage/usage").join());
    }

    @Test
    public void readsAreFreshAsSoonAsTheServerIsBack() {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<byte[]> current = new AtomicReference<>(OLD);
        MutablePointers server = new MutablePointers() {
            public CompletableFuture<Boolean> setPointer(PublicKeyHash owner, PublicKeyHash writer, byte[] signed) {
                throw new IllegalStateException("Not used by these tests");
            }
            public CompletableFuture<Boolean> setPointers(PublicKeyHash owner, List<SignedPointerUpdate> updates) {
                throw new IllegalStateException("Not used by these tests");
            }
            public CompletableFuture<Optional<byte[]>> getPointer(PublicKeyHash owner, PublicKeyHash writer) {
                return failure.get() != null ? Futures.errored(failure.get()) : Futures.of(Optional.of(current.get()));
            }
            public MutablePointers clearCache() {
                return this;
            }
        };
        Map<PublicKeyHash, byte[]> device = new ConcurrentHashMap<>();
        PointerCache cache = new PointerCache() {
            public CompletableFuture<Boolean> put(PublicKeyHash owner, PublicKeyHash writer, byte[] update) {
                device.put(writer, update);
                return Futures.of(true);
            }
            public CompletableFuture<Optional<byte[]>> get(PublicKeyHash owner, PublicKeyHash writer) {
                return Futures.of(Optional.ofNullable(device.get(writer)));
            }
        };
        MutablePointers pointers = new OfflinePointerCache(server, cache, online);
        for (Throwable t : unanswered()) {
            current.set(OLD);
            Assert.assertArrayEquals(OLD, pointers.getPointer(KEY, KEY).join().get());

            there = Futures.of(false);
            failure.set(t);
            Assert.assertArrayEquals("" + t, OLD, pointers.getPointer(KEY, KEY).join().get());
            Assert.assertFalse(online.isOnline());

            there = Futures.of(true);
            failure.set(null);
            current.set(NEW);
            Assert.assertArrayEquals("" + t, NEW, pointers.getPointer(KEY, KEY).join().get());
            Assert.assertTrue(online.isOnline());
        }

        // having none on the device doesn't mean that there is none
        device.clear();
        there = Futures.of(false);
        failure.set(timeout());
        Assert.assertTrue(RetryStorage.isOffline(failure(pointers.getPointer(KEY, KEY))));
        Assert.assertTrue(RetryStorage.isOffline(failure(pointers.getPointer(KEY, KEY))));
    }

    @Test
    public void aNameNotOnTheDeviceIsNotAnUnknownUser() throws Exception {
        Connection db = new Sqlite.UncloseableConnection(Sqlite.build(":memory:"));
        PkiCache names = new JdbcPkiCache(() -> db, new SqliteCommands());
        Assert.assertTrue(RetryStorage.isOffline(failure(names.getChain("someone"))));
    }
}
