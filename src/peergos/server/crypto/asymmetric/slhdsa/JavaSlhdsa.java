package peergos.server.crypto.asymmetric.slhdsa;

import peergos.shared.crypto.asymmetric.slhdsa.Slhdsa;
import peergos.shared.util.Futures;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.*;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;

/** SLH-DSA-SHA2-128f from FIPS 205, in pure Java so it also runs on Android. Section numbers refer to FIPS 205. */
public class JavaSlhdsa implements Slhdsa {
    private static final int N = 16, H = 66, D = 22, HP = 3, A = 6, K = 33, LGW = 4, W = 16, M = 34;
    private static final int LEN1 = 32, LEN2 = 3, LEN = LEN1 + LEN2;
    private static final int WOTS_BYTES = LEN * N, XMSS_BYTES = (LEN + HP) * N, FORS_BYTES = K * (A + 1) * N;
    private static final int MD_BYTES = (K * A + 7) / 8, TREE_BYTES = (H - H / D + 7) / 8, LEAF_BYTES = (H / D + 7) / 8;

    private static final int WOTS_HASH = 0, WOTS_PK = 1, TREE = 2, FORS_TREE = 3, FORS_ROOTS = 4, WOTS_PRF = 5, FORS_PRF = 6;

    private final SecureRandom random;

    public JavaSlhdsa(SecureRandom random) {
        this.random = random;
    }

    public JavaSlhdsa() {
        this(new SecureRandom());
    }

    @Override
    public byte[] publicKey(byte[] seed) {
        return keyGen(seed)[1];
    }

    @Override
    public CompletableFuture<byte[]> sign(byte[] message, byte[] context, byte[] seed) {
        byte[] addrnd = new byte[N];
        random.nextBytes(addrnd);
        return Futures.of(signPure(message, context, keyGen(seed)[0], addrnd));
    }

    @Override
    public CompletableFuture<Boolean> verify(byte[] signature, byte[] message, byte[] context, byte[] publicKey) {
        return Futures.of(verifyPure(message, signature, context, publicKey));
    }

    private static byte[][] keyGen(byte[] seed) {
        if (seed.length != SEED_BYTES)
            throw new IllegalStateException("Invalid SLH-DSA seed size: " + seed.length);
        return keyGenInternal(Arrays.copyOfRange(seed, 0, N), Arrays.copyOfRange(seed, N, 2 * N), Arrays.copyOfRange(seed, 2 * N, 3 * N));
    }

    /** Algorithm 18: returns {SK, PK}. */
    public static byte[][] keyGenInternal(byte[] skSeed, byte[] skPrf, byte[] pkSeed) {
        Hashes c = new Hashes(pkSeed, skSeed);
        byte[] adrs = new byte[32];
        setLayer(adrs, D - 1);
        byte[] root = xmssNode(c, 0, HP, adrs);
        byte[] pk = concat(pkSeed, root);
        return new byte[][]{concat(skSeed, skPrf, pk), pk};
    }

    /** Algorithm 22, pure: M' = 0 || |ctx| || ctx || M. A null addrnd signs deterministically. */
    public static byte[] signPure(byte[] message, byte[] ctx, byte[] sk, byte[] addrnd) {
        return signInternal(pureMessage(message, ctx), sk, addrnd);
    }

    /** Algorithm 24, pure. */
    public static boolean verifyPure(byte[] message, byte[] signature, byte[] ctx, byte[] pk) {
        if (ctx.length > MAX_CONTEXT_BYTES)
            return false;
        return verifyInternal(pureMessage(message, ctx), signature, pk);
    }

    private static byte[] pureMessage(byte[] message, byte[] ctx) {
        if (ctx.length > MAX_CONTEXT_BYTES)
            throw new IllegalArgumentException("SLH-DSA context too long: " + ctx.length);
        return concat(new byte[]{0, (byte) ctx.length}, ctx, message);
    }

