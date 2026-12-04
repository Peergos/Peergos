package peergos.shared.crypto.random;

import jsinterop.annotations.JsType;

import java.util.concurrent.CompletableFuture;

@JsType(namespace = "tweetNaCl", isNative = true)
public class JSNaCl {
    native public byte[] randombytes(int len);

    native public byte[] secretbox(byte[] data, byte[] nonce, byte[] key);
    native public byte[] secretbox_open(byte[] cipher, byte[] nonce, byte[] key);

    native public CompletableFuture<byte[]> crypto_sign_open(byte[] signed, byte[] publicSigningKey);
    native public CompletableFuture<byte[]> crypto_sign(byte[] message, byte[] secretSigningKey);
    native public byte[][] crypto_sign_keypair(byte[] pk, byte[] sk);

    native public byte[] crypto_box_open(byte[] cipher, byte[] nonce, byte[] theirPublicBoxingKey, byte[] secretBoxingKey);
    native public byte[] crypto_box(byte[] message, byte[] nonce, byte[] theirPublicBoxingKey, byte[] ourSecretBoxingKey);
    native public byte[] crypto_box_keypair(byte[] pk, byte[] sk);

    native public CompletableFuture<byte[][]> generateMlkemKeyPair();
    native public CompletableFuture<byte[][]> encapsulate(byte[] publicKeyBytes);
    native public CompletableFuture<byte[]> decapsulate(byte[] cipherTextBytes, byte[] secretKeyBytes);

    native public byte[] mldsa44_public_key(byte[] seed);
    native public CompletableFuture<byte[]> mldsa44_sign(byte[] message, byte[] seed);
    native public CompletableFuture<Boolean> mldsa44_verify(byte[] signature, byte[] message, byte[] publicKey);

    native public byte[] slhdsa_sha2_128f_public_key(byte[] seed);
    native public CompletableFuture<byte[]> slhdsa_sha2_128f_sign(byte[] message, byte[] context, byte[] seed);
    native public CompletableFuture<Boolean> slhdsa_sha2_128f_verify(byte[] signature, byte[] message, byte[] context, byte[] publicKey);
}
