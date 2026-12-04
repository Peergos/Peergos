package peergos.shared.storage.auth;

import peergos.shared.crypto.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

/** This is used to store a mirror bat (or two during rotations) for each user.
 *
 */
public interface BatCave {

    Optional<Bat> getBat(BatId id);

    CompletableFuture<List<BatWithId>> getUserBats(String username, byte[] auth);

    CompletableFuture<Boolean> addBat(String username, BatId id, Bat bat, byte[] auth);

    default CompletableFuture<List<BatWithId>> getUserBats(String username, SigningPrivateKeyAndPublicHash identity) {
        TimeLimitedClient.SignedRequest req =
                new TimeLimitedClient.SignedRequest(Constants.BATS_URL + "getUserBats", System.currentTimeMillis());
        return req.sign(identity.secret)
                .thenCompose(auth -> getUserBats(username, auth));
    }

    /** The BAT itself isn't signed, as a server checks its id is its hash */
    static SortedMap<String, String> addBatParams(BatId id) {
        return TimeLimitedClient.params("batid", id.id.toString());
    }

    default CompletableFuture<Boolean> addBat(String username, BatId id, Bat bat, SigningPrivateKeyAndPublicHash identity) {
        TimeLimitedClient.SignedRequest req =
                TimeLimitedClient.SignedRequest.now(Constants.BATS_URL + "addBat", addBatParams(id));
        return req.sign(identity.secret)
                .thenCompose(auth -> addBat(username, id, bat, auth));
    }
}
