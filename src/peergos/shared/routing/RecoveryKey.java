package peergos.shared.routing;

import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.slhdsa.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.user.*;

import java.util.*;
import java.util.concurrent.*;

/** What a recovery key, kept offline by the user, derives (remove-pki §3.2): the SLH-DSA next identity key the
 *  identity commits to, never derived from the password, and a symmetric key that unwraps the recovery keypair the
 *  home server holds, which decrypts the recovery copies of the login data. It is salted with the identity's name,
 *  which is public, so the recovery key alone recovers the account.
 */
public class RecoveryKey {
    private static final ScryptGenerator KDF = new ScryptGenerator(ScryptGenerator.LOGIN_MEMORY_COST, 8, 1, Slhdsa.SEED_BYTES + 32, "");
    private static final String SALT_PREFIX = "peergos-recovery:";

    public final SigningKeyPair nextIdentity;
    public final SymmetricKey wrapKey;

    private RecoveryKey(SigningKeyPair nextIdentity, SymmetricKey wrapKey) {
        this.nextIdentity = nextIdentity;
        this.wrapKey = wrapKey;
    }

    /** 12 words of 11 bits, 132 bits, as a key's commitment is public, so guesses at it are checked offline. Keys
     *  set before this still recover.
     */
    public static final int MIN_WORDS = 12;

    public static void requireStrong(String recoveryKey) {
        String[] words = recoveryKey.trim().split("[-\\s]+");
        if (words.length < MIN_WORDS || Arrays.stream(words).anyMatch(String::isEmpty))
            throw new IllegalStateException("A recovery key must have at least " + MIN_WORDS + " words");
    }

    public static CompletableFuture<RecoveryKey> derive(String recoveryKey, PublicKeyHash identity, Crypto crypto) {
        String normalised = recoveryKey.trim().toLowerCase();
        if (normalised.isEmpty())
            throw new IllegalStateException("Empty recovery key");
        return crypto.hasher.hashToKeyBytes(SALT_PREFIX + identity, normalised, KDF)
                .thenApply(bytes -> {
                    SlhdsaSecretKey secret = new SlhdsaSecretKey(Arrays.copyOf(bytes, Slhdsa.SEED_BYTES), crypto.slhdsa);
                    SigningKeyPair next = new SigningKeyPair(secret.publicKey(), secret);
                    SymmetricKey wrap = new TweetNaClKey(Arrays.copyOfRange(bytes, Slhdsa.SEED_BYTES, Slhdsa.SEED_BYTES + 32),
                            false, crypto.symmetricProvider, crypto.random);
                    return new RecoveryKey(next, wrap);
                });
    }
}
