package peergos.shared.util;

import peergos.shared.cbor.*;
import peergos.shared.user.*;

import java.util.*;
import java.util.concurrent.*;

/** Where a request's signature goes. A small one stays in the URL, which every server version reads. A big one,
 *  e.g. an SLH-DSA signature at about 34 KB as hex, would be over the usual 8 KB request header limit, so goes in
 *  the body instead, and the request has no auth parameter.
 */
public class AuthTransport {
    public static int MAX_URL_AUTH_BYTES = 2048;

    public static boolean inUrl(byte[] auth) {
        return auth.length <= MAX_URL_AUTH_BYTES;
    }

    /** For a request with no body of its own
     *
     * @param url with at least one query parameter already
     */
    public static CompletableFuture<byte[]> send(HttpPoster poster, String url, String param, byte[] auth) {
        if (inUrl(auth))
            return poster.get(url + "&" + param + "=" + ArrayOps.bytesToHex(auth));
        return poster.postUnzip(url, auth);
    }

    /** For a request with a body of its own, which goes with the auth if that doesn't fit in the url
     *
     * @param url with at least one query parameter already
     */
    public static CompletableFuture<byte[]> sendWithBody(HttpPoster poster, String url, String param, byte[] auth, byte[] body, boolean unzip) {
        if (inUrl(auth))
            return poster.post(url + "&" + param + "=" + ArrayOps.bytesToHex(auth), body, unzip);
        return poster.post(url, wrap(auth, body), unzip);
    }

    public static byte[] wrap(byte[] auth, byte[] body) {
        SortedMap<String, Cborable> state = new TreeMap<>();
        state.put("a", new CborObject.CborByteArray(auth));
        state.put("b", new CborObject.CborByteArray(body));
        return CborObject.CborMap.build(state).serialize();
    }

    /** @return the auth and the request's own body */
    public static Pair<byte[], byte[]> unwrap(byte[] wrapped) {
        CborObject.CborMap m = (CborObject.CborMap) CborObject.fromByteArray(wrapped);
        return new Pair<>(m.getByteArray("a"), m.getByteArray("b"));
    }
}
