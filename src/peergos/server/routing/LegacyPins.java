package peergos.server.routing;

import peergos.shared.io.ipfs.*;

import java.util.*;

/** The pins of the PKI's state this release trusts, oldest first (remove-pki §4.1). A release may add one that
 *  extends the last; none is ever changed or removed. Each server fetches the state a pin names by its hash.
 */
public class LegacyPins {
    public static final List<Cid> PINS = List.of();

    /** Whether accounts may recover with their recovery key: one moment for the whole network, set by the release
     *  once every client, mirror and server runs the routing log, as anything without it rejects a recovered
     *  account (remove-pki Phase 1).
     */
    public static final boolean RECOVERY_OPEN = false;
}
