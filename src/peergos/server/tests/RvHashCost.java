package peergos.server.tests;

import peergos.server.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.symmetric.*;

import java.util.*;

/** What hashing a 1 MiB fragment costs beside decrypting it */
public class RvHashCost {
    public static void main(String[] a) {
        Crypto crypto = Main.initCrypto();
        byte[] data = crypto.random.randomBytes(1024 * 1024);
        SymmetricKey key = SymmetricKey.random();
        byte[] nonce = key.createNonce(), cipher = key.encrypt(data, nonce);
        for (int round = 0; round < 4; round++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < 400; i++)
                crypto.hasher.sha256(data).join();
            long t1 = System.nanoTime();
            for (int i = 0; i < 100; i++)
                key.decrypt(cipher, nonce);
            long t2 = System.nanoTime();
            System.out.printf("%nRV sha256 %.0f MiB/s, decrypt %.0f MiB/s%n", 400 / ((t1 - t0) / 1e9), 100 / ((t2 - t1) / 1e9));
        }
        System.exit(0);
    }
}
