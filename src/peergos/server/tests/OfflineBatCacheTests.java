package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

/** The local app answers a request for a user's bats from its cache while the home server can't, but only one its
 *  handler has checked, signed by the identity: only the home server can check an auth key.
 */
public class OfflineBatCacheTests {

    private static final Crypto crypto = Main.initCrypto();

    private static final BatCave refusing = new BatCave() {
        @Override
        public Optional<Bat> getBat(BatId id) {
            return Optional.empty();
        }

        @Override
        public CompletableFuture<List<BatWithId>> getUserBats(String username, byte[] auth) {
            return Futures.errored(new IllegalStateException(AuthKey.UNKNOWN));
        }

        @Override
        public CompletableFuture<Boolean> addBat(String username, BatId id, Bat bat, byte[] auth) {
            return Futures.errored(new IllegalStateException("Offline"));
        }
    };

    private static OfflineBatCache cacheHolding(String username, List<BatWithId> bats) {
        Map<String, List<BatWithId>> held = new HashMap<>(Map.of(username, bats));
        return new OfflineBatCache(refusing, new BatCache() {
            @Override
            public CompletableFuture<List<BatWithId>> getUserBats(String user) {
                return Futures.of(held.getOrDefault(user, List.of()));
            }

            @Override
            public CompletableFuture<Boolean> setUserBats(String user, List<BatWithId> b) {
                held.put(user, b);
                return Futures.of(true);
            }
        });
    }

    @Test
    public void aMadeUpAuthKeyGetsNoCachedBats() {
        Bat bat = Bat.random(crypto.random);
        List<BatWithId> bats = List.of(new BatWithId(bat, BatId.sha256(bat, crypto.hasher).join().id));
        OfflineBatCache offline = cacheHolding("alice", bats);

        byte[] madeUp = new AuthKey.RequestAuth(new byte[AuthKey.ID_BYTES], System.currentTimeMillis(), new byte[32]).serialize();
        try {
            offline.getUserBats("alice", madeUp).join();
            Assert.fail("A made up auth key got the cached bats");
        } catch (CompletionException expected) {
            Assert.assertTrue(expected.getMessage(), expected.getMessage().contains(AuthKey.UNKNOWN));
        }

        // an identity's signature, which the handler checked before asking
        SigningKeyPair identity = SigningKeyPair.random(crypto.random, crypto.signer);
        byte[] signed = TimeLimitedClient.signNow(identity.secretSigningKey).join();
        Assert.assertEquals(bats, offline.getUserBats("alice", signed).join());
    }
}
