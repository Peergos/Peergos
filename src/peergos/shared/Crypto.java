package peergos.shared;

import jsinterop.annotations.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.asymmetric.curve25519.*;
import peergos.shared.crypto.asymmetric.mldsa.Mldsa;
import peergos.shared.crypto.asymmetric.mlkem.Mlkem;
import peergos.shared.crypto.asymmetric.slhdsa.Slhdsa;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.random.*;
import peergos.shared.crypto.symmetric.*;

import java.util.function.*;

public class Crypto {

    private static Crypto INSTANCE;

    @JsProperty
    public final SafeRandom random;
    public final Hasher hasher;
    public final Salsa20Poly1305 symmetricProvider;
    public final Ed25519 signer;
    public final Curve25519 boxer;
    public final Mlkem mlkem;
    public final Mldsa mldsa;
    public final Slhdsa slhdsa;

    public Crypto(SafeRandom random, Hasher hasher, Salsa20Poly1305 symmetricProvider, Ed25519 signer, Curve25519 boxer, Mlkem mlkem, Mldsa mldsa, Slhdsa slhdsa) {
        this.random = random;
        this.hasher = hasher;
        this.symmetricProvider = symmetricProvider;
        this.signer = signer;
        this.boxer = boxer;
        this.mlkem = mlkem;
        this.mldsa = mldsa;
        this.slhdsa = slhdsa;
    }

    public static synchronized Crypto init(Supplier<Crypto> instanceCreator) {
        if (INSTANCE != null)
            return INSTANCE;
        Crypto instance = instanceCreator.get();
        INSTANCE = instance;
        SymmetricKey.addProvider(SymmetricKey.Type.TweetNaCl, instance.symmetricProvider);
        PublicSigningKey.addProvider(PublicSigningKey.Type.Ed25519, instance.signer);
        PublicSigningKey.addMldsaProvider(PublicSigningKey.Type.HybridEd25519MLDSA, instance.mldsa);
        PublicSigningKey.addSlhdsaProvider(PublicSigningKey.Type.SlhdsaSha2_128f, instance.slhdsa);
        SymmetricKey.setRng(SymmetricKey.Type.TweetNaCl, instance.random);
        PublicBoxingKey.addProvider(PublicBoxingKey.Type.Curve25519, instance.boxer);
        PublicBoxingKey.addMlkemProvider(PublicBoxingKey.Type.HybridCurve25519MLKEM, instance);
        PublicBoxingKey.setRng(PublicBoxingKey.Type.Curve25519, instance.random);
        return instance;
    }

    @JsMethod
    public static Crypto initJS() {
        SafeRandom.Javascript random = new SafeRandom.Javascript();
        Salsa20Poly1305.Javascript symmetricProvider = new Salsa20Poly1305.Javascript();
        Ed25519.Javascript signer = new Ed25519.Javascript();
        Curve25519.Javascript boxer = new Curve25519.Javascript();
        Mlkem mlkem = new Mlkem.Javascript();
        Mldsa mldsa = new Mldsa.Javascript();
        Slhdsa slhdsa = new Slhdsa.Javascript();
        return init(() -> new Crypto(random, new ScryptJS(), symmetricProvider, signer, boxer, mlkem, mldsa, slhdsa));
    }
}
