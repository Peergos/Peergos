package peergos.server.corenode;

import peergos.shared.corenode.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.storage.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

/** Servers are configured with an identity of the peergos user, which owns the pki key and publishes releases. A
 *  later one is found by following the peergos chain forward from it, through key changes each signed by the key
 *  before, so no release has to name it first.
 */
public class PeergosIdentity {
    public static final String USERNAME = "peergos";

    /**
     * @param chain the peergos chain, as the pki holds it
     * @return the identity the chain names after the configured one, or the configured one if the chain doesn't
     * know it
     */
    public static CompletableFuture<PublicKeyHash> current(PublicKeyHash configured,
                                                           List<UserPublicKeyLink> chain,
                                                           ContentAddressedStorage ipfs) {
        int start = -1;
        for (int i = 0; i < chain.size(); i++)
            if (chain.get(i).owner.equals(configured))
                start = i;
        if (start < 0 || start == chain.size() - 1)
            return Futures.of(configured);
        List<UserPublicKeyLink> forward = chain.subList(start, chain.size());
        return UserPublicKeyLink.validChain(forward, USERNAME, ipfs).thenApply(valid -> {
            if (! valid)
                throw new IllegalStateException("Invalid peergos chain after " + configured);
            return forward.get(forward.size() - 1).owner;
        });
    }
}
