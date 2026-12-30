package peergos.server.tests;

import org.junit.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.io.ipfs.bases.*;
import peergos.shared.storage.auth.*;

import java.util.*;

public class CidTests {

    @Test
    public void nodeid() {
        byte[] rawPublicKey = Multibase.decode("mCAESIA2UgZjCUFpg3P2C4EC+kFNq9KwzTVTpTHu51Y7fQAFg");
        String peerID = "12D3KooWAjNorDWXZJx8Jhzrq9onKbrmYf9XSmteb4yKnbXfSD8K";
        byte[] rawPeerId = Base58.decode(peerID);
        Assert.assertTrue(Arrays.equals(rawPublicKey, Arrays.copyOfRange(rawPeerId, 2, rawPeerId.length)));

        // convert identity multihash to cidV1
        Multihash hash = Multihash.decode(Base58.decode(peerID));
        Cid cid = new Cid(1, Cid.Codec.LibP2pKey, hash.type, hash.getHash());
    }

    @Test
    public void claimedHashLengthIsCheckedBeforeAllocating() throws Exception {
        java.io.ByteArrayOutputStream bout = new java.io.ByteArrayOutputStream();
        Multihash.putUvarint(bout, Multihash.Type.sha2_256.index);
        Multihash.putUvarint(bout, 2_000_000_000);
        bout.write(new byte[32]);
        try {
            Multihash.deserializeObj(new java.io.ByteArrayInputStream(bout.toByteArray()));
            Assert.fail("A hash claiming 2 GB should be refused");
        } catch (IllegalStateException e) {
            Assert.assertTrue(e.getMessage().startsWith("Unsupported hash size"));
        }
    }

    @Test
    public void longestValidTextDecodesAndLongerIsRefused() {
        // the biggest inline digest still accepted, as Peergos writes it (base58) and in hex, the widest base in use
        byte[] digest = new byte[Multihash.LEGACY_MAX_IDENTITY_HASH_SIZE];
        new Random(1).nextBytes(digest);
        Cid largest = new Cid(1, Cid.Codec.DagCbor, Multihash.Type.id, digest);
        Assert.assertEquals(largest, Cid.decode(largest.toString()));
        Assert.assertEquals(largest, Cid.decode(Multibase.encode(Multibase.Base.Base16, largest.toBytes())));

        String tooLong = "z" + "2".repeat(Multihash.MAX_TEXT_LENGTH + 1);
        for (Runnable decode : List.<Runnable>of(() -> Cid.decode(tooLong), () -> Multihash.fromBase58(tooLong.substring(1)),
                () -> BatWithId.decode(tooLong), () -> Bat.fromString(tooLong))) {
            try {
                decode.run();
                Assert.fail("Text longer than any valid cid should be refused");
            } catch (IllegalStateException e) {
                Assert.assertTrue(e.getMessage(), e.getMessage().endsWith("too long!"));
            }
        }
    }
}
