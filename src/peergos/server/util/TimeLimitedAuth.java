package peergos.server.util;

import peergos.server.login.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;

import java.security.*;
import java.util.*;

/** Checks an owner's time-limited auth: an auth key registered with this server, or else their identity's signature */
public class TimeLimitedAuth {
    public static final TimeLimitedAuth IDENTITY_ONLY = new TimeLimitedAuth(Optional.empty(), null);

    private final Optional<AuthKeyStore> keys;
    private final Hasher hasher;

    public TimeLimitedAuth(Optional<AuthKeyStore> keys, Hasher hasher) {
        this.keys = keys;
        this.hasher = hasher;
    }

    public TimeLimitedAuth(AuthKeyStore keys, Hasher hasher) {
        this(Optional.of(keys), hasher);
    }

    /** For a TimeLimitedClient.SignedRequest for path
     *
     * @return The time in milliseconds UTC that was signed and valid
     */
    public long isAllowed(String path, byte[] auth, int durationSeconds, ContentAddressedStorage ipfs, PublicKeyHash owner) {
        return isAllowed(path, new TreeMap<>(), auth, durationSeconds, ipfs, owner);
    }

    public long isAllowed(String path, SortedMap<String, String> params, byte[] auth, int durationSeconds, ContentAddressedStorage ipfs, PublicKeyHash owner) {
        Optional<AuthKey.RequestAuth> keyed = AuthKey.RequestAuth.parse(auth);
        if (keyed.isPresent())
            return isAllowed(path, params, keyed.get(), durationSeconds, owner);
        return TimeLimited.isAllowed(path, params, auth, durationSeconds, ipfs, owner);
    }

    /** For an identity's signed time, which isn't bound to a path, or an auth key's auth, which is
     *
     * @return The time in milliseconds UTC that was signed and valid
     */
    public long isAllowedTime(String path, byte[] auth, int durationSeconds, ContentAddressedStorage ipfs, PublicKeyHash owner) {
        Optional<AuthKey.RequestAuth> keyed = AuthKey.RequestAuth.parse(auth);
        if (keyed.isPresent())
            return isAllowed(path, new TreeMap<>(), keyed.get(), durationSeconds, owner);
        return TimeLimited.isAllowedTime(auth, durationSeconds, ipfs, owner);
    }

    public long isAllowed(String path, SortedMap<String, String> params, AuthKey.RequestAuth auth, int durationSeconds, PublicKeyHash owner) {
        if (keys.isEmpty())
            throw new IllegalStateException("Auth keys aren't supported here");
        AuthKeyStore.Stored key = keys.get().get(owner, auth.keyId)
                .orElseThrow(() -> new IllegalStateException(AuthKey.UNKNOWN));
        long now = System.currentTimeMillis();
        if (key.expiryMillis() <= now)
            throw new IllegalStateException(AuthKey.UNKNOWN);
        if (Math.abs(now - auth.millis) > durationSeconds * 1_000L)
            throw new IllegalStateException("Stale auth time, is your clock accurate?");
        byte[] expected = AuthKey.computeSignature(auth.keyId, key.secret(), owner, path, params, auth.millis, hasher).join();
        if (! MessageDigest.isEqual(expected, auth.signature))
            throw new IllegalStateException("Invalid auth key signature");
        return auth.millis;
    }
}
