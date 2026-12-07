package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.net.*;
import java.util.*;

public class SignupReplayTests {
    private static final Args args = UserTests.buildArgs().with("useIPFS", "false");
    private static final Crypto crypto = Main.initCrypto();
    private static NetworkAccess network;
    private static HTTPCoreNode core;

    @BeforeClass
    public static void init() throws Exception {
        Main.PKI_INIT.main(args);
        int port = args.getInt("port");
        network = Builder.buildLocalJavaNetworkAccess(port).join();
        core = new HTTPCoreNode(new JavaPoster(new URI("http://localhost:" + port).toURL(), false));
    }

    @Test
    public void replayedSignupCannotOverwriteLoginData() throws Exception {
        String username = PeergosNetworkUtils.generateUsername(new Random());
        String password = UserTests.randomString();
        UserContext.signUp(username, password, "", network, crypto).join();

        List<UserPublicKeyLink> chain = core.getChain(username).join();
        UserPublicKeyLink last = chain.get(chain.size() - 1);
        SigningKeyPair attacker = SigningKeyPair.random(crypto.random, crypto.signer);
        LoginData forged = new LoginData(username,
                new UserStaticData(List.of(), SymmetricKey.random(), Optional.empty(), Optional.empty()),
                attacker.publicSigningKey, Optional.empty());
        OpLog ops = new OpLog(new ArrayList<>(), new Pair<>(forged, new byte[64]), Optional.empty());
        ProofOfWork work = crypto.hasher.generateProofOfWork(ProofOfWork.DEFAULT_DIFFICULTY,
                new CborObject.CborList(List.of(last)).serialize()).join();
        try {
            core.signup(username, last, ops, work, "").join();
            Assert.fail("Signup accepted for an existing username");
        } catch (Exception expected) {}

        NetworkAccess fresh = Builder.buildLocalJavaNetworkAccess(args.getInt("port")).join();
        UserContext.signIn(username, password, UserTests::noMfa, fresh, crypto).join();
    }

    @Test
    public void cannotPadAnotherUsersChain() {
        String username = PeergosNetworkUtils.generateUsername(new Random());
        UserContext.signUp(username, UserTests.randomString(), "", network, crypto).join();

        List<UserPublicKeyLink> chain = core.getChain(username).join();
        UserPublicKeyLink last = chain.get(chain.size() - 1);
        UserPublicKeyLink padded = new UserPublicKeyLink(last.owner, last.claim, Optional.of(new byte[1024 * 1024]));
        List<UserPublicKeyLink> attack = new ArrayList<>(chain.subList(0, chain.size() - 1));
        attack.add(padded);
        try {
            core.updateChain(username, attack, ProofOfWork.empty(), "").join();
        } catch (Exception expected) {}
        Assert.assertEquals(chain, core.getChain(username).join());
    }
}
