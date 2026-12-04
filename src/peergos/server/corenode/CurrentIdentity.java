package peergos.server.corenode;

import peergos.shared.corenode.*;
import peergos.shared.crypto.hash.*;

import java.util.*;

/** An identity the chain no longer names was replaced, e.g. an Ed25519 one by an SLH-DSA one, and once Ed25519 is
 *  broken anyone can sign as it. So what is keyed by an identity takes only the current one.
 */
public class CurrentIdentity {

    /** @return the username whose identity the chain names as key now */
    public static String require(CoreNode core, PublicKeyHash key) {
        String username = core.getUsername(key).join();
        if (! core.getPublicKeyHash(username).join().equals(Optional.of(key)))
            throw new IllegalStateException("Only the current identity of " + username + " can make this request");
        return username;
    }

    /** Whether key was an identity of username's that the chain has since replaced */
    public static boolean isReplaced(CoreNode core, String username, PublicKeyHash key) {
        List<UserPublicKeyLink> chain = core.getChain(username).join();
        for (int i = 0; i < chain.size() - 1; i++)
            if (chain.get(i).owner.equals(key) && ! chain.get(chain.size() - 1).owner.equals(key))
                return true;
        return false;
    }
}
