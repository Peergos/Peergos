package peergos.server.tests;

import com.sun.net.httpserver.*;
import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.util.Exceptions;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** What a server refuses for good reaches a client as what it is, and isn't asked for again */
public class ServerRefusalTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Cid hash = crypto.hasher.hash(new byte[]{1, 2, 3}, false).join();
    private static final PublicKeyHash key = new PublicKeyHash(hash);

    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer server;
    private JavaPoster poster;
    private Throwable refusal;

    @Before
    public void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            HttpUtil.replyError(exchange, refusal);
            exchange.close();
        });
        server.start();
        poster = new JavaPoster(new URI("http://localhost:" + server.getAddress().getPort()).toURL(), false);
    }

    @After
    public void stop() {
        server.stop(0);
    }

    private Throwable refused(CompletableFuture<?> call) {
        try {
            call.join();
        } catch (CompletionException e) {
            Assert.assertEquals("requests sent", 1, requests.get());
            return Exceptions.getRootCause(e);
        }
        throw new AssertionError("The server refused, but the call succeeded");
    }

    @Test
    public void lostCasOnAnEmptyPointer() {
        MaybeMultihash present = MaybeMultihash.of(hash), empty = MaybeMultihash.empty();
        for (PointerCasException lost : List.of(new PointerCasException(empty, Optional.empty(), present),
                new PointerCasException(present, Optional.of(3L), empty))) {
            refusal = lost;
            requests.set(0);
            Throwable failure = refused(new RetryMutablePointers(new HttpMutablePointers(poster, poster)).setPointer(key, key, new byte[10]));
            Assert.assertTrue(String.valueOf(failure), failure instanceof PointerCasException);
            Assert.assertEquals(lost.existing, ((PointerCasException) failure).existing);
            Assert.assertEquals(lost.sequence, ((PointerCasException) failure).sequence);
            Assert.assertEquals(lost.claimedExisting, ((PointerCasException) failure).claimedExisting);
        }
    }
}
