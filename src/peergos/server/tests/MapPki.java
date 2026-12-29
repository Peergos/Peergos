package peergos.server.tests;

import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.util.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** A PKI that gives each registered username the chain of identities registered for it */
public class MapPki extends RamPki {
    private final Map<String, List<UserPublicKeyLink>> chains = new HashMap<>();

    public synchronized void register(String username, SigningPrivateKeyAndPublicHash identity) {
        UserPublicKeyLink.Claim claim = UserPublicKeyLink.Claim.build(username, identity.secret,
                LocalDate.now().plusYears(1), Collections.emptyList()).join();
        chains.computeIfAbsent(username, u -> new ArrayList<>())
                .add(new UserPublicKeyLink(identity.publicKeyHash, claim));
    }

    public synchronized void clear(String username) {
        chains.remove(username);
    }

    @Override
    public synchronized CompletableFuture<List<UserPublicKeyLink>> getChain(String username) {
        return Futures.of(new ArrayList<>(chains.getOrDefault(username, Collections.emptyList())));
    }
}