    /** Algorithm 19. */
    public static byte[] signInternal(byte[] message, byte[] sk, byte[] addrnd) {
        if (sk.length != 4 * N)
            throw new IllegalArgumentException("Invalid SLH-DSA secret key size: " + sk.length);
        byte[] skSeed = Arrays.copyOfRange(sk, 0, N);
        byte[] skPrf = Arrays.copyOfRange(sk, N, 2 * N);
        byte[] pkSeed = Arrays.copyOfRange(sk, 2 * N, 3 * N);
        byte[] pkRoot = Arrays.copyOfRange(sk, 3 * N, 4 * N);
        byte[] optRand = addrnd == null ? pkSeed : addrnd;
        if (optRand.length != N)
            throw new IllegalArgumentException("Invalid SLH-DSA randomness size: " + optRand.length);
        Hashes c = new Hashes(pkSeed, skSeed);

        byte[] r = prfMsg(skPrf, optRand, message);
        byte[] digest = hMsg(r, pkSeed, pkRoot, message);
        byte[] md = Arrays.copyOfRange(digest, 0, MD_BYTES);
        long idxTree = treeIndex(digest);
        int idxLeaf = leafIndex(digest);

        byte[] adrs = new byte[32];
        setTree(adrs, idxTree);
        setTypeAndClear(adrs, FORS_TREE);
        setKeyPair(adrs, idxLeaf);
        byte[] forsSig = forsSign(c, md, adrs);
        byte[] forsPk = forsPkFromSig(c, forsSig, md, adrs);
        byte[] htSig = htSign(c, forsPk, idxTree, idxLeaf);
        return concat(r, forsSig, htSig);
    }

    /** Algorithm 20. */
    public static boolean verifyInternal(byte[] message, byte[] signature, byte[] pk) {
        if (signature.length != SIGNATURE_BYTES || pk.length != PUBLIC_KEY_BYTES)
            return false;
        byte[] pkSeed = Arrays.copyOfRange(pk, 0, N);
        byte[] pkRoot = Arrays.copyOfRange(pk, N, 2 * N);
        Hashes c = new Hashes(pkSeed, null);

        byte[] r = Arrays.copyOfRange(signature, 0, N);
        byte[] forsSig = Arrays.copyOfRange(signature, N, N + FORS_BYTES);
        byte[] htSig = Arrays.copyOfRange(signature, N + FORS_BYTES, signature.length);
        byte[] digest = hMsg(r, pkSeed, pkRoot, message);
        byte[] md = Arrays.copyOfRange(digest, 0, MD_BYTES);
        long idxTree = treeIndex(digest);
        int idxLeaf = leafIndex(digest);

        byte[] adrs = new byte[32];
        setTree(adrs, idxTree);
        setTypeAndClear(adrs, FORS_TREE);
        setKeyPair(adrs, idxLeaf);
        byte[] forsPk = forsPkFromSig(c, forsSig, md, adrs);
        return htVerify(c, forsPk, htSig, idxTree, idxLeaf, pkRoot);
    }

    private static long treeIndex(byte[] digest) {
        long v = 0;
        for (int i = 0; i < TREE_BYTES; i++)
            v = (v << 8) | (digest[MD_BYTES + i] & 0xff);
        return v & ((1L << (H - H / D)) - 1);
    }

    private static int leafIndex(byte[] digest) {
        int v = 0;
        for (int i = 0; i < LEAF_BYTES; i++)
            v = (v << 8) | (digest[MD_BYTES + TREE_BYTES + i] & 0xff);
        return v & ((1 << (H / D)) - 1);
    }

    /** Algorithm 4. */
    private static int[] base2b(byte[] x, int b, int outLen) {
        int[] out = new int[outLen];
        int in = 0, bits = 0, total = 0;
        for (int i = 0; i < outLen; i++) {
            while (bits < b) {
                total = (total << 8) | (x[in++] & 0xff);
                bits += 8;
            }
            bits -= b;
            out[i] = (total >>> bits) & ((1 << b) - 1);
        }
        return out;
    }

    /** Algorithm 5. */
    private static byte[] chain(Hashes c, byte[] x, int i, int s, byte[] adrs) {
        byte[] tmp = x;
        for (int j = i; j < i + s; j++) {
            setHash(adrs, j);
            tmp = c.thash(adrs, tmp);
        }
        return tmp;
    }

    /** The base-w digits of a message and its checksum, from Algorithms 7 and 8. */
    private static int[] wotsDigits(byte[] m) {
        int[] msg = new int[LEN];
        System.arraycopy(base2b(m, LGW, LEN1), 0, msg, 0, LEN1);
        int csum = 0;
        for (int i = 0; i < LEN1; i++)
            csum += W - 1 - msg[i];
        csum <<= (8 - ((LEN2 * LGW) % 8)) % 8;
        byte[] csumBytes = {(byte) (csum >>> 8), (byte) csum};
        System.arraycopy(base2b(csumBytes, LGW, LEN2), 0, msg, LEN1, LEN2);
        return msg;
    }

