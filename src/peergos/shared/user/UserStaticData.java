package peergos.shared.user;
import java.util.logging.*;

import jsinterop.annotations.JsMethod;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.mlkem.HybridCurve25519MLKEMPublicKey;
import peergos.shared.crypto.symmetric.SymmetricKey;

import java.util.*;
import java.util.function.*;
import java.util.stream.*;

public class UserStaticData implements Cborable {
	private static final Logger LOG = Logger.getGlobal();
	private static final int PADDING_BLOCK_SIZE = 4096;

    private final PaddedCipherText allEntryPoints;

    public UserStaticData(PaddedCipherText allEntryPoints) {
        this.allEntryPoints = allEntryPoints;
    }

    public UserStaticData(EntryPoints login, SymmetricKey rootKey) {
        this(PaddedCipherText.build(rootKey, login, PADDING_BLOCK_SIZE));
    }

    public UserStaticData(List<EntryPoint> staticData,
                          SymmetricKey rootKey,
                          Optional<SigningKeyPair> identity,
                          Optional<BoxingKeyPair> boxer) {
        this(new EntryPoints(EntryPoints.CURRENT_VERSION, staticData, identity, boxer), rootKey);
    }

    public EntryPoints getData(SymmetricKey rootKey) {
        try {
            return allEntryPoints.decrypt(rootKey, EntryPoints::fromCbor);
        } catch (Exception e) {
            throw new IllegalStateException("Incorrect username or password");
        }
    }

    @Override
    public CborObject toCbor() {
        return allEntryPoints.toCbor();
    }

    @JsMethod
    public static UserStaticData fromByteArray(byte[] entryPoints) {
        return UserStaticData.fromCbor(CborObject.fromByteArray(entryPoints));
    }

    public static UserStaticData fromCbor(Cborable cbor) {
        return new UserStaticData(PaddedCipherText.fromCbor(cbor));
    }

    public static class EntryPoints implements Cborable {
        private static final int CURRENT_VERSION = 2;

        private final long version;
        public final List<EntryPoint> entries;
        public final Optional<BoxingKeyPair> boxer; // this is only absent on legacy accounts
        public final Optional<SigningKeyPair> identity; // this is only absent on legacy accounts
        // the identity being replaced, until the chain names the new one, which needs both
        public final Optional<SigningKeyPair> previousIdentity;
        /** How far a recovery after a stolen password has got, until it is finished. */
        public final Optional<Long> securing;

        public EntryPoints(long version,
                           List<EntryPoint> entries,
                           Optional<SigningKeyPair> identity,
                           Optional<BoxingKeyPair> boxer,
                           Optional<SigningKeyPair> previousIdentity,
                           Optional<Long> securing) {
            this.version = version;
            this.entries = entries;
            this.identity = identity;
            this.boxer = boxer;
            this.previousIdentity = previousIdentity;
            this.securing = securing;
        }

        public EntryPoints(long version,
                           List<EntryPoint> entries,
                           Optional<SigningKeyPair> identity,
                           Optional<BoxingKeyPair> boxer,
                           Optional<SigningKeyPair> previousIdentity) {
            this(version, entries, identity, boxer, previousIdentity, Optional.empty());
        }

        public EntryPoints withSecuring(Optional<Long> stage) {
            return new EntryPoints(version, entries, identity, boxer, previousIdentity, stage);
        }

        public EntryPoints(long version,
                           List<EntryPoint> entries,
                           Optional<SigningKeyPair> identity,
                           Optional<BoxingKeyPair> boxer) {
            this(version, entries, identity, boxer, Optional.empty());
        }

        public EntryPoints rotatingTo(SigningKeyPair newIdentity) {
            if (previousIdentity.isPresent())
                throw new IllegalStateException("Already replacing an identity");
            return new EntryPoints(version, entries, Optional.of(newIdentity), boxer, identity, securing);
        }

        public EntryPoints rotated() {
            return new EntryPoints(version, entries, identity, boxer, Optional.empty(), securing);
        }

        public EntryPoints withBoxer(BoxingKeyPair newBoxer) {
            if (!(newBoxer.publicBoxingKey instanceof HybridCurve25519MLKEMPublicKey))
                throw new IllegalStateException("You can only upgrade to post-quantum friending!");
            return new EntryPoints(version, entries, identity, Optional.of(newBoxer), previousIdentity, securing);
        }

        public EntryPoints replaceEntryPoint(Predicate<EntryPoint> existing, EntryPoint updated) {
            List<EntryPoint> replaced = entries.stream()
                    .map(e -> existing.test(e) ? updated : e)
                    .collect(Collectors.toList());
            if (replaced.equals(entries))
                throw new IllegalStateException("No such entry point to replace");
            return new EntryPoints(version, replaced, identity, boxer, previousIdentity, securing);
        }

        public EntryPoints withIdentity(Optional<SigningKeyPair> identity) {
            return new EntryPoints(version, entries, identity, boxer, previousIdentity, securing);
        }

        /** Without any identity key, the current one or one being replaced. */
        public EntryPoints withoutIdentities() {
            return new EntryPoints(version, entries, Optional.empty(), boxer, Optional.empty(), securing);
        }

        public EntryPoints withEntries(List<EntryPoint> entries) {
            return new EntryPoints(version, entries, identity, boxer, previousIdentity, securing);
        }

        public EntryPoints addEntryPoint(EntryPoint entry) {
            List<EntryPoint> updated = Stream.concat(entries.stream(), Stream.of(entry)).collect(Collectors.toList());
            return new EntryPoints(version, updated, identity, boxer, previousIdentity, securing);
        }

        @Override
        public CborObject toCbor() {
            Map<String, Cborable> res = new TreeMap<>();
            res.put("v", new CborObject.CborLong(version));
            res.put("e", new CborObject.CborList(entries.stream()
                    .map(EntryPoint::toCbor)
                    .collect(Collectors.toList())));
            boxer.ifPresent(p -> res.put("b", p));
            identity.ifPresent(p -> res.put("i", p));
            previousIdentity.ifPresent(p -> res.put("p", p));
            securing.ifPresent(n -> res.put("s", new CborObject.CborLong(n)));
            return CborObject.CborMap.build(res);
        }

        public static EntryPoints fromCbor(Cborable cbor) {
            if (! (cbor instanceof CborObject.CborMap))
                throw new IllegalStateException("Incorrect cbor type for EntryPoints: " + cbor);
            CborObject.CborMap m = (CborObject.CborMap) cbor;
            long version = m.getLong("v");
            if (version > CURRENT_VERSION)
                throw new IllegalStateException("Unknown UserStaticData version: " + version);
            Optional<BoxingKeyPair> boxer = m.getOptional("b", BoxingKeyPair::fromCbor);
            Optional<SigningKeyPair> identity = m.getOptional("i", SigningKeyPair::fromCbor);
            Optional<SigningKeyPair> previousIdentity = m.getOptional("p", SigningKeyPair::fromCbor);
            Optional<Long> securing = m.getOptionalLong("s");
            return new EntryPoints(version,
                    m.getList("e")
                            .value.stream()
                            .map(EntryPoint::fromCbor)
                            .collect(Collectors.toList()),
                    identity,
                    boxer,
                    previousIdentity,
                    securing);
        }
    }
}
