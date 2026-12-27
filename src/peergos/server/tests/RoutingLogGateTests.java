package peergos.server.tests;

import org.junit.*;
import peergos.server.routing.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.routing.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class RoutingLogGateTests {

    private static HttpPoster poster(AtomicInteger gets, Throwable error) {
        return (HttpPoster) Proxy.newProxyInstance(HttpPoster.class.getClassLoader(), new Class[]{HttpPoster.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("get")) {
                        gets.incrementAndGet();
                        return Futures.errored(error);
                    }
                    throw new IllegalStateException("Unexpected call " + method.getName());
                });
    }

    @Test
    public void aClientOfAServerWithoutTheLogTreatsEveryIdentityAsNeverRotated() {
        PublicKeyHash identity = new PublicKeyHash(peergos.shared.io.ipfs.Cid.buildCidV1(peergos.shared.io.ipfs.Cid.Codec.DagCbor,
                peergos.shared.io.ipfs.Multihash.Type.id, new byte[36]));
        for (Throwable notFound : List.of(new HttpFileNotFoundException(),
                new java.io.IOException("Unexpected Error. Status code: 404"))) {
            AtomicInteger gets = new AtomicInteger();
            IdentityRouting routing = IdentityRouting.ifRunning(new IdentityRouting.HTTP(poster(gets, notFound)));
            Assert.assertFalse(routing.runsLog().join());
            Assert.assertEquals(List.of(), routing.rotations(identity).join());
            Assert.assertFalse(routing.status(identity).join().running);
            Assert.assertEquals("the answer is kept", 1, gets.get());
        }
    }

    @Test
    public void anyOtherFailureIsAskedAgainRatherThanTakenAsNoLog() {
        AtomicInteger gets = new AtomicInteger();
        IdentityRouting routing = IdentityRouting.ifRunning(new IdentityRouting.HTTP(poster(gets, new RateLimitException())));
        for (int i = 0; i < 2; i++)
            try {
                routing.runsLog().join();
                Assert.fail("a refusal isn't an answer");
            } catch (CompletionException expected) {}
        Assert.assertEquals(2, gets.get());
    }

    @Test
    public void recoveryIsRefusedUntilItIsOpened() {
        HostedIdentityRouting hosted = new HostedIdentityRouting(null, null, null, null, List.of(), m -> null, Optional.empty());
        try {
            hosted.recoveryData(null, null, new byte[0]).join();
            Assert.fail();
        } catch (CompletionException e) {
            Assert.assertTrue(e.getCause().getMessage().contains("isn't open"));
        }
        try {
            hosted.recover(null, null, null, null).join();
            Assert.fail();
        } catch (CompletionException e) {
            Assert.assertTrue(e.getCause().getMessage().contains("isn't open"));
        }
    }
}
