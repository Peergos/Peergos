package peergos.shared.crypto.asymmetric.slhdsa;

import peergos.shared.crypto.random.JSNaCl;

import java.util.concurrent.CompletableFuture;

/** SLH-DSA-SHA2-128f (FIPS 205), pure mode with hedged signing. The context, at most 255 bytes, is what the
 *  signature is for. Secret keys are the 48 byte seed SK.seed || SK.prf || PK.seed.
 */
public interface Slhdsa {
    int SEED_BYTES = 48;
    int PUBLIC_KEY_BYTES = 32;
    int SIGNATURE_BYTES = 17088;
    int MAX_CONTEXT_BYTES = 255;

    byte[] publicKey(byte[] seed);

    CompletableFuture<byte[]> sign(byte[] message, byte[] context, byte[] seed);

    CompletableFuture<Boolean> verify(byte[] signature, byte[] message, byte[] context, byte[] publicKey);

    class Javascript implements Slhdsa {
        JSNaCl js = new JSNaCl();

        @Override
        public byte[] publicKey(byte[] seed) {
            return js.slhdsa_sha2_128f_public_key(seed);
        }

        @Override
        public CompletableFuture<byte[]> sign(byte[] message, byte[] context, byte[] seed) {
            return js.slhdsa_sha2_128f_sign(message, context, seed);
        }

        @Override
        public CompletableFuture<Boolean> verify(byte[] signature, byte[] message, byte[] context, byte[] publicKey) {
            return js.slhdsa_sha2_128f_verify(signature, message, context, publicKey);
        }
    }

    class Unavailable implements Slhdsa {
        @Override
        public byte[] publicKey(byte[] seed) {
            throw new IllegalStateException("SLH-DSA is not available on this platform");
        }

        @Override
        public CompletableFuture<byte[]> sign(byte[] message, byte[] context, byte[] seed) {
            throw new IllegalStateException("SLH-DSA is not available on this platform");
        }

        @Override
        public CompletableFuture<Boolean> verify(byte[] signature, byte[] message, byte[] context, byte[] publicKey) {
            throw new IllegalStateException("SLH-DSA is not available on this platform");
        }
    }
}
