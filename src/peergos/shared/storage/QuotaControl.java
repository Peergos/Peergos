package peergos.shared.storage;

import peergos.shared.crypto.asymmetric.SigningDomain;

import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** The interface for getting and requesting your space quota
 *
 */
public interface QuotaControl {

    CompletableFuture<PaymentProperties> getPaymentProperties(PublicKeyHash owner, boolean newClientSecret, byte[] signedTime);

    CompletableFuture<Long> getQuota(PublicKeyHash owner, byte[] signedTime);

    CompletableFuture<PaymentProperties> requestQuota(PublicKeyHash owner, byte[] signedRequest, long usage);

    default CompletableFuture<PaymentProperties> requestQuota(String username, SigningPrivateKeyAndPublicHash identity, long space, boolean annual) {
        SpaceUsage.SpaceRequest req = new SpaceUsage.SpaceRequest(username, space, annual, System.currentTimeMillis(), Optional.empty());
        return identity.secret.signMessage(req.serialize(), SigningDomain.SPACE_REQUEST)
                .thenCompose(signedRequest -> requestQuota(identity.publicKeyHash, signedRequest, 0));
    }

    class LabelledSignedSpaceRequest implements Cborable {
        public final String username;
        public final byte[] signedRequest;

        public LabelledSignedSpaceRequest(String username, byte[] signedRequest) {
            this.username = username;
            this.signedRequest = signedRequest;
        }

        public String getUsername() {
            return username;
        }

        @Override
        public CborObject toCbor() {
            Map<String, Cborable> props = new TreeMap<>();
            props.put("u", new CborObject.CborString(username));
            props.put("r", new CborObject.CborByteArray(signedRequest));
            return CborObject.CborMap.build(props);
        }

        public static LabelledSignedSpaceRequest fromCbor(Cborable cbor) {
            CborObject.CborMap map = (CborObject.CborMap) cbor;
            String username = map.getString("u");
            byte[] req = map.getByteArray("r");
            return new LabelledSignedSpaceRequest(username, req);
        }

        /** What an admin signs to reject this. An approval signs this request itself, and Ed25519 keys ignore the
         *  signing domain, so the two have to differ or a rejection could be replayed as an approval. */
        public CborObject toRejection() {
            Map<String, Cborable> props = new TreeMap<>();
            props.put("reject", this);
            return CborObject.CborMap.build(props);
        }

        public static LabelledSignedSpaceRequest fromRejection(Cborable cbor) {
            return ((CborObject.CborMap) cbor).get("reject", LabelledSignedSpaceRequest::fromCbor);
        }
    }

    class SpaceRequest implements Cborable {
        public final String username;
        public final long bytes;
        public final boolean annual;
        public final long utcMillis;
        Optional<byte[]> paymentProof;

        public SpaceRequest(String username, long bytes, boolean annual, long utcMillis, Optional<byte[]> paymentProof) {
            if (paymentProof.isPresent() && paymentProof.get().length > 4096)
                throw new IllegalStateException("Payment proof too big!");
            this.username = username;
            this.bytes = bytes;
            this.annual = annual;
            this.utcMillis = utcMillis;
            this.paymentProof = paymentProof;
        }

        public long getSizeInBytes() {
            return bytes;
        }

        @Override
        public CborObject toCbor() {
            Map<String, Cborable> props = new TreeMap<>();
            props.put("u", new CborObject.CborString(username));
            props.put("s", new CborObject.CborLong(bytes));
            props.put("a", new CborObject.CborBoolean(annual));
            props.put("t", new CborObject.CborLong(utcMillis));
            if (paymentProof.isPresent())
                props.put("p", new CborObject.CborByteArray(paymentProof.get()));
            return CborObject.CborMap.build(props);
        }

        public static SpaceRequest fromCbor(Cborable cbor) {
            CborObject.CborMap map = (CborObject.CborMap) cbor;
            String username = map.getString("u");
            long bytes = map.getLong("s");
            boolean annual = map.getBoolean("a", false);
            long time = map.getLong("t");
            Optional<byte[]> proof = map.getOptionalByteArray("p");
            return new SpaceRequest(username, bytes, annual, time, proof);
        }

        @Override
        public String toString() {
            return username + " " + (bytes/1024/1024) + " MiB " + LocalDateTime.ofEpochSecond(utcMillis/1000, 0, ZoneOffset.UTC);
        }
    }
}