    /** Algorithm 6. */
    private static byte[] wotsPkGen(Hashes c, byte[] adrs) {
        byte[] skAdrs = adrs.clone();
        setTypeAndClear(skAdrs, WOTS_PRF);
        setKeyPair(skAdrs, getKeyPair(adrs));
        byte[] tmp = new byte[WOTS_BYTES];
        for (int i = 0; i < LEN; i++) {
            setChain(skAdrs, i);
            byte[] sk = c.prf(skAdrs);
            setChain(adrs, i);
            System.arraycopy(chain(c, sk, 0, W - 1, adrs), 0, tmp, i * N, N);
        }
        return c.thash(wotsPkAdrs(adrs), tmp);
    }

    private static byte[] wotsPkAdrs(byte[] adrs) {
        byte[] pkAdrs = adrs.clone();
        setTypeAndClear(pkAdrs, WOTS_PK);
        setKeyPair(pkAdrs, getKeyPair(adrs));
        return pkAdrs;
    }

    /** Algorithm 7. */
    private static byte[] wotsSign(Hashes c, byte[] m, byte[] adrs) {
        int[] msg = wotsDigits(m);
        byte[] skAdrs = adrs.clone();
        setTypeAndClear(skAdrs, WOTS_PRF);
        setKeyPair(skAdrs, getKeyPair(adrs));
        byte[] sig = new byte[WOTS_BYTES];
        for (int i = 0; i < LEN; i++) {
            setChain(skAdrs, i);
            byte[] sk = c.prf(skAdrs);
            setChain(adrs, i);
            System.arraycopy(chain(c, sk, 0, msg[i], adrs), 0, sig, i * N, N);
        }
        return sig;
    }

    /** Algorithm 8. */
    private static byte[] wotsPkFromSig(Hashes c, byte[] sig, int offset, byte[] m, byte[] adrs) {
        int[] msg = wotsDigits(m);
        byte[] tmp = new byte[WOTS_BYTES];
        for (int i = 0; i < LEN; i++) {
            setChain(adrs, i);
            byte[] start = Arrays.copyOfRange(sig, offset + i * N, offset + (i + 1) * N);
            System.arraycopy(chain(c, start, msg[i], W - 1 - msg[i], adrs), 0, tmp, i * N, N);
        }
        return c.thash(wotsPkAdrs(adrs), tmp);
    }

    /** Algorithm 9. */
    private static byte[] xmssNode(Hashes c, int i, int z, byte[] adrs) {
        if (z == 0) {
            setTypeAndClear(adrs, WOTS_HASH);
            setKeyPair(adrs, i);
            return wotsPkGen(c, adrs);
        }
        byte[] left = xmssNode(c, 2 * i, z - 1, adrs);
        byte[] right = xmssNode(c, 2 * i + 1, z - 1, adrs);
        setTypeAndClear(adrs, TREE);
        setTreeHeight(adrs, z);
        setTreeIndex(adrs, i);
        return c.thash(adrs, left, right);
    }

    /** Algorithm 10. */
    private static byte[] xmssSign(Hashes c, byte[] m, int idx, byte[] adrs) {
        byte[] sig = new byte[XMSS_BYTES];
        for (int j = 0; j < HP; j++) {
            int k = (idx >>> j) ^ 1;
            System.arraycopy(xmssNode(c, k, j, adrs), 0, sig, WOTS_BYTES + j * N, N);
        }
        setTypeAndClear(adrs, WOTS_HASH);
        setKeyPair(adrs, idx);
        System.arraycopy(wotsSign(c, m, adrs), 0, sig, 0, WOTS_BYTES);
        return sig;
    }

    /** Algorithm 11. */
    private static byte[] xmssPkFromSig(Hashes c, int idx, byte[] sig, int offset, byte[] m, byte[] adrs) {
        setTypeAndClear(adrs, WOTS_HASH);
        setKeyPair(adrs, idx);
        byte[] node = wotsPkFromSig(c, sig, offset, m, adrs);
        setTypeAndClear(adrs, TREE);
        setTreeIndex(adrs, idx);
        for (int k = 0; k < HP; k++) {
            setTreeHeight(adrs, k + 1);
            byte[] auth = Arrays.copyOfRange(sig, offset + WOTS_BYTES + k * N, offset + WOTS_BYTES + (k + 1) * N);
            if (((idx >>> k) & 1) == 0) {
                setTreeIndex(adrs, getTreeIndex(adrs) / 2);
                node = c.thash(adrs, node, auth);
            } else {
                setTreeIndex(adrs, (getTreeIndex(adrs) - 1) / 2);
                node = c.thash(adrs, auth, node);
            }
        }
        return node;
    }

