package peergos.shared.crypto.hash;

import jsinterop.annotations.*;
import peergos.shared.crypto.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;

import java.util.concurrent.*;

@JsType(namespace = "scryptJS", isNative = true)
public class NativeScryptJS {

    public native CompletableFuture<byte[]> hashToKeyBytes(String username, String password, SecretGenerationAlgorithm algorithm);

    public native CompletableFuture<ProofOfWork> generateProofOfWork(int difficulty, byte[] data);

    public native CompletableFuture<byte[]> sha256(byte[] input);

    public native CompletableFuture<byte[]> hmacSha256(byte[] secretKey, byte[] message);

    public native byte[] blake2b(byte[] input, int outputBytes);

    /** length is a double, which is a number in JS, as an int would cut a size of 2 GiB or more */
    public native CompletableFuture<byte[]> streamSha256(AsyncReader stream, double length);

    public native CompletableFuture<byte[]> sha256FileSection(JSFileReader reader, int startHi, int startLo, int endHi, int endLo);

    public native CompletableFuture<byte[]> blake3(byte[] input);

    public native CompletableFuture<byte[]> blake3ChainingValue(byte[] input, int startChunkHi, int startChunkLo);

    public native CompletableFuture<byte[]> blake3FileSection(JSFileReader reader, int startHi, int startLo, int endHi, int endLo,
                                                              boolean asChainingValue, int startChunkHi, int startChunkLo);
}
