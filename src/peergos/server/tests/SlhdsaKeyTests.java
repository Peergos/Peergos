package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.corenode.*;
import peergos.server.storage.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.asymmetric.slhdsa.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.util.*;

import java.util.*;

/** SLH-DSA-SHA2-128f as a signing key type: what every client needs to verify identities that use it */
public class SlhdsaKeyTests {

    private static final Crypto crypto = Main.initCrypto();

    private static SigningKeyPair random() {
        return SigningKeyPair.randomSlhdsa(crypto.random, crypto.slhdsa);
    }

    @Test
    public void signsAndVerifiesThroughTheKeyTypes() {
        SigningKeyPair pair = random();
        byte[] message = "peergos".getBytes();
        byte[] signed = pair.secretSigningKey.signMessage(message, SigningDomain.POINTER).join();
        Assert.assertEquals(Slhdsa.SIGNATURE_BYTES + message.length, signed.length);
        Assert.assertArrayEquals(message, pair.publicSigningKey.unsignMessage(signed, SigningDomain.POINTER).join());

        byte[] sig = pair.secretSigningKey.signatureOnly(message, SigningDomain.BLOCK).join();
        Assert.assertEquals(Slhdsa.SIGNATURE_BYTES, sig.length);
        Assert.assertArrayEquals(message, pair.publicSigningKey.unsignMessage(ArrayOps.concat(sig, message), SigningDomain.BLOCK).join());
    }

    @Test
    public void aSignatureIsOnlyValidInItsDomain() {
        SigningKeyPair pair = random();
        byte[] signed = pair.secretSigningKey.signMessage("peergos".getBytes(), SigningDomain.BLOCK).join();
        for (SigningDomain other : new SigningDomain[]{SigningDomain.POINTER, SigningDomain.BOXING_KEY, SigningDomain.LOGIN})
            assertInvalid(pair.publicSigningKey, signed, other);
    }

    @Test
    public void rejectsTamperingAndOtherKeys() {
        SigningKeyPair pair = random();
        byte[] signed = pair.secretSigningKey.signMessage("peergos".getBytes(), SigningDomain.POINTER).join();
        byte[] badSig = signed.clone();
        badSig[100] ^= 1;
        assertInvalid(pair.publicSigningKey, badSig, SigningDomain.POINTER);
        byte[] badMessage = signed.clone();
        badMessage[signed.length - 1] ^= 1;
        assertInvalid(pair.publicSigningKey, badMessage, SigningDomain.POINTER);
        assertInvalid(pair.publicSigningKey, Arrays.copyOf(signed, Slhdsa.SIGNATURE_BYTES - 1), SigningDomain.POINTER);
        assertInvalid(random().publicSigningKey, signed, SigningDomain.POINTER);
    }

    @Test
    public void keysRoundTripThroughCbor() {
        SigningKeyPair pair = random();
        PublicSigningKey pub = PublicSigningKey.fromByteArray(pair.publicSigningKey.serialize());
        Assert.assertEquals(pair.publicSigningKey, pub);
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, pub.type());
        SecretSigningKey secret = SecretSigningKey.fromCbor(pair.secretSigningKey.toCbor());
        Assert.assertEquals(pair.secretSigningKey, secret);
        SigningKeyPair again = SigningKeyPair.fromByteArray(pair.serialize());
        Assert.assertEquals(pair, again);

        // a key read back signs for the original public key
        byte[] signed = again.secretSigningKey.signMessage("peergos".getBytes(), SigningDomain.LOGIN).join();
        Assert.assertArrayEquals("peergos".getBytes(), pair.publicSigningKey.unsignMessage(signed, SigningDomain.LOGIN).join());
    }

    @Test
    public void theKeyIsInlinedInItsHash() {
        SigningKeyPair pair = random();
        PublicKeyHash hash = ContentAddressedStorage.hashKey(pair.publicSigningKey);
        Assert.assertTrue(hash.isIdentity());
        Assert.assertFalse(hash.isEd25519());
        Assert.assertEquals(Multihash.MAX_IDENTITY_HASH_SIZE, hash.getHash().length);
        Assert.assertEquals(pair.publicSigningKey, PublicSigningKey.fromByteArray(hash.getHash()));
        // as read back, without a block
        Assert.assertEquals(pair.publicSigningKey, new RAMStorage(crypto.hasher).getSigningKey(hash, hash).join().get());
        Assert.assertEquals(hash, PublicKeyHash.decode(hash.toBytes()));

        PublicKeyHash ed25519 = ContentAddressedStorage.hashKey(SigningKeyPair.random(crypto.random, crypto.signer).publicSigningKey);
        Assert.assertTrue(ed25519.isEd25519());
        PublicKeyHash hybrid = ContentAddressedStorage.hashKey(
                SigningKeyPair.randomHybrid(crypto.random, crypto.signer, crypto.mldsa).publicSigningKey);
        Assert.assertFalse(hybrid.isEd25519());
    }

    @Test
    public void aSignedPointerFitsItsLimit() {
        SigningKeyPair pair = random();
        Cid a = new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, new byte[32]);
        Cid b = new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, crypto.random.randomBytes(32));
        PointerUpdate cas = new PointerUpdate(MaybeMultihash.of(a), MaybeMultihash.of(b), Optional.of(1_000_000_000L));
        byte[] signed = pair.secretSigningKey.signMessage(cas.serialize(), SigningDomain.POINTER).join();
        Assert.assertTrue(signed.length <= UserRepository.maxPointerSize(pair.publicSigningKey));
        Assert.assertTrue(signed.length <= UserRepository.MAX_SIGNED_POINTER_SIZE);
    }

    @Test
    public void everyDomainFitsTheContext() {
        for (SigningDomain d : SigningDomain.values())
            Assert.assertTrue(d.label, d.label.getBytes().length <= Slhdsa.MAX_CONTEXT_BYTES);
    }

    private static void assertInvalid(PublicSigningKey key, byte[] signed, SigningDomain domain) {
        try {
            key.unsignMessage(signed, domain).join();
            Assert.fail("Accepted an invalid signature");
        } catch (Exception expected) {}
    }
}