    /** Algorithm 12. */
    private static byte[] htSign(Hashes c, byte[] m, long idxTree, int idxLeaf) {
        byte[] adrs = new byte[32];
        setTree(adrs, idxTree);
        byte[] sig = new byte[D * XMSS_BYTES];
        byte[] tmp = xmssSign(c, m, idxLeaf, adrs);
        System.arraycopy(tmp, 0, sig, 0, XMSS_BYTES);
        byte[] root = xmssPkFromSig(c, idxLeaf, tmp, 0, m, adrs);
        for (int j = 1; j < D; j++) {
            idxLeaf = (int) (idxTree & ((1 << HP) - 1));
            idxTree >>>= HP;
            setLayer(adrs, j);
            setTree(adrs, idxTree);
            tmp = xmssSign(c, root, idxLeaf, adrs);
            System.arraycopy(tmp, 0, sig, j * XMSS_BYTES, XMSS_BYTES);
            if (j < D - 1)
                root = xmssPkFromSig(c, idxLeaf, tmp, 0, root, adrs);
        }
        return sig;
    }

    /** Algorithm 13. */
    private static boolean htVerify(Hashes c, byte[] m, byte[] sig, long idxTree, int idxLeaf, byte[] pkRoot) {
        byte[] adrs = new byte[32];
        setTree(adrs, idxTree);
        byte[] node = xmssPkFromSig(c, idxLeaf, sig, 0, m, adrs);
        for (int j = 1; j < D; j++) {
            idxLeaf = (int) (idxTree & ((1 << HP) - 1));
            idxTree >>>= HP;
            setLayer(adrs, j);
            setTree(adrs, idxTree);
            node = xmssPkFromSig(c, idxLeaf, sig, j * XMSS_BYTES, node, adrs);
        }
        return MessageDigest.isEqual(node, pkRoot);
    }

    /** Algorithm 14. */
    private static byte[] forsSkGen(Hashes c, byte[] adrs, int idx) {
        byte[] skAdrs = adrs.clone();
        setTypeAndClear(skAdrs, FORS_PRF);
        setKeyPair(skAdrs, getKeyPair(adrs));
        setTreeIndex(skAdrs, idx);
        return c.prf(skAdrs);
    }

    /** Algorithm 15. */
    private static byte[] forsNode(Hashes c, int i, int z, byte[] adrs) {
        if (z == 0) {
            byte[] sk = forsSkGen(c, adrs, i);
            setTreeHeight(adrs, 0);
            setTreeIndex(adrs, i);
            return c.thash(adrs, sk);
        }
        byte[] left = forsNode(c, 2 * i, z - 1, adrs);
        byte[] right = forsNode(c, 2 * i + 1, z - 1, adrs);
        setTreeHeight(adrs, z);
        setTreeIndex(adrs, i);
        return c.thash(adrs, left, right);
    }

    /** Algorithm 16. */
    private static byte[] forsSign(Hashes c, byte[] md, byte[] adrs) {
        int[] indices = base2b(md, A, K);
        byte[] sig = new byte[FORS_BYTES];
        for (int i = 0; i < K; i++) {
            int offset = i * (A + 1) * N;
            System.arraycopy(forsSkGen(c, adrs, (i << A) + indices[i]), 0, sig, offset, N);
            for (int j = 0; j < A; j++) {
                int s = (indices[i] >>> j) ^ 1;
                System.arraycopy(forsNode(c, (i << (A - j)) + s, j, adrs), 0, sig, offset + (j + 1) * N, N);
            }
        }
        return sig;
    }

    /** Algorithm 17. */
    private static byte[] forsPkFromSig(Hashes c, byte[] sig, byte[] md, byte[] adrs) {
        int[] indices = base2b(md, A, K);
        byte[] roots = new byte[K * N];
        for (int i = 0; i < K; i++) {
            int offset = i * (A + 1) * N;
            setTreeHeight(adrs, 0);
            setTreeIndex(adrs, (i << A) + indices[i]);
            byte[] node = c.thash(adrs, Arrays.copyOfRange(sig, offset, offset + N));
            for (int j = 0; j < A; j++) {
                byte[] auth = Arrays.copyOfRange(sig, offset + (j + 1) * N, offset + (j + 2) * N);
                setTreeHeight(adrs, j + 1);
                if (((indices[i] >>> j) & 1) == 0) {
                    setTreeIndex(adrs, getTreeIndex(adrs) / 2);
                    node = c.thash(adrs, node, auth);
                } else {
                    setTreeIndex(adrs, (getTreeIndex(adrs) - 1) / 2);
                    node = c.thash(adrs, auth, node);
                }
            }
            System.arraycopy(node, 0, roots, i * N, N);
        }
        byte[] pkAdrs = adrs.clone();
        setTypeAndClear(pkAdrs, FORS_ROOTS);
        setKeyPair(pkAdrs, getKeyPair(adrs));
        return c.thash(pkAdrs, roots);
    }

