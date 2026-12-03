package peergos.server.storage.auth;

import peergos.server.util.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

/** The home server's side of a user's BATs, where an auth key registered here can authorise listing them */
public class VerifyingBatCave implements BatCave {

    private final BatCave target;
    private final CoreNode core;
    private final ContentAddressedStorage storage;
    private final TimeLimitedAuth auth;
    private final Hasher hasher;

    public VerifyingBatCave(BatCave target, CoreNode core, ContentAddressedStorage storage, TimeLimitedAuth auth, Hasher hasher) {
        this.target = target;
        this.core = core;
        this.storage = storage;
        this.auth = auth;
        this.hasher = hasher;
    }

    private PublicKeyHash identity(String username) {
        return core.getPublicKeyHash(username).join()
                .orElseThrow(() -> new IllegalStateException("Unknown user " + username));
    }

    @Override
    public Optional<Bat> getBat(BatId id) {
        return target.getBat(id);
    }

    @Override
    public CompletableFuture<List<BatWithId>> getUserBats(String username, byte[] signedRequest) {
        auth.isAllowed(Constants.BATS_URL + "getUserBats", signedRequest, 300, storage, identity(username));
        return target.getUserBats(username, signedRequest);
    }

    @Override
    public CompletableFuture<Boolean> addBat(String username, BatId id, Bat bat, byte[] signedRequest) {
        TimeLimited.isAllowed(Constants.BATS_URL + "addBat", BatCave.addBatParams(id), signedRequest, 300, storage, identity(username));
        if (! BatId.sha256(bat, hasher).join().equals(id))
            throw new IllegalStateException("Invalid BAT id for BAT");
        return target.addBat(username, id, bat, signedRequest);
    }
}
