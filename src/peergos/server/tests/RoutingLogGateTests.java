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
            Assert.assertFalse("nor can anyone recover", routing.recoveryOpen().join());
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
        Assert.assertFalse(hosted.recoveryOpen().join());
        hosted.openRecovery(true);
        Assert.assertFalse("nor without the log running", hosted.recoveryOpen().join());
        hosted.openRecovery(false);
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

    @Test
    public void beforeTheLogIsSyncedOnlyAnIdentityHostedHereCountsAsNeverRotated() {
        PublicKeyHash hosted = identity(1), elsewhere = identity(2);
        peergos.shared.corenode.CoreNode core = (peergos.shared.corenode.CoreNode) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{peergos.shared.corenode.CoreNode.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getUsername"))
                        return Futures.of(args[0].equals(hosted) ? "alice" : "");
                    throw new IllegalStateException("Unexpected call " + method.getName());
                });
        peergos.server.storage.admin.QuotaAdmin quotas = (peergos.server.storage.admin.QuotaAdmin) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{peergos.server.storage.admin.QuotaAdmin.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getQuota") && args.length == 1)
                        return args[0].equals("alice") ? 1024L : 0L;
                    throw new IllegalStateException("Unexpected call " + method.getName());
                });
        AtomicBoolean synced = new AtomicBoolean(false);
        RoutingLookup empty = new RoutingLookup() {
            public Optional<IdentityLog> identity(PublicKeyHash identity) { return Optional.empty(); }
            public Optional<ServerLog> server(peergos.shared.io.ipfs.Multihash peerId) { return Optional.empty(); }
            public RoutingReplica replica() { return null; }
            public boolean isSynced() { return synced.get(); }
        };
        IdentityKeys keys = new HostedIdentityRouting(core, quotas, null, null, List.of(), m -> null, Optional.empty()).keys(empty);

        Assert.assertEquals(Optional.empty(), keys.rotated(hosted).join());
        try {
            keys.rotated(elsewhere).join();
            Assert.fail("an identity hosted elsewhere may have rotated where this server hasn't heard yet");
        } catch (CompletionException e) {
            Assert.assertEquals(RoutingNode.NOT_SYNCED, e.getCause().getMessage());
        }
        synced.set(true);
        Assert.assertEquals(Optional.empty(), keys.rotated(elsewhere).join());
    }

    private static PublicKeyHash identity(int n) {
        byte[] hash = new byte[32];
        hash[0] = (byte) n;
        return new PublicKeyHash(peergos.shared.io.ipfs.Cid.buildCidV1(peergos.shared.io.ipfs.Cid.Codec.DagCbor,
                peergos.shared.io.ipfs.Multihash.Type.sha2_256, hash));
    }
}
