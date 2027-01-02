package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.storage.auth.*;
import peergos.shared.util.*;
import peergos.shared.inode.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;

import java.nio.file.*;
import java.util.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** A link whose target is itself a link, as a space moved after it was linked to leaves */
public class LinkChainTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.buildArgs().with("useIPFS", "false");
    private static UserService service;
    private static NetworkAccess network;
    private static final Random random = new Random(29);

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
        network = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    @Test
    public void aLinkToALinkToAnotherSpaceIsRead() throws Exception {
        String password = generatePassword();
        UserContext user = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        // its own writing space, under a link in the home folder
        user.getUserRoot().join().mkdir("team", user.network, false, user.mirrorBatId(), crypto).join();
        Path team = PathUtil.get(user.username, "team");
        user.shareWriteAccessWith(team, Collections.emptySet()).join();
        FileWrapper teamDir = user.getByPath(team).join().get();
        Assert.assertTrue(teamDir.isLink());
        teamDir.uploadOrReplaceFile("a.txt", AsyncReader.build("hi".getBytes()), 2, user.network, crypto, () -> false, x -> {}).join();

        // a second link, in the home folder, to the first
        FileWrapper home = user.getUserRoot().join();
        WritableAbsoluteCapability homeCap = home.writableFilePointer();
        WritableAbsoluteCapability firstLink = (WritableAbsoluteCapability) teamDir.getLinkPointer().capability;
        WritableAbsoluteCapability secondLink = new WritableAbsoluteCapability(homeCap.owner, homeCap.writer,
                crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH), Optional.of(Bat.random(crypto.random)),
                SymmetricKey.random(), SymmetricKey.random());
        FileProperties props = teamDir.getFileProperties().withName("chain");
        user.network.synchronizer.applyComplexUpdate(homeCap.owner, home.signingPair(), (s, c) ->
                CryptreeNode.createAndCommitLink(home, firstLink, props, true, secondLink, SymmetricKey.random(),
                                user.mirrorBatId(), crypto, user.network, s, c)
                        .thenCompose(v -> home.getPointer().fileAccess.addChildrenAndCommit(v, c,
                                List.of(new NamedRelativeCapability(new PathElement("chain"), homeCap.relativise(secondLink),
                                        Optional.of(true), Optional.of(props.mimeType), Optional.of(props.created))),
                                homeCap, home.signingPair(), user.mirrorBatId(), user.network, crypto))).join();

        UserContext again = ensureSignedUp(user.username, password, network.clear(), crypto);
        FileWrapper chain = again.getByPath(PathUtil.get(user.username, "chain")).join().get();
        Set<FileWrapper> children = chain.getChildren(crypto.hasher, again.network).join();
        Assert.assertEquals(Set.of("a.txt"), children.stream().map(FileWrapper::getName).collect(java.util.stream.Collectors.toSet()));
    }
}
