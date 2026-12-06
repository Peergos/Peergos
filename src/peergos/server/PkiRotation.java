package peergos.server;

import peergos.server.corenode.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.password.*;
import peergos.shared.login.mfa.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** Replaces the pki key with a hybrid one, then the peergos identity with an SLH-DSA one, on a pki server that
 *  nobody else can reach meanwhile. The new key's files sit beside the current keyfile, with NEW_SUFFIX, until both
 *  are done, so a rerun after an interruption carries on with the same key.
 */
public class PkiRotation {
    public static final String PKI_KEY_NAME = "pki";
    public static final String NEW_SUFFIX = ".new", OLD_SUFFIX = ".old";
    /** Set by pki-rotate, whose own server is the one that may start part way through a rotation */
    public static volatile boolean rotating = false;

    public static SigningKeyPair readKey(Path secretFile, Path publicFile, String keyfilePassword, Crypto crypto) {
        try {
            PublicSigningKey pub = PublicSigningKey.fromByteArray(Files.readAllBytes(publicFile));
            SecretSigningKey secret = SecretSigningKey.fromCbor(CborObject.fromByteArray(PasswordProtected.decryptWithPassword(
                    CborObject.fromByteArray(Files.readAllBytes(secretFile)), keyfilePassword,
                    crypto.hasher, crypto.symmetricProvider, crypto.random)));
            return new SigningKeyPair(pub, secret);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static SigningKeyPair currentKey(Args a, Crypto crypto) {
        return readKey(a.fromPeergosDir("pki.secret.key.path"), a.fromPeergosDir("pki.public.key.path"),
                a.getArg("pki.keyfile.password"), crypto);
    }

    private static Path withSuffix(Path p, String suffix) {
        return p.resolveSibling(p.getFileName() + suffix);
    }

    /** The key a rotation moves to: the one an interrupted rotation made, or a new hybrid key */
    public static SigningKeyPair newKey(Args a, Crypto crypto) {
        Path secretFile = withSuffix(a.fromPeergosDir("pki.secret.key.path"), NEW_SUFFIX);
        Path publicFile = withSuffix(a.fromPeergosDir("pki.public.key.path"), NEW_SUFFIX);
        String password = a.getArg("pki.keyfile.password");
        if (Files.exists(secretFile) && Files.exists(publicFile))
            return readKey(secretFile, publicFile, password, crypto);
        SigningKeyPair pair = SigningKeyPair.randomHybrid(crypto.random, crypto.signer, crypto.mldsa);
        try {
            Files.write(secretFile, PasswordProtected.encryptWithPassword(pair.secretSigningKey.toCbor().toByteArray(),
                    password, crypto.hasher, crypto.symmetricProvider, crypto.random).serialize());
            Files.write(publicFile, pair.publicSigningKey.toCbor().toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return pair;
    }

    public static SigningPrivateKeyAndPublicHash withHash(SigningKeyPair pair) {
        return new SigningPrivateKeyAndPublicHash(ContentAddressedStorage.hashKey(pair.publicSigningKey), pair.secretSigningKey);
    }

    /** A pki server mustn't start between an interrupted rotation and its rerun. The pki is under its new key by
     *  then, so the server, on the old keyfile, would write where the rerun doesn't look, and the rerun would drop
     *  those writes. The new keyfile alone doesn't stop it, as that is written before anything moves.
     */
    /** The new key of a rotation that was begun and hasn't finished */
    private static Optional<PublicSigningKey> pendingKey(Args a) {
        Path publicFile = withSuffix(a.fromPeergosDir("pki.public.key.path"), NEW_SUFFIX);
        if (! Files.exists(publicFile))
            return Optional.empty();
        byte[] raw;
        try {
            raw = Files.readAllBytes(publicFile);
        } catch (IOException e) {
            // it may name the key the pki is under now, so don't start without knowing
            throw new UncheckedIOException("Couldn't read " + publicFile + ", the public keyfile of a pki key rotation that was begun", e);
        }
        try {
            return Optional.of(PublicSigningKey.fromByteArray(raw));
        } catch (Exception e) {
            // cut short as it was written, which is before anything moved
            return Optional.empty();
        }
    }

    /** Killed after naming its new key and before moving to it, a rotation leaves the peergos identity naming a key with
     *  no root. Mirrors can't follow that, and a collection here would find the pki's tree named by no key. This needs
     *  the pki's chains loaded, so is checked once it has initialised, before anything collects.
     */
    public static void requireNamedKeyInUse(Args a, IpfsCoreNode pki) {
        if (rotating)
            return;
        Optional<PublicSigningKey> pending = pendingKey(a);
        if (pending.isEmpty())
            return;
        PublicKeyHash pendingHash = ContentAddressedStorage.hashKey(pending.get());
        if (pendingHash.equals(pki.signer()))
            return;
        if (pki.namedKey(PKI_KEY_NAME).equals(Optional.of(pendingHash)))
            throw new IllegalStateException("A rotation of the pki key was interrupted after naming its new key. "
                    + "Run pki-rotate again to finish it before starting the pki server.");
    }

    public static void requireNotPartRotated(Args a, IpfsCoreNode pki) {
        if (rotating)
            return;
        Optional<PublicSigningKey> pendingKey = pendingKey(a);
        if (pendingKey.isEmpty())
            return;
        PublicSigningKey pending = pendingKey.get();
        if (ContentAddressedStorage.hashKey(pending).equals(pki.signer()))
            return;
        if (pki.hasMovedTo(pending))
            throw new IllegalStateException("A rotation of the pki key was interrupted after the pki had moved to its new key. "
                    + "Run pki-rotate again to finish it before starting the pki server.");
    }

    /** The server starts on the new key from now on; the old one is kept beside it. Each keyfile is two renames, so
     *  one that stopped part way is finished by calling this again.
     */
    public static void useNewKeyfiles(Args a) {
        try {
            for (Path p : List.of(a.fromPeergosDir("pki.secret.key.path"), a.fromPeergosDir("pki.public.key.path"))) {
                Path next = withSuffix(p, NEW_SUFFIX);
                if (! Files.exists(next))
                    continue;
                if (Files.exists(p))
                    Files.move(p, withSuffix(p, OLD_SUFFIX), StandardCopyOption.REPLACE_EXISTING);
                Files.move(next, p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Whether the keyfiles were being swapped, which is the last thing a rotation does, when it stopped: the secret
     *  keyfile goes first, so it is missing, or new already while the public one isn't
     */
    public static boolean swapStarted(Args a) {
        Path secret = a.fromPeergosDir("pki.secret.key.path"), pub = a.fromPeergosDir("pki.public.key.path");
        boolean newSecret = Files.exists(withSuffix(secret, NEW_SUFFIX)), newPublic = Files.exists(withSuffix(pub, NEW_SUFFIX));
        return (! Files.exists(secret) && newSecret) || (! newSecret && newPublic);
    }

    /**
     * @param pki the core node of the pki server, which nothing outside can reach meanwhile
     * @param network a client of that server
     * @return the peergos user, on its new identity
     */
    public static UserContext rotate(IpfsCoreNode pki,
                                     SigningKeyPair newPkiPair,
                                     String peergosPassword,
                                     Function<MultiFactorAuthRequest, CompletableFuture<MultiFactorAuthResponse>> mfa,
                                     NetworkAccess network,
                                     Crypto crypto,
                                     Consumer<String> progress) {
        SigningKeyPair.SLHDSA_IDENTITIES = true;
        SigningPrivateKeyAndPublicHash newPki = withHash(newPkiPair);
        // what an interrupted rotation wrote after its move, the peergos chain's new identity among it, is under the
        // new key, so that is the pki to sign in to
        if (pki.hasMovedTo(newPkiPair.publicSigningKey))
            pki.moveToKey(newPki);
        UserContext peergos = UserContext.signIn("peergos", peergosPassword, mfa, network, crypto).join();

        // the pki key first, so that the chain servers follow to the new identity is signed by the new key
        if (! peergos.getNamedKey(PKI_KEY_NAME).join().equals(Optional.of(newPki.publicKeyHash))) {
            progress.accept("Naming the new pki key " + newPki.publicKeyHash);
            IpfsTransaction.call(peergos.signer.publicKeyHash,
                    tid -> peergos.network.dhtClient.putSigningKey(peergos.signer.publicKeyHash, peergos.signer,
                            newPkiPair.publicSigningKey, crypto.hasher, tid),
                    peergos.network.dhtClient).join();
            // replacing the named key disowns the old one
            peergos.addNamedOwnedKeyAndCommit(PKI_KEY_NAME, newPki).join();
        }
        progress.accept("Moving the pki to its new key");
        pki.moveToKey(newPki);

        UserContext rotated = peergos;
        if (peergos.signer.publicKeyHash.isEd25519() || peergos.needsIdentityRotation()) {
            progress.accept("Replacing the peergos identity " + peergos.signer.publicKeyHash);
            rotated = peergos.rotateIdentityWith(peergosPassword, mfa, Map.of(newPki.publicKeyHash, newPki)).join();
        }

        List<UserPublicKeyLink> chain = network.coreNode.getChain("peergos").join();
        if (! chain.get(chain.size() - 1).owner.equals(rotated.signer.publicKeyHash))
            throw new IllegalStateException("The peergos chain doesn't name its new identity");
        if (! rotated.getNamedKey(PKI_KEY_NAME).join().equals(Optional.of(newPki.publicKeyHash)))
            throw new IllegalStateException("The new peergos identity doesn't own the new pki key");
        // a legacy account's new identity is Ed25519 if registering an auth key failed, which a rerun replaces
        if (rotated.signer.secret.type() != PublicSigningKey.Type.SlhdsaSha2_128f)
            throw new IllegalStateException("The new peergos identity " + rotated.signer.publicKeyHash + " is "
                    + rotated.signer.secret.type() + ", not SLH-DSA: run pki-rotate again");
        progress.accept("The peergos identity is now " + rotated.signer.publicKeyHash);
        return rotated;
    }
}
