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

    public VerifyingBatCave(BatCave target, CoreNode core, ContentAddressedStorage storage, TimeLimitedAuth auth) {
        this.target = target;
        this.core = core;
        this.storage = storage;
        this.auth = auth;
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
        TimeLimited.isAllowed(Constants.BATS_URL + "addBat", signedRequest, 300, storage, identity(username));
        return target.addBat(username, id, bat, signedRequest);
    }
}
