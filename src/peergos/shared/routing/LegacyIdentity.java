package peergos.shared.routing;

import peergos.shared.cbor.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;

import java.util.*;
import java.util.stream.*;

/** An identity from a pin of the PKI's state (remove-pki §4.1): its chain of owner keys, each signed over by the
 *  one before, with no commitments, and the providers its last claim names. It is named by its last owner, and every
 *  earlier owner resolves to it. Once that is an SLH-DSA key, the key writes the first commitment, as an inception for
 *  itself. One still on Ed25519 waits for a later pin to include its rotation to SLH-DSA, which the PKI takes only
 *  with its home server's approval.
 */
public final class LegacyIdentity implements Cborable {
    public final String username;
    public final List<PublicKeyHash> owners;
    public final PublicSigningKey currentKey;
    public final List<Multihash> providers;

    public LegacyIdentity(String username, List<PublicKeyHash> owners, PublicSigningKey currentKey, List<Multihash> providers) {
        if (owners.isEmpty())
            throw new IllegalStateException("A legacy identity has at least one owner");
        this.username = username;
        this.owners = Collections.unmodifiableList(new ArrayList<>(owners));
        this.currentKey = currentKey;
        this.providers = Collections.unmodifiableList(providers.stream()
                .map(Multihash::bareMultihash)
                .collect(Collectors.toList()));
    }

    public PublicKeyHash identity() {
        return owners.get(owners.size() - 1);
    }

    @Override
    public boolean equals(Object o) {
        if (! (o instanceof LegacyIdentity))
            return false;
        LegacyIdentity other = (LegacyIdentity) o;
        return username.equals(other.username) && owners.equals(other.owners) && currentKey.equals(other.currentKey)
                && providers.equals(other.providers);
    }

    @Override
    public int hashCode() {
        return Objects.hash(username, owners, currentKey, providers);
    }

    @Override
    public CborObject toCbor() {
        Map<String, Cborable> m = new TreeMap<>();
        m.put("u", new CborObject.CborString(username));
        m.put("o", new CborObject.CborList(owners));
        m.put("k", currentKey.toCbor());
        m.put("p", RoutingCbor.peerIds(providers));
        return CborObject.CborMap.build(m);
    }

    public static LegacyIdentity fromCbor(Cborable cbor) {
        CborObject.CborMap m = RoutingCbor.map(cbor, "LegacyIdentity");
        return new LegacyIdentity(m.getString("u"),
                m.getList("o", PublicKeyHash::fromCbor),
                PublicSigningKey.fromCbor(m.get("k")),
                RoutingCbor.peerIds(m.get("p")));
    }
}
