package peergos.shared.util;

import peergos.shared.cbor.*;
import peergos.shared.crypto.asymmetric.*;

import java.util.*;
import java.util.concurrent.*;

public class TimeLimitedClient {

    public static class SignedRequest implements Cborable {
        public final String path;
        /** The request's parameters that say what it does, e.g. which second factor to delete. Servers before these
         *  ignore them. */
        public final SortedMap<String, String> params;
        public final long createdEpochMillis;

        public SignedRequest(String path, SortedMap<String, String> params, long createdEpochMillis) {
            this.path = path;
            this.params = params;
            this.createdEpochMillis = createdEpochMillis;
        }

        public SignedRequest(String path, long createdEpochMillis) {
            this(path, new TreeMap<>(), createdEpochMillis);
        }

        public static SignedRequest now(String path, SortedMap<String, String> params) {
            return new SignedRequest(path, params, System.currentTimeMillis());
        }

        @Override
        public CborObject toCbor() {
            SortedMap<String, Cborable> state = new TreeMap<>();
            state.put("p", new CborObject.CborString(path));
            state.put("t", new CborObject.CborLong(createdEpochMillis));
            if (! params.isEmpty()) {
                SortedMap<String, Cborable> q = new TreeMap<>();
                params.forEach((k, v) -> q.put(k, new CborObject.CborString(v)));
                state.put("q", CborObject.CborMap.build(q));
            }
            return CborObject.CborMap.build(state);
        }

        public CompletableFuture<byte[]> sign(SecretSigningKey signer) {
            return signer.signMessage(serialize(), SigningDomain.TIME_LIMITED);
        }

        public static SignedRequest fromCbor(Cborable cbor) {
            if (! (cbor instanceof CborObject.CborMap))
                throw new IllegalStateException("Invalid cbor for SignedRequest! " + cbor);
            CborObject.CborMap m = (CborObject.CborMap) cbor;
            String path = m.getString("p");
            long created = m.getLong("t");
            SortedMap<String, String> params = new TreeMap<>();
            if (m.containsKey("q")) {
                CborObject.CborMap q = (CborObject.CborMap) m.get("q");
                for (String k : q.keySet())
                    params.put(k, q.getString(k));
            }
            return new SignedRequest(path, params, created);
        }
    }

    /** @param keysAndValues alternating */
    public static SortedMap<String, String> params(String... keysAndValues) {
        SortedMap<String, String> res = new TreeMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2)
            res.put(keysAndValues[i], keysAndValues[i + 1]);
        return res;
    }

    public static CompletableFuture<byte[]> signNow(SecretSigningKey signer) {
        byte[] time = new CborObject.CborLong(System.currentTimeMillis()).serialize();
        return signer.signMessage(time, SigningDomain.TIME_LIMITED);
    }
}