    /** PRF_msg for security category 1 (section 11.2.1). */
    private static byte[] prfMsg(byte[] skPrf, byte[] optRand, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(skPrf, "HmacSHA256"));
            mac.update(optRand);
            return Arrays.copyOf(mac.doFinal(message), N);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** H_msg for security category 1 (section 11.2.1): MGF1-SHA-256(R || PK.seed || SHA-256(R || PK.seed || PK.root || M), m). */
    private static byte[] hMsg(byte[] r, byte[] pkSeed, byte[] pkRoot, byte[] message) {
        MessageDigest sha = sha256();
        sha.update(r);
        sha.update(pkSeed);
        sha.update(pkRoot);
        sha.update(message);
        byte[] seed = concat(r, pkSeed, sha.digest());
        byte[] out = new byte[M];
        for (int counter = 0, done = 0; done < M; counter++) {
            sha.update(seed);
            sha.update(new byte[]{(byte) (counter >>> 24), (byte) (counter >>> 16), (byte) (counter >>> 8), (byte) counter});
            byte[] block = sha.digest();
            int n = Math.min(block.length, M - done);
            System.arraycopy(block, 0, out, done, n);
            done += n;
        }
        return out;
    }

    /** PRF, F, H and T_l for security category 1 (section 11.2.1). PK.seed padded to a block is hashed once. */
    private static class Hashes {
        private final MessageDigest seeded;
        private final byte[] skSeed;

        Hashes(byte[] pkSeed, byte[] skSeed) {
            this.skSeed = skSeed;
            this.seeded = sha256();
            seeded.update(pkSeed);
            seeded.update(new byte[64 - N]);
        }

        byte[] thash(byte[] adrs, byte[]... inputs) {
            MessageDigest sha;
            try {
                sha = (MessageDigest) seeded.clone();
            } catch (CloneNotSupportedException e) {
                throw new IllegalStateException(e);
            }
            sha.update(compressed(adrs));
            for (byte[] in : inputs)
                sha.update(in);
            return Arrays.copyOf(sha.digest(), N);
        }

        byte[] prf(byte[] adrs) {
            if (skSeed == null)
                throw new IllegalStateException("No secret seed");
            return thash(adrs, skSeed);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** ADRS^c (section 11.2). */
    private static byte[] compressed(byte[] adrs) {
        byte[] c = new byte[22];
        c[0] = adrs[3];
        System.arraycopy(adrs, 8, c, 1, 8);
        c[9] = adrs[19];
        System.arraycopy(adrs, 20, c, 10, 12);
        return c;
    }

    private static void putInt(byte[] adrs, int offset, int v) {
        adrs[offset] = (byte) (v >>> 24);
        adrs[offset + 1] = (byte) (v >>> 16);
        adrs[offset + 2] = (byte) (v >>> 8);
        adrs[offset + 3] = (byte) v;
    }

    private static int getInt(byte[] adrs, int offset) {
        return ((adrs[offset] & 0xff) << 24) | ((adrs[offset + 1] & 0xff) << 16) | ((adrs[offset + 2] & 0xff) << 8) | (adrs[offset + 3] & 0xff);
    }

    private static void setLayer(byte[] adrs, int layer) {
        putInt(adrs, 0, layer);
    }

    private static void setTree(byte[] adrs, long tree) {
        putInt(adrs, 4, 0);
        putInt(adrs, 8, (int) (tree >>> 32));
        putInt(adrs, 12, (int) tree);
    }

    private static void setTypeAndClear(byte[] adrs, int type) {
        putInt(adrs, 16, type);
        Arrays.fill(adrs, 20, 32, (byte) 0);
    }

    private static void setKeyPair(byte[] adrs, int i) {
        putInt(adrs, 20, i);
    }

    private static int getKeyPair(byte[] adrs) {
        return getInt(adrs, 20);
    }

    private static void setChain(byte[] adrs, int i) {
        putInt(adrs, 24, i);
    }

    private static void setHash(byte[] adrs, int i) {
        putInt(adrs, 28, i);
    }

    private static void setTreeHeight(byte[] adrs, int z) {
        putInt(adrs, 24, z);
    }

    private static void setTreeIndex(byte[] adrs, int i) {
        putInt(adrs, 28, i);
    }

    private static int getTreeIndex(byte[] adrs) {
        return getInt(adrs, 28);
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts)
            total += p.length;
        byte[] out = new byte[total];
        int offset = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, offset, p.length);
            offset += p.length;
        }
        return out;
    }
}
