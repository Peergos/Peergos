package peergos.server.tests.fips205;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Assert;
import org.junit.Test;
import peergos.server.crypto.asymmetric.slhdsa.JavaSlhdsa;
import peergos.shared.crypto.asymmetric.slhdsa.Slhdsa;
import peergos.shared.util.ArrayOps;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;

/** NIST ACVP vectors for SLH-DSA-SHA2-128f (pure and internal interfaces only), from usnistgov/ACVP-Server
 *  gen-val/json-files/SLH-DSA-*-FIPS205/internalProjection.json.
 */
public class SLHDSATests {
    private static final Path VECTORS = Path.of("src", "peergos", "server", "tests", "fips205");
    private static final Slhdsa slhdsa = new JavaSlhdsa();

    private static JsonNode load(String name) throws IOException {
        return new ObjectMapper().readTree(VECTORS.resolve(name).toFile());
    }

    private static byte[] hex(JsonNode test, String field) {
        return ArrayOps.hexToBytes(test.get(field).asText().toLowerCase());
    }

    @Test
    public void keyGenVectors() throws IOException {
        int count = 0;
        for (JsonNode group : load("keyGen.json").get("testGroups"))
            for (JsonNode test : group.get("tests")) {
                byte[][] keys = JavaSlhdsa.keyGenInternal(hex(test, "skSeed"), hex(test, "skPrf"), hex(test, "pkSeed"));
                Assert.assertArrayEquals("tcId " + test.get("tcId"), hex(test, "sk"), keys[0]);
                Assert.assertArrayEquals("tcId " + test.get("tcId"), hex(test, "pk"), keys[1]);
                count++;
            }
        Assert.assertEquals(10, count);
    }

    @Test
    public void sigGenVectors() throws IOException {
        int count = 0;
        for (JsonNode group : load("sigGen.json").get("testGroups")) {
            boolean internal = group.get("signatureInterface").asText().equals("internal");
            boolean deterministic = group.get("deterministic").asBoolean();
            for (JsonNode test : group.get("tests")) {
                byte[] addrnd = deterministic ? null : hex(test, "additionalRandomness");
                byte[] sig = internal ?
                        JavaSlhdsa.signInternal(hex(test, "message"), hex(test, "sk"), addrnd) :
                        JavaSlhdsa.signPure(hex(test, "message"), hex(test, "context"), hex(test, "sk"), addrnd);
                Assert.assertArrayEquals("tcId " + test.get("tcId"), hex(test, "signature"), sig);
                count++;
            }
        }
        Assert.assertEquals(28, count);
    }

    @Test
    public void sigVerVectors() throws IOException {
        int count = 0, rejected = 0;
        for (JsonNode group : load("sigVer.json").get("testGroups")) {
            boolean internal = group.get("signatureInterface").asText().equals("internal");
            for (JsonNode test : group.get("tests")) {
                boolean valid = internal ?
                        JavaSlhdsa.verifyInternal(hex(test, "message"), hex(test, "signature"), hex(test, "pk")) :
                        JavaSlhdsa.verifyPure(hex(test, "message"), hex(test, "signature"), hex(test, "context"), hex(test, "pk"));
                boolean expected = test.get("testPassed").asBoolean();
                Assert.assertEquals("tcId " + test.get("tcId") + ": " + test.get("reason"), expected, valid);
                count++;
                if (! expected)
                    rejected++;
            }
        }
        Assert.assertEquals(28, count);
        Assert.assertTrue(rejected > 0);
    }

    @Test
    public void seedIsSkSeedSkPrfPkSeed() {
        byte[] seed = new byte[Slhdsa.SEED_BYTES];
        for (int i = 0; i < seed.length; i++)
            seed[i] = (byte) i;
        byte[] pk = slhdsa.publicKey(seed);
        Assert.assertEquals(Slhdsa.PUBLIC_KEY_BYTES, pk.length);
        byte[][] keys = JavaSlhdsa.keyGenInternal(Arrays.copyOfRange(seed, 0, 16), Arrays.copyOfRange(seed, 16, 32), Arrays.copyOfRange(seed, 32, 48));
        Assert.assertArrayEquals(keys[1], pk);
        Assert.assertArrayEquals(pk, slhdsa.publicKey(seed));
    }

    private static final byte[] POINTER = "pointer".getBytes();
    private static final byte[] BLOCK = "block".getBytes();

    @Test
    public void signAndVerify() {
        byte[] seed = randomSeed();
        byte[] pk = slhdsa.publicKey(seed);
        byte[] message = "peergos".getBytes();
        byte[] sig = slhdsa.sign(message, POINTER, seed).join();
        Assert.assertEquals(Slhdsa.SIGNATURE_BYTES, sig.length);
        Assert.assertTrue(slhdsa.verify(sig, message, POINTER, pk).join());
        // hedged: a second signature over the same message differs
        Assert.assertFalse(Arrays.equals(sig, slhdsa.sign(message, POINTER, seed).join()));
    }

    @Test
    public void rejectsTampering() {
        byte[] seed = randomSeed();
        byte[] pk = slhdsa.publicKey(seed);
        byte[] message = "peergos".getBytes();
        byte[] sig = slhdsa.sign(message, POINTER, seed).join();
        for (int index : new int[]{0, 16, 3712, Slhdsa.SIGNATURE_BYTES - 1}) {
            byte[] bad = sig.clone();
            bad[index] ^= 1;
            Assert.assertFalse(slhdsa.verify(bad, message, POINTER, pk).join());
        }
        Assert.assertFalse(slhdsa.verify(sig, "peergot".getBytes(), POINTER, pk).join());
        Assert.assertFalse(slhdsa.verify(Arrays.copyOf(sig, sig.length - 1), message, POINTER, pk).join());
        Assert.assertFalse(slhdsa.verify(sig, message, POINTER, Arrays.copyOf(pk, 31)).join());
        Assert.assertFalse(slhdsa.verify(sig, message, POINTER, slhdsa.publicKey(randomSeed())).join());
    }

    @Test
    public void contextSeparatesDomains() {
        byte[] seed = randomSeed();
        byte[] pk = slhdsa.publicKey(seed);
        byte[] message = "peergos".getBytes();
        byte[] sig = slhdsa.sign(message, POINTER, seed).join();
        Assert.assertFalse(slhdsa.verify(sig, message, BLOCK, pk).join());
        Assert.assertFalse(slhdsa.verify(sig, message, new byte[0], pk).join());
        Assert.assertTrue(slhdsa.verify(slhdsa.sign(message, new byte[0], seed).join(), message, new byte[0], pk).join());
        byte[] tooLong = new byte[Slhdsa.MAX_CONTEXT_BYTES + 1];
        Assert.assertFalse(slhdsa.verify(sig, message, tooLong, pk).join());
        try {
            slhdsa.sign(message, tooLong, seed);
            Assert.fail("Signed with a context over 255 bytes");
        } catch (IllegalArgumentException expected) {}
        Assert.assertTrue(slhdsa.verify(slhdsa.sign(message, new byte[Slhdsa.MAX_CONTEXT_BYTES], seed).join(),
                message, new byte[Slhdsa.MAX_CONTEXT_BYTES], pk).join());
    }

    private static byte[] randomSeed() {
        byte[] seed = new byte[Slhdsa.SEED_BYTES];
        new java.security.SecureRandom().nextBytes(seed);
        return seed;
    }
}
