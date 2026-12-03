package peergos.server.tests;

import org.junit.*;
import peergos.shared.io.ipfs.bases.*;
import peergos.shared.util.*;

import java.util.*;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class MultibaseTests {

    @Test
    public void base58Test() {
        List<String> examples = Arrays.asList(
                "zQmdM1TrjBJnYzzESATtrrMNPAtjJdqfcV2vF1kM39DY7cc",
                "zQmPZ9gcCEpqKTo6aq61g2nXGUhM4iCL3ewB6LDXZCtioEB",
                "zQmatmE9msSfkKxoffpHwNLNKgwZG8eT9Bud6YoPab52vpy",
                "z11");
        for (String example: examples) {
            byte[] output = Multibase.decode(example);
            String encoded = Multibase.encode(Multibase.Base.Base58BTC, output);
            assertEquals(example, encoded);
        }
    }

    @Test
    public void zeroBytesBase58() {
        for (int i=0; i < 32; i++) {
            String encoded = Multibase.encode(Multibase.Base.Base58BTC, new byte[i]);
            byte[] output = Multibase.decode(encoded);
            if (! Arrays.equals(output, new byte[i]))
                throw new IllegalStateException("Failed to round trip zero array of length " + i);
        }
    }

    @Test
    public void base64Test() {
        // the caps of a bulk champ get travel base64 in a query string, url-encoded
        Random r = new Random(42);
        for (int size : new int[]{0, 1, 2, 3, 31, 32, 33, 2381}) {
            byte[] input = new byte[size];
            r.nextBytes(input);
            String encoded = Multibase.encode(Multibase.Base.Base64, input);
            assertEquals('m', encoded.charAt(0));
            assertArrayEquals(input, Multibase.decode(encoded));
            String urlEncoded = java.net.URLEncoder.encode(encoded, java.nio.charset.StandardCharsets.UTF_8);
            assertArrayEquals(input, Multibase.decode(java.net.URLDecoder.decode(urlEncoded, java.nio.charset.StandardCharsets.UTF_8)));
        }
    }

    @Test
    public void base36Test() {
        // a leading byte >= 0x80 gains a sign byte in BigInteger.toByteArray()
        for (int leadingByte = 0x80; leadingByte <= 0xFF; leadingByte++) {
            byte[] original = new byte[]{(byte) leadingByte, 0x01};
            String encoded = Multibase.encode(Multibase.Base.Base36, original);
            assertArrayEquals(original, Multibase.decode(encoded));
        }
    }

    @Test
    public void zeroBytesBase36() {
        for (int i=0; i < 32; i++) {
            String encoded = Multibase.encode(Multibase.Base.Base36, new byte[i]);
            byte[] output = Multibase.decode(encoded);
            if (! Arrays.equals(output, new byte[i]))
                throw new IllegalStateException("Failed to round trip zero array of length " + i);
        }
    }

    @Test
    public void base16Test() {
        List<String> examples = Arrays.asList("f234abed8debede",
                "f87ad873defc2b288",
                "f",
                "f01",
                "f0123456789abcdef");
        for (String example: examples) {
            byte[] output = Multibase.decode(example);
            String encoded = Multibase.encode(Multibase.Base.Base16, output);
            assertEquals(example, encoded);
        }
    }

    @Test
    public void base32Test() {
        List<String> examples = Arrays.asList("G'day mate!", "How's it going?");
        for (String example: examples) {
            String encoded = Multibase.encode(Multibase.Base.Base32, example.getBytes());
            byte[] output = Multibase.decode(encoded);
            assertArrayEquals(example.getBytes(), output);
        }

        List<Pair<String, byte[]>> fullExamples = Arrays.asList(
                new Pair<>("baaaaaaaa", ArrayOps.hexToBytes("0000000000")),
                new Pair<>("bjv2wy5djmjqxgzjanfzsaylxmvzw63lfeeqfy3zp", ArrayOps.hexToBytes("4D756C74696261736520697320617765736F6D6521205C6F2F")),
                new Pair<>("birswgzloorzgc3djpjssazlwmvzhs5dinfxgoijbee", ArrayOps.hexToBytes("446563656e7472616c697a652065766572797468696e67212121")),
                new Pair<>("bafyreif3n3yb2jkftteahuegjtpeej6nfn3zszpldxzuvpvoyiwcb6sc5i", ArrayOps.hexToBytes("01711220bb6ef01d25459cc803d0864cde4227cd2b779965eb1df34abeaec22c20fa42ea"))
        );
        for (Pair<String, byte[]> fullExample : fullExamples) {
            byte[] output = Multibase.decode(fullExample.left);
            assertArrayEquals(output, fullExample.right);
            String encoded = Multibase.encode(Multibase.Base.Base32, fullExample.right);
            assertEquals(fullExample.left, encoded);
        }
    }

    @Test (expected = IllegalArgumentException.class)
    public void invalidBase16Test() {
        String example = "f012"; // hex string of odd length
        Multibase.decode(example);
    }

    @Test
    public void invalidCharsBase16Test() {
        // g isn't hex; Integer.parseInt accepts a sign and non-ASCII digits (Arabic-Indic, fullwidth, Devanagari)
        for (String example : List.of("f0g", "f-1", "f+a", "f\u0663\u0664", "f\uFF21\uFF42", "f\u0967\u0968")) {
            try {
                Multibase.decode(example);
                Assert.fail("Accepted invalid base16: " + example);
            } catch (IllegalArgumentException expected) {}
        }
    }

    @Test
    public void mixedCaseBase16Test() {
        assertArrayEquals(new byte[]{(byte) 0xab, (byte) 0xcd, 0x09}, ArrayOps.hexToBytes("aBCd09"));
    }
}
