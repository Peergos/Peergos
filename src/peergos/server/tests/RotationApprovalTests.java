package peergos.server.tests;

import io.libp2p.core.*;
import io.libp2p.core.crypto.*;
import io.libp2p.crypto.keys.*;
import org.junit.*;
import peergos.server.*;
import peergos.server.corenode.*;
import peergos.server.login.*;
import peergos.server.routing.*;
import peergos.server.sql.*;
import peergos.server.storage.admin.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.login.*;
import peergos.shared.routing.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import com.webauthn4j.data.client.*;
import java.time.*;
import java.util.*;
import java.util.function.*;

/** The PKI takes a rotation away from an Ed25519 identity only with its home server's approval, which that server
 *  gives only after the user's login checks there.
 */
public class RotationApprovalTests {
    private static final Crypto crypto = Main.initCrypto();
    private static final String USERNAME = "alice";

    private static SigningKeyPair ed25519() {
        return SigningKeyPair.random(crypto.random, crypto.signer);
    }

    private static SigningPrivateKeyAndPublicHash signer(SigningKeyPair pair) {
        return new SigningPrivateKeyAndPublicHash(ContentAddressedStorage.hashKey(pair.publicSigningKey), pair.secretSigningKey);
    }

    private static final class Home {
        final PrivKey priv = Ed25519Kt.generateEd25519KeyPair().getFirst();
        final Multihash peerId = Multihash.decode(PeerId.fromPubKey(priv.publicKey()).getBytes());
        final SigningKeyPair login = ed25519();
        final HostedIdentityRouting hosted;
        List<UserPublicKeyLink> chain = List.of();

        Home() throws Exception {
            java.sql.Connection conn = new Sqlite.UncloseableConnection(Sqlite.build(":memory:"));
            JdbcAccount account = new JdbcAccount(() -> conn, new SqliteCommands(), new Origin("https://localhost"), "localhost");
            UserStaticData entry = new UserStaticData(Collections.emptyList(), SymmetricKey.random(), Optional.empty(), Optional.empty());
            account.setLoginData(new LoginData(USERNAME, entry, login.publicSigningKey, Optional.empty())).join();
            QuotaAdmin hostsAlice = (QuotaAdmin) java.lang.reflect.Proxy.newProxyInstance(QuotaAdmin.class.getClassLoader(),
                    new Class[]{QuotaAdmin.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getQuota"))
                            return USERNAME.equals(args[0]) ? 1L << 30 : 0L;
                        throw new UnsupportedOperationException(method.getName());
                    });
            CoreNode core = (CoreNode) java.lang.reflect.Proxy.newProxyInstance(CoreNode.class.getClassLoader(),
                    new Class[]{CoreNode.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getChain"))
                            return Futures.of(chain);
                        throw new UnsupportedOperationException(method.getName());
                    });
            hosted = new HostedIdentityRouting(core, hostsAlice, account, null, List.of(), m -> null,
                    Optional.of(ServerSigningKeys.fromLibp2p(priv, crypto.signer).secretSigningKey));
        }

        Cid provider() {
            return new Cid(1, Cid.Codec.LibP2pKey, peerId.type, peerId.getHash());
        }

        IdentityRouting.Approval approve(PublicKeyHash newOwner, SigningKeyPair loginKey) {
            byte[] auth = TimeLimitedClient.signNow(loginKey.secretSigningKey).join();
            return hosted.approveRotation(new IdentityRouting.ApprovalRequest(USERNAME, newOwner, loginKey.publicSigningKey,
                    auth, Optional.empty())).join();
        }
    }

    private static boolean failed(Runnable r) {
        try {
            r.run();
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    @Test
    public void aRotationAwayFromEd25519NeedsItsHomeServersApproval() throws Exception {
        Home home = new Home();
        SigningKeyPair ed = ed25519(), slh = SigningKeyPair.randomSlhdsa(crypto.random, crypto.slhdsa);
        LocalDate expiry = LocalDate.now().plusYears(1);
        List<UserPublicKeyLink> existing = UserPublicKeyLink.createInitial(signer(ed), USERNAME, expiry, List.of(home.provider())).join();
        List<UserPublicKeyLink> step = UserPublicKeyLink.createChain(signer(ed), signer(slh), USERNAME, expiry, List.of(home.provider())).join();
        List<UserPublicKeyLink> rotated = List.of(step.get(0), step.get(1));
        PublicKeyHash slhHash = ContentAddressedStorage.hashKey(slh.publicSigningKey);

        Assert.assertTrue("not without the login key", failed(() -> home.approve(slhHash, ed25519())));
        BiPredicate<Multihash, Multihash> noMoves = (a, b) -> false;
        home.chain = existing;
        String token = home.approve(slhHash, home.login).token.get();

        Assert.assertTrue(IpfsCoreNode.isApproved(USERNAME, existing, rotated, token, crypto.signer, noMoves));
        Assert.assertFalse("no approval", IpfsCoreNode.isApproved(USERNAME, existing, rotated, "", crypto.signer, noMoves));
        Assert.assertFalse("for another key", IpfsCoreNode.isApproved(USERNAME, existing, rotated,
                home.approve(ContentAddressedStorage.hashKey(ed25519().publicSigningKey), home.login).token.get(), crypto.signer, noMoves));
        Home other = new Home();
        other.chain = existing;
        Assert.assertFalse("by a server the chain doesn't name", IpfsCoreNode.isApproved(USERNAME, existing, rotated,
                other.approve(slhHash, other.login).token.get(), crypto.signer, noMoves));
        Assert.assertTrue("a renewal needs none", IpfsCoreNode.isApproved(USERNAME, existing,
                UserPublicKeyLink.createInitial(signer(ed), USERNAME, expiry.plusDays(1), List.of(home.provider())).join(), "", crypto.signer, noMoves));

        // the Ed25519 key alone can't name another server, which would then approve
        List<UserPublicKeyLink> elsewhere = UserPublicKeyLink.createInitial(signer(ed), USERNAME, expiry, List.of(other.provider())).join();
        Assert.assertFalse("moving the claim needs its server's approval", IpfsCoreNode.isApproved(USERNAME, existing, elsewhere, "", crypto.signer, noMoves));
        Assert.assertTrue("unless that server moved its own peer id there", IpfsCoreNode.isApproved(USERNAME, existing, elsewhere, "",
                crypto.signer, (a, b) -> a.equals(home.peerId) && b.equals(other.peerId)));
        Assert.assertTrue("or approved the move", IpfsCoreNode.isApproved(USERNAME, existing, elsewhere,
                home.approve(ContentAddressedStorage.hashKey(ed.publicSigningKey), home.login).token.get(), crypto.signer, noMoves));

        // an approval is for the chain it extends
        home.chain = elsewhere;
        String forOtherChain = home.approve(slhHash, home.login).token.get();
        Assert.assertFalse("not onto a chain changed since", IpfsCoreNode.isApproved(USERNAME, existing, rotated, forOtherChain, crypto.signer, noMoves));
    }
}
