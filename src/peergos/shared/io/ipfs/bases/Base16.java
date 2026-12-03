package peergos.shared.io.ipfs.bases;

import peergos.shared.util.*;

public class Base16 {
    public static byte[] decode(String hex)
    {
        return ArrayOps.hexToBytes(hex);
    }

    public static String encode(byte[] data)
    {
        return ArrayOps.bytesToHex(data);
    }
}
