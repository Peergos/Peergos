package peergos.server.tests;
import java.net.URLDecoder;
import java.net.URI;
import java.time.*;
import java.util.concurrent.atomic.*;
import java.util.logging.*;

import peergos.server.crypto.asymmetric.curve25519.*;
import peergos.server.crypto.hash.*;
import peergos.server.crypto.random.*;
import peergos.server.crypto.symmetric.*;
import peergos.server.messages.*;
import peergos.server.sync.DirectorySync;
import peergos.server.tests.util.*;
import peergos.server.user.*;
import peergos.server.util.*;

import org.junit.*;
import static org.junit.Assert.*;

import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.asymmetric.curve25519.Curve25519PublicKey;
import peergos.shared.crypto.asymmetric.mlkem.HybridCurve25519MLKEMPublicKey;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.server.*;
import peergos.shared.hamt.ChampWrapper;
import peergos.shared.inode.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.io.ipfs.bases.Charsets;
import peergos.shared.login.mfa.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.storage.controller.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.user.fs.transaction.*;
import peergos.shared.util.*;
import peergos.shared.util.Exceptions;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

public abstract class UserTests {
	private static final Logger LOG = Logging.LOG();
    static {
        ThumbnailGenerator.setInstance(new JavaImageThumbnailer());
    }

    public static int RANDOM_SEED = 666;
    protected final NetworkAccess network;
    protected final UserService service;
    protected static final Crypto crypto = Main.initCrypto();

    private static Random random = new Random(RANDOM_SEED);

    public UserTests(NetworkAccess network, UserService service) {
        this.network = network;
        this.service = service;
    }

    public abstract Args getArgs();

    public static Args buildArgs() {
        try {
            Path peergosDir = Files.createTempDirectory("peergos");
            int port = TestPorts.getPort();
            int proxyPort = TestPorts.getPort();
            int gatewayPort = TestPorts.getPort();
            int ipfsApiPort = TestPorts.getPort();
            int ipfsGatewayPort = TestPorts.getPort();
            int ipfsSwarmPort = TestPorts.getTcpAndUdpPort();
            return Args.parse(new String[]{
                    "-port", Integer.toString(port),
                    "-proxy-target", "/ip4/127.0.0.1/tcp/" + proxyPort,
                    "-gateway-port", Integer.toString(gatewayPort),
                    "-ipfs-api-address", "/ip4/127.0.0.1/tcp/" + ipfsApiPort,
                    "-ipfs-gateway-address", "/ip4/127.0.0.1/tcp/" + ipfsGatewayPort,
                    "-ipfs-swarm-port", Integer.toString(ipfsSwarmPort),
                    "-ipfs.metrics.port", Integer.toString(TestPorts.getPort()),
                    "-admin-usernames", "peergos",
                    "-log-to-console", "true",
                    "-enable-gc", "true",
                    "-gc.period.millis", "60000",
                    "max-users", "10000",
                    "max-daily-signups", "20000",
                    Main.PEERGOS_PATH, peergosDir.toString(),
                    "peergos.password", "testpassword",
                    "pki.keygen.password", "testpkipassword",
                    "pki.keyfile.password", "testpassword",
            });
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static final List<String> SERVER_DBS = Arrays.asList(
            "transactions-sql-file",
            "bat-store",
            "mutable-pointers-file",
            "social-sql-file",
            "space-requests-sql-file",
            "account-sql-file",
            "quotas-sql-file",
            "space-usage-sql-file",
            "link-counts-sql-file",
            "server-messages-sql-file",
            "serverids-file",
            "partition-status-file",
            "block-metadata-sql-file");

    /** Run all the server's databases in RAM. Only safe for tests that never restart a server,
     *  as nothing survives the process it was written in.
     */
    public static Args useMemoryDbs(Args args) {
        Args res = args;
        for (String db : SERVER_DBS)
            res = res.with(db, ":memory:");
        return res;
    }

    public static void deleteFiles(File f) {
        if (! f.exists())
            return;
        if (f.isDirectory()) {
            for (File child : f.listFiles()) {
                deleteFiles(child);
            }
        }
        f.delete();
    }

    public void gc() {
        service.gc.collect(e -> Futures.of(true));
    }

    protected String generateUsername() {
        return "test" + Math.abs(random.nextInt() % 1_000_000);
    }

    private static CompletableFuture<FileWrapper> uploadFileSection(FileWrapper parent,
                                                                    String filename,
                                                                    AsyncReader fileData,
                                                                    long startIndex,
                                                                    long endIndex,
                                                                    NetworkAccess network,
                                                                    Crypto crypto,
                                                                    ProgressConsumer<Long> monitor) {
        return parent.uploadFileSection(filename, fileData, false, startIndex, endIndex, Optional.empty(),
                true, network, crypto, () -> false, monitor, crypto.random.randomBytes(32), Optional.empty(), Optional.of(Bat.random(crypto.random)),
                parent.mirrorBatId());
    }

    @After
    public void clearBuffer() {
        if (network instanceof BufferedNetworkAccess) {
            ((BufferedNetworkAccess) network).forceClear();
        } else
            network.clear();
    }

    @Test
    public void serializationSizesSmall() {
        SigningKeyPair signer = SigningKeyPair.random(crypto.random, crypto.signer);
        byte[] rawSignPub = signer.publicSigningKey.serialize(); // 36
        byte[] rawSignSecret = signer.secretSigningKey.serialize(); // 68
        byte[] rawSignBoth = signer.serialize(); // 105
        BoxingKeyPair boxer = BoxingKeyPair.randomCurve25519(crypto.random, crypto.boxer);
        byte[] rawBoxPub = boxer.publicBoxingKey.serialize(); // 36
        byte[] rawBoxSecret = boxer.secretBoxingKey.serialize(); // 36
        byte[] rawBoxBoth = boxer.serialize(); // 73
        SymmetricKey sym = SymmetricKey.random();
        byte[] rawSym = sym.serialize(); // 37
        Assert.assertTrue("Serialization overhead isn't too much", rawSignPub.length <= 32 + 4);
        Assert.assertTrue("Serialization overhead isn't too much", rawSignSecret.length <= 64 + 4);
        Assert.assertTrue("Serialization overhead isn't too much", rawSignBoth.length <= 96 + 9);
        Assert.assertTrue("Serialization overhead isn't too much", rawBoxPub.length <= 32 + 4);
        Assert.assertTrue("Serialization overhead isn't too much", rawBoxSecret.length <= 32 + 4);
        Assert.assertTrue("Serialization overhead isn't too much", rawBoxBoth.length <= 64 + 9);
        Assert.assertTrue("Serialization overhead isn't too much", rawSym.length <= 33 + 4);
    }

    @Test
    public void differentLoginTypes() throws Exception {
        String username = generateUsername();
        String password = "letmein";
        String extraSalt = ArrayOps.bytesToHex(crypto.random.randomBytes(32));
        List<ScryptGenerator> params = Arrays.asList(
                new ScryptGenerator(17, 8, 1, 96, extraSalt),
                new ScryptGenerator(17, 8, 1, 64, extraSalt),
                new ScryptGenerator(18, 8, 1, 96, extraSalt),
                new ScryptGenerator(19, 8, 1, 96, extraSalt),
                new ScryptGenerator(17, 9, 1, 96, extraSalt)
        );
        for (ScryptGenerator p: params) {
            long t1 = System.currentTimeMillis();
            UserUtil.generateUser(username, password, crypto, p).get();
            long t2 = System.currentTimeMillis();
            LOG.info("User gen took " + (t2 - t1) + " mS");
            System.gc();
        }
    }

    @Test
    public void javascriptCompatible() {
        String username = generateUsername();
        String password = "test01";

        SafeRandomJava random = new SafeRandomJava();
        UserUtil.generateUser(username, password, crypto, SecretGenerationAlgorithm.getLegacy(random)).thenAccept(userWithRoot -> {
		    PublicSigningKey expected = PublicSigningKey.fromString("7HvEWP6yd1UD8rOorfFrieJ8S7yC8+l3VisV9kXNiHmI7Eav7+3GTRSVBRCymItrzebUUoCi39M6rdgeOU9sXXFD");
		    if (! expected.equals(userWithRoot.getUser().publicSigningKey))
		        throw new IllegalStateException("Generated user different from the Javascript! \n"+userWithRoot.getUser().publicSigningKey + " != \n"+expected);
        });
    }

    @Test
    public void randomSignup() {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        InstanceAdmin.VersionInfo version = network.instanceAdmin.getVersionInfo().join();
        Assert.assertTrue(! version.version.isBefore(Version.parse("0.0.0")));

        FileWrapper userRoot = context.getUserRoot().join();
        Assert.assertTrue("owner uses identity multihash", userRoot.getPointer().capability.owner.isIdentity());
        Assert.assertEquals("signer uses identity multihash unless it is a composite key",
                ! SigningKeyPair.HYBRID_WRITERS, userRoot.getPointer().capability.writer.isIdentity());
        Assert.assertTrue("user root does not have a retrievable parent",
                ! userRoot.retrieveParent(network).join().isPresent());

        String someUrlFragment = "Somedata";
        UserContext.EncryptedURL encryptedURL = context.encryptURL(someUrlFragment);
        String decryptedUrl = context.decryptURL(encryptedURL.base64Ciphertext, encryptedURL.base64Nonce);
        Assert.assertTrue(decryptedUrl.equalsIgnoreCase(someUrlFragment));
    }

    @Test
    public void singleSignUp() throws InterruptedException,TimeoutException {
        // This is to ensure a user can't accidentally sign up rather than login and overwrite all their data
        String username = generateUsername();
        String password = "password";
        PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        CompletableFuture<UserContext> secondSignup = UserContext.signUp(username, password, "", network, crypto);
        try {
            secondSignup.get(10, TimeUnit.SECONDS);
            Assert.fail("Second sign up should fail");
        } catch (ExecutionException e) {
            // expected: signup should fail
        }
    }

    public static CompletableFuture<MultiFactorAuthResponse> noMfa(MultiFactorAuthRequest req) {
        throw new IllegalStateException("Unsupported!");
    }

    @Test
    public void errorLoggingInToDeletedAccont() {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        context.deleteAccount(password, UserTests::noMfa).join();

        try {
            PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        } catch (Exception e) {
            if (! e.getMessage().contains("User has been deleted"))
                throw new RuntimeException("Incorrect error message");
        }
    }

    @Test
    public void expiredSignin() {
        String username = generateUsername();
        String password = "password";
        // set username claim to an expiry in the past
        UserContext context = UserContext.signUpGeneral(username, password, "", Optional.empty(), id -> {},
                Optional.empty(), LocalDate.now().minusDays(1),
                network, crypto, SecretGenerationAlgorithm.getDefault(crypto.random), t -> {}).join();

        LocalDate expiry = context.getUsernameClaimExpiry().join();
        Assert.assertTrue(expiry.isBefore(LocalDate.now()));

        context.ensureUsernameClaimRenewed().join();
        UserContext context2 = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        LocalDate expiry2 = context2.getUsernameClaimExpiry().join();
        Assert.assertTrue(expiry2.isAfter(LocalDate.now()));
    }

    @Test
    public void expiredSigninAfterPasswordChange() {
        String username = generateUsername();
        String password = "password";
        UserContext context = UserContext.signUpGeneral(username, password, "", Optional.empty(), id -> {},
                Optional.empty(), LocalDate.now().minusDays(2),
                network, crypto, SecretGenerationAlgorithm.getDefault(crypto.random), x -> {}).join();
        String newPassword = "G'day mate!";

        // change password and set username claim to an expiry in the past
        SecretGenerationAlgorithm alg = context.getKeyGenAlgorithm().join();
        SecretGenerationAlgorithm newAlg = SecretGenerationAlgorithm.withNewSalt(alg, crypto.random);
        context = context.changePassword(password, newPassword, alg, newAlg, LocalDate.now().minusDays(1), UserTests::noMfa).join();

        LocalDate expiry = context.getUsernameClaimExpiry().join();
        Assert.assertTrue(expiry.isBefore(LocalDate.now()));

        context.ensureUsernameClaimRenewed().join();
        UserContext context2 = PeergosNetworkUtils.ensureSignedUp(username, newPassword, network, crypto);
        LocalDate expiry2 = context2.getUsernameClaimExpiry().join();
        Assert.assertTrue(expiry2.isAfter(LocalDate.now()));
    }

    @Test
    public void noRepeatedPassword() {
        // This is to ensure a user can't change their password to a previously used password
        String username = generateUsername();
        String password1 = "pass1";
        String password2 = "pass2";
        UserContext context1 = PeergosNetworkUtils.ensureSignedUp(username, password1, network, crypto);
        UserContext context2 = context1.changePassword(password1, password2, UserTests::noMfa).join();
        try {
            context2.changePassword(password2, password1, UserTests::noMfa).join();
        } catch (Throwable t) {
            Assert.assertTrue(t.getMessage().contains("You must change to a different password."));
        }
    }

    @Test
    public void duplicateSignUp() {
        String username = generateUsername();
        String password1 = "password1";
        String password2 = "password2";
        PeergosNetworkUtils.ensureSignedUp(username, password1, network, crypto);
        try {
            UserContext.signUp(username, password2, "", network, crypto).get();
        } catch (Exception e) {
            if (! e.getMessage().contains("User already exists"))
                Assert.fail("Incorrect error message");
        }
    }

    @Test
    public void repeatedSignUp() {
        String username = generateUsername();
        String password = "password";
        PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        try {
            UserContext.signUp(username, password, "", network, crypto).get();
        } catch (Exception e) {
            if (!Exceptions.getRootCause(e).getMessage().contains("User already exists"))
                Assert.fail("Incorrect error message");
        }
    }

    /** A link the server will never serve again fails at once, saying why, rather than after a
     *  minute of retries: the viewer is on a loading page all that time. Asked over http, as a
     *  browser asks, since that is the route that retries. */
    @Test
    public void refusedSecretLinksFailFast() throws Exception {
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "password", network, crypto);
        context.getUserRoot().join().mkdir("linked", network, false, context.mirrorBatId(), crypto).join();
        String path = username + "/linked";

        LinkProperties once = context.createSecretLink(path, false, Optional.empty(), Optional.of(1), "", false).join();
        NetworkAccess http = Builder.buildJavaNetworkAccess(new URI("http://localhost:" + getArgs().getArg("port")).toURL(),
                false, Optional.empty(), Optional.empty()).join();
        http.dhtClient.getSecretLink(once.toLink(context.signer.publicKeyHash)).join();
        refusedQuickly(http, once.toLink(context.signer.publicKeyHash), SecretLink.USED_UP);

        LinkProperties expired = context.createSecretLink(path, false, Optional.of(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1)), Optional.empty(), "", false).join();
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("GMT-05:00"));
            refusedQuickly(http, expired.toLink(context.signer.publicKeyHash), SecretLink.EXPIRED);
        } finally {
            TimeZone.setDefault(original);
        }

        LinkProperties deleted = context.createSecretLink(path, false, Optional.empty(), Optional.empty(), "", false).join();
        context.deleteSecretLink(deleted.label, PathUtil.get(path), false).join();
        refusedQuickly(http, deleted.toLink(context.signer.publicKeyHash), SecretLink.MISSING);
    }

    private static void refusedQuickly(NetworkAccess http, SecretLink link, String reason) {
        long start = System.currentTimeMillis();
        try {
            http.dhtClient.getSecretLink(link).join();
            Assert.fail("Should have been refused: " + reason);
        } catch (CompletionException e) {
            long took = System.currentTimeMillis() - start;
            Assert.assertTrue("Refused for another reason: " + e.getMessage(), SecretLink.isRefused(Exceptions.getRootCause(e)));
            Assert.assertTrue(URLDecoder.decode(Exceptions.getRootCause(e).getMessage(), Charsets.UTF_8).contains(reason));
            Assert.assertTrue("A refusal took " + took + "ms, as if it were retried", took < 5_000);
        }
    }

    @Test
    public void deleteWritableFolderWithSecretLinkToDescendant() {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        context.getUserRoot().join().mkdir("sync", network, false, context.mirrorBatId(), crypto).join();

        LinkProperties syncLink = DirectorySync.init(context, username + "/sync");
        // create a secret link to a subdir of sync, then delete sync dir
        Path syncPath = PathUtil.get(username, "sync");
        context.getByPath(syncPath).join().get()
                .mkdir("subdir", network, false, context.mirrorBatId(), crypto).join();
        LinkProperties subdirLink = context.createSecretLink(syncPath.resolve("subdir").toString(), false, Optional.empty(), Optional.empty(), "", false).join();

        FileWrapper syncDir = context.getByPath(syncPath).join().get();
        FileWrapper deleted = syncDir.remove(context.getUserRoot().join(), syncPath, context).join();

        Map<Path, SharedWithState> sharedWith = context.sharedWithCache.getAllDescendantShares(syncPath, deleted.version).join();
        Assert.assertTrue(sharedWith.isEmpty());

        try {
            // test that the secret link itself has been removed
            EncryptedCapability ecap = network.dhtClient.getSecretLink(syncLink.toLink(context.signer.publicKeyHash)).join();
        } catch (Exception e) {
            if (!URLDecoder.decode(e.getMessage(), Charsets.UTF_8).contains("No secret link"))
                throw new RuntimeException("Failed");
        }

        try {
            // test that the secret link itself has been removed
            EncryptedCapability ecap = network.dhtClient.getSecretLink(subdirLink.toLink(context.signer.publicKeyHash)).join();
        } catch (Exception e) {
            if (! URLDecoder.decode(e.getMessage(), Charsets.UTF_8).contains("No secret link"))
                throw new RuntimeException("Failed");
        }

        // now try to init sync dir again
        context.getUserRoot().join().mkdir("sync", network, false, context.mirrorBatId(), crypto).join();
        DirectorySync.init(context, username + "/sync");
    }

    @Test
    public void webdavHashesSet() {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        byte[] contents = new byte[0];
        HashTreeBuilder hash = new HashTreeBuilder(0, FileProperties.chunkSizeForNewFiles());
        hash.setChunk(0, contents, context.crypto.hasher).join();
        HashTree h = hash.complete(context.crypto.hasher).join();
        String filename = "afile.bin";
        context.getUserRoot().join()
                .uploadFileWithHash(filename, AsyncReader.build(contents), 0, Optional.of(h), Optional.empty(), Optional.empty(), network, crypto, x -> {}).join();
        FileWrapper emptyFile = context.getByPath(Paths.get(username, filename)).join().get();
        HashBranch expected = emptyFile.getFileProperties().treeHash.get();
        HashBranch empty = h.branch(0);
        Assert.assertEquals(expected, empty);

        byte[] data = new byte[1024];
        context.getUserRoot().join().uploadOrReplaceFile(filename, AsyncReader.build(data), data.length, context.network, context.crypto, () -> false, l -> {}).join();
        FileWrapper updatedFile = context.getByPath(Paths.get(username, filename)).join().get();
        HashBranch nonEmpty = updatedFile.getFileProperties().treeHash.get();
        Assert.assertNotEquals(nonEmpty, empty);

        Assert.assertTrue(updatedFile.getFileProperties().modified.isAfter(emptyFile.getFileProperties().modified));
    }

    @Test
    public void namesWithLeadingAndTrailingSpaces() {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        byte[] data = randomData(1024);
        FileWrapper dir = context.getUserRoot().join()
                .getOrMkdirs(List.of(" dir ", "sub "), network, false, context.mirrorBatId(), crypto).join();
        for (String name : List.of(" leading.txt", "trailing.txt ", " both "))
            dir = dir.uploadOrReplaceFile(name, AsyncReader.build(data), data.length, network, crypto, () -> false, l -> {}).join();

        for (String name : List.of(" leading.txt", "trailing.txt ", " both ")) {
            String path = username + "/ dir /sub /" + name;
            Optional<FileWrapper> f = context.getByPath(path).join();
            Assert.assertTrue(path, f.isPresent());
            Assert.assertEquals(name, f.get().getName());
        }
        Assert.assertTrue(context.getByPath(username + "/ dir /sub / leading.txt").join().isPresent());

        // a folder upload builds paths from the names it is given
        FileWrapper.FileUploadProperties upload = new FileWrapper.FileUploadProperties("in folder.txt ",
                () -> AsyncReader.build(data), 0, data.length, Optional.empty(), Optional.empty(), false, false, x -> {});
        context.getUserRoot().join().uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(List.of(" dir ", "sub ", " deeper "), List.of(upload))),
                context.mirrorBatId(), network, crypto, context.getTransactionService(), f -> Futures.of(false), f -> Futures.of(true), () -> true).join();
        Assert.assertTrue(context.getByPath(username + "/ dir /sub / deeper /in folder.txt ").join().isPresent());
    }

    /** An in-flight upload holds the write lock for the whole file, so reads must not queue behind it.
     */
    @Test
    public void navigateDuringUpload() {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        byte[] existingData = randomData(1024);
        context.getUserRoot().join().uploadOrReplaceFile("existing.bin", AsyncReader.build(existingData),
                existingData.length, context.network, context.crypto, () -> false, l -> {}).join();

        byte[] data = randomData(2 * Chunk.LEGACY_SIZE);
        BlockingReader blocking = new BlockingReader(AsyncReader.build(data), Chunk.LEGACY_SIZE);
        CompletableFuture<FileWrapper> upload = context.getUserRoot().join()
                .uploadOrReplaceFile("uploading.bin", blocking, data.length, context.network, context.crypto,
                        () -> false, l -> {});
        blocking.awaitBlocked();
        Assert.assertFalse("upload is still in flight", upload.isDone());

        // all of these queue behind the upload without a separate read queue
        FileWrapper existing = context.getByPath(PathUtil.get(username, "existing.bin")).join().get();
        Assert.assertEquals(existingData.length, existing.getSize());

        Set<String> childNames = context.getUserRoot().join().getChildren(crypto.hasher, network).join()
                .stream().map(FileWrapper::getName).collect(Collectors.toSet());
        Assert.assertTrue(childNames.contains("existing.bin"));

        byte[] retrieved = Serialize.readFully(existing.getInputStream(network, crypto, x -> {}).join(),
                existingData.length).join();
        Assert.assertArrayEquals(existingData, retrieved);

        blocking.unblock();
        upload.join();

        FileWrapper uploaded = context.getByPath(PathUtil.get(username, "uploading.bin")).join().get();
        Assert.assertEquals(data.length, uploaded.getSize());
        Assert.assertArrayEquals(data, Serialize.readFully(uploaded.getInputStream(network, crypto, x -> {}).join(),
                data.length).join());
    }

    /** Opening an app whose data dir already exists must not wait for an in-flight upload.
     */
    @Test
    public void openAppDuringUpload() throws Exception {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        App.init(context, "calendar").join();

        byte[] data = randomData(2 * Chunk.LEGACY_SIZE);
        BlockingReader blocking = new BlockingReader(AsyncReader.build(data), Chunk.LEGACY_SIZE);
        CompletableFuture<FileWrapper> upload = context.getUserRoot().join()
                .uploadOrReplaceFile("uploading.bin", blocking, data.length, context.network, context.crypto,
                        () -> false, l -> {});
        blocking.awaitBlocked();
        Assert.assertFalse("upload is still in flight", upload.isDone());

        App calendar = App.init(context, "calendar").get(60, TimeUnit.SECONDS);
        Assert.assertTrue(calendar.dirInternal(null, null).get(60, TimeUnit.SECONDS).isEmpty());

        blocking.unblock();
        upload.join();

        Assert.assertEquals(data.length, context.getByPath(PathUtil.get(username, "uploading.bin")).join().get().getSize());
    }

    /** Opening what a friend has shared must not wait for an in-flight upload either.
     */
    @Test
    public void openFriendsFolderDuringUpload() throws Exception {
        UserContext context = PeergosNetworkUtils.ensureSignedUp(generateUsername(), "password", network, crypto);
        UserContext friend = PeergosNetworkUtils.ensureSignedUp(generateUsername(), "password", network, crypto);
        PeergosNetworkUtils.friendBetweenGroups(List.of(context), List.of(friend));
        friend.getUserRoot().join().mkdir("photos", network, false, friend.mirrorBatId(), crypto).join();
        Path shared = PathUtil.get(friend.username, "photos");
        friend.shareReadAccessWith(shared, Set.of(context.username)).join();
        Assert.assertTrue(context.getByPath(shared).join().isPresent());

        byte[] data = randomData(2 * Chunk.LEGACY_SIZE);
        BlockingReader blocking = new BlockingReader(AsyncReader.build(data), Chunk.LEGACY_SIZE);
        CompletableFuture<FileWrapper> upload = context.getUserRoot().join()
                .uploadOrReplaceFile("uploading.bin", blocking, data.length, context.network, context.crypto,
                        () -> false, l -> {});
        blocking.awaitBlocked();
        Assert.assertFalse("upload is still in flight", upload.isDone());

        Assert.assertTrue(context.getByPath(shared).get(60, TimeUnit.SECONDS).isPresent());

        blocking.unblock();
        upload.join();
    }

    /** Browsing and then queueing a second upload whilst a first is in flight must not stall the first.
     */
    @Test
    public void secondUploadDuringFirst() throws Exception {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        TransactionService txns = context.getTransactionService();
        context.getUserRoot().join().mkdir("subdir", network, false, context.mirrorBatId(), crypto).join();
        byte[] existingData = randomData(1024);
        context.getByPath(PathUtil.get(username, "subdir")).join().get()
                .uploadOrReplaceFile("existing.bin", AsyncReader.build(existingData), existingData.length,
                        context.network, context.crypto, () -> false, l -> {}).join();

        byte[] data = randomData(2 * Chunk.LEGACY_SIZE);
        BlockingReader blocking = new BlockingReader(AsyncReader.build(data), Chunk.LEGACY_SIZE);
        CompletableFuture<FileWrapper> first = context.getUserRoot().join()
                .uploadFileJS("big.bin", blocking, 0, data.length, false, context.mirrorBatId(),
                        network, crypto, l -> {}, txns, f -> Futures.of(true));
        blocking.awaitBlocked();
        Assert.assertFalse("first upload is still in flight", first.isDone());

        // browse to a sub dir and view a file in it
        FileWrapper subdir = context.getByPath(PathUtil.get(username, "subdir")).join().get();
        FileWrapper existing = context.getByPath(PathUtil.get(username, "subdir", "existing.bin")).join().get();
        Assert.assertArrayEquals(existingData, Serialize.readFully(existing.getInputStream(network, crypto, x -> {})
                .join(), existingData.length).join());

        // then start a second upload, which must queue behind the first
        byte[] secondData = randomData(1024);
        CompletableFuture<FileWrapper> second = subdir.uploadFileJS("second.bin",
                AsyncReader.build(secondData), 0, secondData.length, false, context.mirrorBatId(),
                network, crypto, l -> {}, txns, f -> Futures.of(true));
        Assert.assertFalse("second upload is queued", second.isDone());

        blocking.unblock();
        first.get(180, TimeUnit.SECONDS);
        second.get(180, TimeUnit.SECONDS);

        Assert.assertEquals(data.length, context.getByPath(PathUtil.get(username, "big.bin")).join().get().getSize());
        Assert.assertEquals(secondData.length, context.getByPath(PathUtil.get(username, "subdir", "second.bin"))
                .join().get().getSize());
    }

    /** Reads interleaved with an actively progressing upload, as happens in the browser.
     */
    @Test
    public void readsInterleavedWithUpload() throws Exception {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        TransactionService txns = context.getTransactionService();
        context.getUserRoot().join().mkdir("subdir", network, false, context.mirrorBatId(), crypto).join();
        byte[] existingData = randomData(1024);
        context.getByPath(PathUtil.get(username, "subdir")).join().get()
                .uploadOrReplaceFile("existing.bin", AsyncReader.build(existingData), existingData.length,
                        context.network, context.crypto, () -> false, l -> {}).join();

        byte[] data = randomData(4 * Chunk.LEGACY_SIZE);
        // held mid flight until we've done some reads, else a fast machine finishes the upload first
        BlockingReader blocking = new BlockingReader(AsyncReader.build(data), Chunk.LEGACY_SIZE);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CompletableFuture<Boolean> firstDone = new CompletableFuture<>();
        pool.submit(() -> {
            try {
                context.getUserRoot().join().uploadFileJS("big.bin", blocking, 0, data.length,
                        false, context.mirrorBatId(), network, crypto, l -> {}, txns, f -> Futures.of(true)).join();
                firstDone.complete(true);
            } catch (Throwable t) {
                firstDone.completeExceptionally(t);
            }
        });

        int reads = 0;
        boolean startedSecond = false;
        CompletableFuture<Boolean> secondDone = new CompletableFuture<>();
        long deadline = System.currentTimeMillis() + 240_000;
        while (! firstDone.isDone() && System.currentTimeMillis() < deadline) {
            FileWrapper home = context.getByPath(PathUtil.get(username)).join().get();
            home.getChildren(crypto.hasher, network).join();
            home.getLatest(network).join();
            FileWrapper subdir = context.getByPath(PathUtil.get(username, "subdir")).join().get();
            subdir.getChildren(crypto.hasher, network).join();
            FileWrapper existing = context.getByPath(PathUtil.get(username, "subdir", "existing.bin")).join().get();
            Serialize.readFully(existing.getInputStream(network, crypto, x -> {}).join(), existingData.length).join();
            reads++;
            if (reads == 5)
                blocking.unblock();
            if (reads == 3 && ! startedSecond) {
                startedSecond = true;
                byte[] secondData = randomData(1024);
                pool.submit(() -> {
                    try {
                        subdir.uploadFileJS("second.bin", AsyncReader.build(secondData), 0, secondData.length,
                                false, context.mirrorBatId(), network, crypto, l -> {}, txns, f -> Futures.of(true)).join();
                        secondDone.complete(true);
                    } catch (Throwable t) {
                        secondDone.completeExceptionally(t);
                    }
                });
            }
        }
        pool.shutdown();
        Assert.assertTrue("did some reads during the upload", reads > 2);
        firstDone.get(120, TimeUnit.SECONDS);
        secondDone.get(120, TimeUnit.SECONDS);
        Assert.assertEquals(data.length, context.getByPath(PathUtil.get(username, "big.bin")).join().get().getSize());
    }

    /** An upload waits for the replace/resume callbacks whilst holding the writer's lock, so a prompt
     *  the user never answers parks the upload with no network activity and no error.
     */
    @Test
    public void uploadParkedOnReplacePrompt() throws Exception {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        TransactionService txns = context.getTransactionService();
        FileWrapper home = context.getUserRoot().join();
        byte[] original = randomData(1024);
        home.uploadOrReplaceFile("collides.bin", AsyncReader.build(original), original.length,
                context.network, context.crypto, () -> false, l -> {}).join();

        // a prompt the user never answers
        CompletableFuture<Boolean> neverAnswered = new CompletableFuture<>();
        CompletableFuture<Boolean> prompted = new CompletableFuture<>();
        byte[] replacement = randomData(2048);
        FileWrapper.FileUploadProperties file = new FileWrapper.FileUploadProperties("collides.bin",
                () -> AsyncReader.build(replacement), 0, replacement.length, Optional.empty(), Optional.empty(),
                false, false, l -> {});
        CompletableFuture<FileWrapper> upload = context.getUserRoot().join()
                .uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(Collections.emptyList(),
                                Collections.singletonList(file))), context.mirrorBatId(), network, crypto, txns,
                        f -> Futures.of(false),
                        name -> {
                            prompted.complete(true);
                            return neverAnswered;
                        }, () -> true);
        prompted.get(60, TimeUnit.SECONDS);

        // reads still work, exactly as reported from the UI
        Assert.assertEquals(original.length, context.getByPath(PathUtil.get(username, "collides.bin"))
                .join().get().getSize());
        context.getUserRoot().join().getChildren(crypto.hasher, network).join();

        // but any write for that writer is stuck behind the unanswered prompt
        CompletableFuture<FileWrapper> queuedWrite = context.getUserRoot().join()
                .mkdir("newdir", network, false, context.mirrorBatId(), crypto);
        Thread.sleep(2000);
        Assert.assertFalse("upload is parked on the prompt", upload.isDone());
        Assert.assertFalse("later writes are stuck behind it", queuedWrite.isDone());

        neverAnswered.complete(true);
        upload.get(120, TimeUnit.SECONDS);
        queuedWrite.get(120, TimeUnit.SECONDS);
    }

    /** Pauses a read once a threshold of bytes has been read, so an upload can be held mid flight.
     */
    private static class BlockingReader implements AsyncReader {
        private final AsyncReader source;
        private final long blockAfter;
        private final CompletableFuture<Boolean> blocked = new CompletableFuture<>();
        private final CompletableFuture<Boolean> unblocked = new CompletableFuture<>();
        private long totalRead = 0;

        public BlockingReader(AsyncReader source, long blockAfter) {
            this.source = source;
            this.blockAfter = blockAfter;
        }

        public void awaitBlocked() {
            blocked.join();
        }

        public void unblock() {
            unblocked.complete(true);
        }

        @Override
        public CompletableFuture<Integer> readIntoArray(byte[] res, int offset, int length) {
            totalRead += length;
            if (totalRead > blockAfter) {
                blocked.complete(true);
                return unblocked.thenCompose(x -> source.readIntoArray(res, offset, length));
            }
            return source.readIntoArray(res, offset, length);
        }

        @Override
        public CompletableFuture<AsyncReader> seekJS(int high32, int low32) {
            return source.seekJS(high32, low32).thenApply(x -> this);
        }

        @Override
        public CompletableFuture<AsyncReader> reset() {
            return source.reset().thenApply(x -> this);
        }

        @Override
        public void close() {
            source.close();
        }
    }

    @Test
    public void changePassword() throws Exception {
        String username = generateUsername();
        String password = "password";
        UserContext userContext = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        Pair<PublicKeyHash, PublicBoxingKey> keyPairs = userContext.getPublicKeys(username).join().get();
        PublicBoxingKey initialBoxer = keyPairs.right;
        PublicKeyHash initialIdentity = keyPairs.left;
        String salt = UserContext.getLoginSalt(username, network.clear()).join();
        String newPassword = "newPassword";
        UserContext updated = userContext.changePassword(password, newPassword, UserTests::noMfa).join();
        UserValidity.checkUserValidity(network, username);
        Assert.assertNotEquals("a password change gives a new salt", salt, UserContext.getLoginSalt(username, network.clear()).join());

        Pair<PublicKeyHash, PublicBoxingKey> updatedPairs = updated.getPublicKeys(username).join().get();
        PublicBoxingKey newBoxer = updatedPairs.right;
        PublicKeyHash newIdentity = updatedPairs.left;
        Assert.assertTrue(newBoxer.equals(initialBoxer));
        Assert.assertTrue(newIdentity.equals(initialIdentity));
        UserContext changedPassword = PeergosNetworkUtils.ensureSignedUp(username, newPassword, network, crypto);

        // change it again
        String password3 = "pass3";
        changedPassword.changePassword(newPassword, password3, UserTests::noMfa).get();
        UserValidity.checkUserValidity(network, username);
        PeergosNetworkUtils.ensureSignedUp(username, password3, network, crypto);
    }

    @Test
    public void legacyLogin() throws Exception {
        String username = generateUsername();
        String password = "password";
        UserContext userContext = UserContext.signUpGeneral(username, password, "", Optional.empty(), id -> {},
                Optional.empty(), LocalDate.now().plusMonths(2),
                network, crypto, SecretGenerationAlgorithm.getLegacy(crypto.random), x -> {}).join();
        SecretGenerationAlgorithm originalAlg = WriterData.fromCbor(UserContext.getWriterDataCbor(network, username).join().right).generationAlgorithm.get();
        Assert.assertTrue("legacy accounts generate boxer", originalAlg.generateBoxerAndIdentity());
        Pair<PublicKeyHash, PublicBoxingKey> keyPairs = userContext.getPublicKeys(username).join().get();
        PublicBoxingKey initialBoxer = keyPairs.right;
        PublicKeyHash initialIdentity = keyPairs.left;
        WriterData initialWd = WriterData.getWriterData(initialIdentity, initialIdentity, network.mutable, network.dhtClient).join().props.get();
        Assert.assertTrue(initialWd.staticData.isPresent());

        List<String> progress = new ArrayList<>();
        UserContext login = UserContext.signIn(username, password, UserTests::noMfa, false, false, network, crypto, progress::add).join();
        WriterData afterPqUpgrade = WriterData.getWriterData(login.signer.publicKeyHash, login.signer.publicKeyHash, network.mutable, network.dhtClient).join().props.get();
        Pair<PublicKeyHash, PublicBoxingKey> pqKeys = login.getPublicKeys(username).join().get();
        Assert.assertTrue(afterPqUpgrade.staticData.isPresent());
        Assert.assertTrue(pqKeys.right instanceof HybridCurve25519MLKEMPublicKey);
        Assert.assertTrue(login.isPostQuantum());

        String newPassword = "newPassword";
        login.changePassword(password, newPassword, UserTests::noMfa).get();
        UserValidity.checkUserValidity(network, username);

        List<String> progress2 = new ArrayList<>();
        UserContext changedPassword = UserContext.signIn(username, newPassword, UserTests::noMfa, false, false, network, crypto, progress2::add).join();
        Pair<PublicKeyHash, PublicBoxingKey> newKeyPairs = changedPassword.getPublicKeys(username).join().get();
        PublicBoxingKey newBoxer = newKeyPairs.right;
        PublicKeyHash newIdentity = newKeyPairs.left;
        Assert.assertTrue(! newBoxer.equals(initialBoxer));
        Assert.assertTrue(newBoxer.equals(pqKeys.right));
        Assert.assertTrue(! newIdentity.equals(initialIdentity));

        SecretGenerationAlgorithm alg = WriterData.fromCbor(UserContext.getWriterDataCbor(network, username).join().right).generationAlgorithm.get();
        Assert.assertTrue("password change upgrades legacy accounts", ! alg.generateBoxerAndIdentity());
        WriterData finalWd = WriterData.getWriterData(newIdentity, newIdentity, network.mutable, network.dhtClient).join().props.get();
        Assert.assertTrue(finalWd.staticData.isEmpty());

        UserContext pq = UserContext.signIn(username, newPassword, UserTests::noMfa, network, crypto).join();
        PublicBoxingKey pqBoxer = pq.getPublicKeys(username).join().get().right;
        Assert.assertTrue(pqBoxer instanceof HybridCurve25519MLKEMPublicKey);
        Assert.assertTrue(pqBoxer.equals(pqKeys.right));
    }

    @Test
    public void legacyToPQ() throws Exception {
        String username = generateUsername();
        String password = "password";
        List<String> progress = new ArrayList<>();
        UserContext userContext = UserContext.signUpGeneral(username, password, "", Optional.empty(), id -> {},
                Optional.empty(), LocalDate.now().plusMonths(2),
                network, crypto, SecretGenerationAlgorithm.getLegacy(crypto.random), progress::add).join();
        SecretGenerationAlgorithm originalAlg = WriterData.fromCbor(UserContext.getWriterDataCbor(network, username).join().right).generationAlgorithm.get();
        Assert.assertTrue("legacy accounts generate boxer", originalAlg.generateBoxerAndIdentity());
        Pair<PublicKeyHash, PublicBoxingKey> keyPairs = userContext.getPublicKeys(username).join().get();
        PublicBoxingKey initialBoxer = keyPairs.right;
        PublicKeyHash initialIdentity = keyPairs.left;
        WriterData initialWd = WriterData.getWriterData(initialIdentity, initialIdentity, network.mutable, network.dhtClient).join().props.get();
        Assert.assertTrue(initialWd.staticData.isPresent());
        Assert.assertTrue(initialBoxer instanceof Curve25519PublicKey);

        String newPassword = "newPassword";
        userContext.changePassword(password, newPassword, UserTests::noMfa).get();
        UserValidity.checkUserValidity(network, username);

        List<String> progress2 = new ArrayList<>();
        // changing password also upgrade to PQ
        UserContext changedPassword = UserContext.signIn(username, newPassword, UserTests::noMfa, false, false, network, crypto, progress2::add).join();
        Pair<PublicKeyHash, PublicBoxingKey> newKeyPairs = changedPassword.getPublicKeys(username).join().get();
        PublicBoxingKey newBoxer = newKeyPairs.right;
        PublicKeyHash newIdentity = newKeyPairs.left;
        Assert.assertTrue(! newBoxer.equals(initialBoxer));
        Assert.assertTrue(! newIdentity.equals(initialIdentity));

        SecretGenerationAlgorithm alg = WriterData.fromCbor(UserContext.getWriterDataCbor(network, username).join().right).generationAlgorithm.get();
        Assert.assertTrue("password change upgrades legacy accounts", ! alg.generateBoxerAndIdentity());
        WriterData finalWd = WriterData.getWriterData(newIdentity, newIdentity, network.mutable, network.dhtClient).join().props.get();
        Assert.assertTrue(finalWd.staticData.isEmpty());

        UserContext pq = UserContext.signIn(username, newPassword, UserTests::noMfa, network, crypto).join();
        PublicBoxingKey pqBoxer = pq.getPublicKeys(username).join().get().right;
        Assert.assertTrue(pqBoxer instanceof HybridCurve25519MLKEMPublicKey);
        Assert.assertTrue(pqBoxer.equals(newKeyPairs.right));

        // change password again
        String newerPassword = "greentrees";
        UserContext secondPassChange = pq.changePassword(newPassword, newerPassword, UserTests::noMfa).join();
        UserContext relogin = UserContext.signIn(username, newerPassword, UserTests::noMfa, network, crypto).join();
        PublicBoxingKey finalPqBoxer = relogin.getPublicKeys(username).join().get().right;
        Assert.assertTrue(finalPqBoxer.equals(pqBoxer));
    }

    @Test
    public void changePasswordFAIL() throws Exception {
        String username = generateUsername();
        String password = "password";
        UserContext userContext = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        String newPassword = "passwordtest";
        UserContext newContext = userContext.changePassword(password, newPassword, UserTests::noMfa).get();

        try {
            UserContext oldContext = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        } catch (Exception e) {
            if (! e.getMessage().contains("Incorrect username or password") && ! e.getMessage().contains("Incorrect+username+or+password"))
                throw e;
        }
    }

    @Test
    public void changeLoginAlgorithm() throws Exception {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        SecretGenerationAlgorithm algo = context.getKeyGenAlgorithm().get();
        ScryptGenerator newAlgo = new ScryptGenerator(19, 8, 1, 64, algo.getExtraSalt());
        context.changePassword(password, password, algo, newAlgo, LocalDate.now().plusMonths(2), UserTests::noMfa).get();
        PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
    }

    @Test
    public void maliciousPointerClone() throws Throwable {
        String a = generateUsername();
        String b = generateUsername();
        String password = "password";
        UserContext aContext = PeergosNetworkUtils.ensureSignedUp(a, password, network, crypto);
        UserContext bContext = PeergosNetworkUtils.ensureSignedUp(b, password, network, crypto);

        FileWrapper aRoot = aContext.getUserRoot().join();
        FileWrapper bRoot = bContext.getUserRoot().join();
        MaybeMultihash target = network.mutable.getPointerTarget(aContext.signer.publicKeyHash, aRoot.writer(), network.dhtClient).join().updated;
        MaybeMultihash current = network.mutable.getPointerTarget(bContext.signer.publicKeyHash, bRoot.writer(), network.dhtClient).join().updated;
        PointerUpdate cas = new PointerUpdate(current, target, Optional.of(1000L));
        byte[] rootBlock = network.dhtClient.getRaw(aContext.signer.publicKeyHash, (Cid) target.get(), Optional.empty()).join().get();
        Cid root2 = ((BufferedStorage)network.dhtClient).target().put(bContext.signer.publicKeyHash, bContext.signer.publicKeyHash,
                bContext.signer.secret.signMessage(crypto.hasher.sha256(rootBlock).join(), SigningDomain.BLOCK).join(), rootBlock, TransactionId.build("hey")).join();
        Assert.assertFalse(network.mutable.setPointer(bContext.signer.publicKeyHash, bRoot.writer(),
                bRoot.signingPair().secret.signMessage(cas.serialize(), SigningDomain.POINTER).join()).join());
        MaybeMultihash updated = network.mutable.getPointerTarget(bContext.signer.publicKeyHash, bRoot.writer(), network.dhtClient).join().updated;
        Assert.assertTrue("Malicious pointer update failed", updated.equals(current));
    }

    @Test
    public void downloadSmallFile() throws Exception {
        String username = generateUsername();
        String password = "test";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "somedata.txt";
        Path filePath = PathUtil.get(username, filename);
        byte[] data = new byte[3];
        userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length, context.network,
                context.crypto, () -> false, l -> {}).get();
        checkFileContents(data, context.getByPath(filePath).join().get(), context);
        FileWrapper file = context.getByPath(filePath).join().get();
        FileProperties props = file.getFileProperties();
        List<Boolean> progressUpdate = new ArrayList<>();
        file.getInputStream(context.network, context.crypto, props.sizeHigh(), props.sizeLow(), read -> {
            progressUpdate.add(true);
        }).join();
        assertTrue(progressUpdate.size() == 1 && progressUpdate.get(0));
    }
    @Test
    public void concurrentFileModificationFailure() throws Exception {
        String username = generateUsername();
        String password = "test";
        NetworkAccess network = this.network.clear();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "somedata.txt";
        Path filePath = PathUtil.get(username, filename);
        // write empty file
        byte[] data = new byte[120*1024];
        userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length, context.network,
                context.crypto, () -> false, l -> {}).get();
        checkFileContents(data, context.getByPath(filePath).join().get(), context);

        FileWrapper fileV1 = context.getByPath(filePath).join().get();
        FileWrapper fileV2 = context.getByPath(filePath).join().get();
        byte[] section1 = "11111111".getBytes();
        PublicKeyHash owner = fileV2.owner();
        SigningPrivateKeyAndPublicHash writer = fileV2.signingPair();
        network.synchronizer.applyComplexUpdate(owner, writer,
                (v, c) -> fileV2.overwriteSection(v, c, AsyncReader.build(section1),
                        1024, 1024 + section1.length, Optional.empty(), network, crypto, x -> {})).join();
        byte[] data1 = Arrays.copyOfRange(data, 0, data.length);
        System.arraycopy(section1, 0, data1, 1024, section1.length);
        checkFileContents(data1, context.getByPath(filePath).join().get(), context);
        byte[] section2 = "22222222".getBytes();
        try {
            network.synchronizer.applyComplexUpdate(owner, writer,
                    (v, c) -> fileV1.overwriteSection(v, c, AsyncReader.build(section2),
                            1024, 1024 + section2.length, Optional.empty(), network, crypto, x -> {})).join();
            throw new RuntimeException("Concurrentmodification should have failed!");
        } catch (CompletionException c) {
            if (!(c.getCause() instanceof CasException))
                throw new RuntimeException("Failure!");
        }
    }

    @Test
    public void writeReadVariations() throws Exception {
        String username = generateUsername();
        String password = "test";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "somedata.txt";
        // write empty file
        byte[] data = new byte[0];
        userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length, context.network,
                context.crypto, () -> false, l -> {}).get();
        checkFileContents(data, context.getUserRoot().get().getDescendentByPath(filename, crypto.hasher, context.network).get().get(), context);

        // write small 1 chunk file
        byte[] data2 = "This is a small amount of data".getBytes();
        FileWrapper updatedRoot = uploadFileSection(context.getUserRoot().get(), filename, new AsyncReader.ArrayBacked(data2), 0, data2.length, context.network,
                context.crypto, l -> {}).get();
        checkFileContents(data2, updatedRoot.getDescendentByPath(filename, crypto.hasher, context.network).get().get(), context);

        // check multiple read calls  in one chunk
        checkFileContentsChunked(data2, updatedRoot.getDescendentByPath(filename, crypto.hasher, context.network).get().get(), context, 3);
        // check file size
        // assertTrue("File size", data2.length == userRoot.getDescendentByPath(filename,context.network).get().get().getFileProperties().size);


        // check multiple read calls in multiple chunks
        int bigLength = Chunk.LEGACY_SIZE * 3;
        byte[] bigData = new byte[bigLength];
        random.nextBytes(bigData);
        FileWrapper updatedRoot2 = uploadFileSection(updatedRoot, filename, new AsyncReader.ArrayBacked(bigData), 0, bigData.length, context.network,
                context.crypto, l -> {}).get();
        checkFileContentsChunked(bigData,
                updatedRoot2.getDescendentByPath(filename, crypto.hasher, context.network).get().get(),
                context,
                5);
        assertTrue("File size", bigData.length == context.getByPath(username + "/" + filename).get().get().getFileProperties().size);

        // extend file within existing chunk
        byte[] data3 = new byte[128 * 1024];
        new Random().nextBytes(data3);
        String otherName = "other"+filename;
        FileWrapper updatedRoot3 = uploadFileSection(updatedRoot2, otherName, new AsyncReader.ArrayBacked(data3), 0, data3.length, context.network,
                context.crypto, l -> {}).get();
        assertTrue("File size", data3.length == context.getByPath(username + "/" + otherName).get().get().getFileProperties().size);
        checkFileContents(data3, updatedRoot3.getDescendentByPath(otherName, crypto.hasher, context.network).get().get(), context);

        // insert data in the middle
        byte[] data4 = "some data to insert somewhere".getBytes();
        int startIndex = 100 * 1024;
        FileWrapper updatedRoot4 = uploadFileSection(updatedRoot3, otherName, new AsyncReader.ArrayBacked(data4), startIndex, startIndex + data4.length,
                context.network, context.crypto, l -> {}).get();
        System.arraycopy(data4, 0, data3, startIndex, data4.length);
        checkFileContents(data3, updatedRoot4.getDescendentByPath(otherName, crypto.hasher, context.network).get().get(), context);

        //rename
        String newname = "newname.txt";
        FileWrapper updatedRoot5 = updatedRoot4.getDescendentByPath(otherName, crypto.hasher, context.network).join().get()
                .rename(newname, updatedRoot4, PathUtil.get(username, otherName), context).join();
        checkFileContents(data3, updatedRoot5.getDescendentByPath(newname, crypto.hasher, context.network).join().get(), context);
        // check from the root as well
        checkFileContents(data3, context.getByPath(username + "/" + newname).get().get(), context);
        // check from a fresh log in too
        UserContext context2 = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        Optional<FileWrapper> renamed = context2.getByPath(username + "/" + newname).get();
        checkFileContents(data3, renamed.get(), context);
    }

    @Test
    public void bulkUpload() throws Exception {
        String username = generateUsername();
        String password = "test";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        List<Integer> fileSizes = List.of(1024, 4096, 8192, 1024*1024, 6*1024*1024, 15*1024*1024);
        List<Integer> countForSize = List.of(10, 5, 4, 2, 1, 1);

        Map<List<String>, byte[]> subtree = new HashMap<>();

        String subdir = randomString();
        String subsubdir = randomString();
        for (int i=0; i < countForSize.size(); i++) {
            for (int j=0; j < countForSize.get(i); j++) {
                byte[] data = new byte[fileSizes.get(i)];
                random.nextBytes(data);
                subtree.put(Arrays.asList(randomString()), data);
                subtree.put(Arrays.asList(subdir, randomString()), data);
                subtree.put(Arrays.asList(subdir, subsubdir, randomString()), data);
            }
        }

        Stream<FileWrapper.FolderUploadProperties> byFolder = subtree.entrySet()
                .stream()
                .collect(Collectors.groupingBy(e -> e.getKey().subList(0, e.getKey().size() - 1)))
                .entrySet()
                .stream()
                .map(e -> new FileWrapper.FolderUploadProperties(e.getKey(),
                        e.getValue()
                                .stream()
                                .map(f -> new FileWrapper.FileUploadProperties(f.getKey().get(f.getKey().size() - 1),
                                        () -> AsyncReader.build(f.getValue()), 0, f.getValue().length, Optional.empty(), Optional.empty(), false, false, x -> {}))
                                .collect(Collectors.toList())));

        int priorChildren = userRoot.getChildren(crypto.hasher, network).join().size();

        userRoot.uploadSubtree(byFolder, Optional.empty(), network, crypto, context.getTransactionService(), f -> Futures.of(false), f -> Futures.of(true), () -> true).join();

        userRoot = context.getUserRoot().join();
        int postChildren = userRoot.getChildren(crypto.hasher, network).join().size();
        Assert.assertTrue("uploaded dir present", postChildren > priorChildren);
        for (Map.Entry<List<String>, byte[]> e : subtree.entrySet()) {
            String path = e.getKey().stream().collect(Collectors.joining("/"));
            Optional<FileWrapper> fileOpt = userRoot.getDescendentByPath(path, crypto.hasher, context.network).join();
            Assert.assertTrue(path + "is present", fileOpt.isPresent());
            FileWrapper file = fileOpt.get();
            checkFileContentsChunked(e.getValue(), file, context, 5);
        }
    }

    @Test
    public void resumeFailedUploads() {
        String username = generateUsername();
        String password = "terriblepassword";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);

        String filename = "somefile";
        int size = 50 * 1024 * 1024;
        byte[] data = new byte[size];
        random.nextBytes(data);
        AsyncReader thrower = new ThrowingStream(data, size / 2);
        FileWrapper txnDir = context.getByPath(Paths.get(username, UserContext.TRANSACTIONS_DIR_NAME)).join().get();
        TransactionService txns = new NonClosingTransactionService(network, crypto, txnDir);
        String subdir = "dir";
        try {
            FileWrapper.FileUploadProperties fileUpload = new FileWrapper.FileUploadProperties(filename, () -> thrower, 0, size, Optional.empty(), Optional.empty(), false, false, x -> {
            });
            FileWrapper.FolderUploadProperties dirUploads = new FileWrapper.FolderUploadProperties(Arrays.asList(subdir), Arrays.asList(fileUpload));
            context.getUserRoot().join().uploadSubtree(Stream.of(dirUploads), context.mirrorBatId(), network, crypto, txns, f -> Futures.of(false), f -> Futures.of(true), () -> true).join();
        } catch (Exception e) {
        }
        FileWrapper home = context.getUserRoot().join();
        Set<Transaction> open = context.getTransactionService().getOpenTransactions(home.version).join();
        Assert.assertTrue(open.size() > 0);
        // what it stored counts as free space for the same file in the same place, and for nothing else
        String path = "/" + username + "/" + subdir + "/" + filename;
        long stored = context.getStoredOfInterruptedUploads(new String[] {path}, new double[] {size}).join();
        Assert.assertTrue("stored " + stored, stored > 0 && stored <= size / 2);
        Assert.assertEquals(0L, (long) context.getStoredOfInterruptedUploads(new String[] {path}, new double[] {size + 1}).join());
        Assert.assertEquals(0L, (long) context.getStoredOfInterruptedUploads(new String[] {path + "2"}, new double[] {size}).join());
        // Now try again, with confirmation from the user to resume upload
        FileWrapper parent = context.getByPath(Paths.get(username, subdir)).join().get();
        parent.uploadFileJS(filename, AsyncReader.build(data), 0, size, false, context.mirrorBatId(),
                network, crypto, x -> {}, context.getTransactionService(), f -> Futures.of(true)).join();
        checkFileContents(data, context.getByPath(Paths.get(username, subdir, filename)).join().get(), context);
        Assert.assertEquals(0L, (long) context.getStoredOfInterruptedUploads(new String[] {path}, new double[] {size}).join());
    }

    @Test
    public void replaceFileBulkUpload() {
        String username = generateUsername();
        String password = "terriblepassword";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);

        String filename = "somefile.txt";
        int size = 1000;
        byte[] data = new byte[size];
        random.nextBytes(data);
        AsyncReader reader = new AsyncReader.ArrayBacked(data);
        FileWrapper txnDir = context.getByPath(Paths.get(username, UserContext.TRANSACTIONS_DIR_NAME)).join().get();
        TransactionService txns = new NonClosingTransactionService(network, crypto, txnDir);
        String subdir = "dir";
        long[] monitorVal = new long[1];
        ProgressConsumer<Long> monitor = val -> {
            monitorVal[0] = val;
        };
        try {
            FileWrapper.FileUploadProperties fileUpload = new FileWrapper.FileUploadProperties(filename, () -> reader, 0, size, Optional.empty(), Optional.empty(), false, false, monitor);
            FileWrapper.FolderUploadProperties dirUploads = new FileWrapper.FolderUploadProperties(Arrays.asList(subdir), Arrays.asList(fileUpload));
            context.getUserRoot().join().uploadSubtree(Stream.of(dirUploads), context.mirrorBatId(), network, crypto, txns, f -> Futures.of(false), f -> Futures.of(true), () -> true).join();
        } catch (Exception e) {
        }
        long[] monitorUploadJSVal = new long[1];
        ProgressConsumer<Long> monitorUploadJS = val -> {
            monitorUploadJSVal[0] = val;
        };
        FileWrapper parent = context.getByPath(Paths.get(username, subdir)).join().get();
        parent.uploadFileJS(filename, AsyncReader.build(data), 0, size, true, context.mirrorBatId(), network, crypto, monitorUploadJS, txns, f -> Futures.of(true)).join();
        Assert.assertTrue("monitorJS", monitorUploadJSVal[0] == monitorVal[0]);

        random.nextBytes(data);
        AsyncReader reader2 = new AsyncReader.ArrayBacked(data);
        FileWrapper txnDir2 = context.getByPath(Paths.get(username, UserContext.TRANSACTIONS_DIR_NAME)).join().get();
        TransactionService txns2 = new NonClosingTransactionService(network, crypto, txnDir2);
        long[] monitor2Val = new long[1];
        ProgressConsumer<Long> monitor2 = val -> {
            monitor2Val[0] = val;
        };
        try {
            FileWrapper.FileUploadProperties fileUpload = new FileWrapper.FileUploadProperties(filename, () -> reader2, 0, size, Optional.empty(), Optional.empty(), false, true, monitor2);
            FileWrapper.FolderUploadProperties dirUploads = new FileWrapper.FolderUploadProperties(Arrays.asList(subdir), Arrays.asList(fileUpload));
            context.getUserRoot().join().uploadSubtree(Stream.of(dirUploads), context.mirrorBatId(), network, crypto, txns2, f -> Futures.of(false), f -> Futures.of(true), () -> true).join();
        } catch (Exception e) {
        }
        Assert.assertTrue("bulkMonitor", monitor2Val[0] == monitorVal[0]);
    }

    @Test
    public void declinedResumeFreesWhatTheUploadStored() throws Exception {
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "terriblepassword", network, crypto);
        long usedBefore = context.getSpaceUsage(false).join();

        String filename = "somefile";
        int size = 50 * 1024 * 1024;
        byte[] data = new byte[size];
        random.nextBytes(data);
        String subdir = "dir";
        try {
            FileWrapper.FileUploadProperties fileUpload = new FileWrapper.FileUploadProperties(filename, () -> new ThrowingStream(data, size / 2), 0, size, Optional.empty(), Optional.empty(), false, false, x -> {});
            FileWrapper.FolderUploadProperties dirUploads = new FileWrapper.FolderUploadProperties(Arrays.asList(subdir), Arrays.asList(fileUpload));
            context.getUserRoot().join().uploadSubtree(Stream.of(dirUploads), context.mirrorBatId(), context.network, crypto, context.getTransactionService(), f -> Futures.of(false), f -> Futures.of(true), () -> true).join();
        } catch (Exception e) {
        }
        long stored = usageWhen(context, u -> u - usedBefore >= Chunk.DEFAULT_SIZE) - usedBefore;
        Assert.assertTrue("the failed upload stored a chunk at least, so this tests something: " + stored, stored >= Chunk.DEFAULT_SIZE);
        Assert.assertFalse(context.getTransactionService().getOpenTransactions(context.getUserRoot().join().version).join().isEmpty());

        // the file has changed since, so the upload starts again rather than resuming
        byte[] changed = new byte[size];
        random.nextBytes(changed);
        FileWrapper parent = context.getByPath(PathUtil.get(username, subdir)).join().get();
        parent.uploadFileJS(filename, AsyncReader.build(changed), 0, size, false, context.mirrorBatId(),
                context.network, crypto, x -> {}, context.getTransactionService(), f -> Futures.of(false)).join();
        checkFileContents(changed, context.getByPath(PathUtil.get(username, subdir, filename)).join().get(), context);

        long grew = usageWhen(context, u -> u - usedBefore >= size && u - usedBefore < size + Chunk.DEFAULT_SIZE) - usedBefore;
        Assert.assertTrue("the new file counts in the space used, " + grew, grew >= size);
        Assert.assertTrue("what the declined upload stored is freed, but the space used grew by " + grew, grew < size + Chunk.DEFAULT_SIZE);
    }

    /** The space used once it is as expected and stays so for a second, or after 30 s: it is counted from a queue,
     *  and may pass through the expected range on its way elsewhere. */
    private static long usageWhen(UserContext context, java.util.function.LongPredicate expected) throws InterruptedException {
        long last = -1;
        int same = 0;
        for (int i = 0; i < 60 && same < 2; i++) {
            Thread.sleep(500);
            long now = context.getSpaceUsage(false).join();
            same = now == last && expected.test(now) ? same + 1 : 0;
            last = now;
        }
        return last;
    }

    @Test
    public void declinedResumeKeepsLinkedFiles() throws Exception {
        // a file's link can commit while its transaction stays open, as a cross-owner upload's does when its second
        // commit is lost: what that transaction names is then the file's, in its folder or moved to another
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "terriblepassword", network, crypto);
        int size = 12 * 1024 * 1024;
        byte[] replaced = new byte[size], moved = new byte[size], other = new byte[size];
        random.nextBytes(replaced);
        random.nextBytes(moved);
        random.nextBytes(other);
        FileWrapper txnDir = context.getByPath(PathUtil.get(username, UserContext.TRANSACTIONS_DIR_NAME)).join().get();
        TransactionService txns = new NonClosingTransactionService(network, crypto, txnDir);
        List<FileWrapper.FileUploadProperties> files = Arrays.asList(
                new FileWrapper.FileUploadProperties("replaced", () -> AsyncReader.build(replaced), 0, size, Optional.empty(), Optional.empty(), false, false, x -> {}),
                new FileWrapper.FileUploadProperties("moved", () -> AsyncReader.build(moved), 0, size, Optional.empty(), Optional.empty(), false, false, x -> {}));
        context.getUserRoot().join().uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(Arrays.asList("dir"), files)),
                context.mirrorBatId(), context.network, crypto, txns, f -> Futures.of(false), f -> Futures.of(true), () -> true).join();
        FileWrapper dest = context.getUserRoot().join().mkdir("dest", network, false, context.mirrorBatId(), crypto).join()
                .getChild("dest", crypto.hasher, network).join().get();
        context.getByPath(PathUtil.get(username, "dir", "moved")).join().get()
                .moveTo(dest, context.getByPath(PathUtil.get(username, "dir")).join().get(), PathUtil.get(username, "dir", "moved"), context, () -> Futures.of(true)).join();

        // a replacement that fails part way, and a new file under the moved one's name, both declining to resume
        try {
            context.getByPath(PathUtil.get(username, "dir")).join().get().uploadFileJS("replaced", new ThrowingStream(other, size / 2), 0, size, true,
                    context.mirrorBatId(), context.network, crypto, x -> {}, context.getTransactionService(), f -> Futures.of(false)).join();
            Assert.fail();
        } catch (Exception e) {
        }
        context.getByPath(PathUtil.get(username, "dir")).join().get().uploadFileJS("moved", AsyncReader.build(other), 0, size, false,
                context.mirrorBatId(), context.network, crypto, x -> {}, context.getTransactionService(), f -> Futures.of(false)).join();
        checkFileContents(replaced, context.getByPath(PathUtil.get(username, "dir", "replaced")).join().get(), context);
        checkFileContents(other, context.getByPath(PathUtil.get(username, "dir", "moved")).join().get(), context);
        checkFileContents(moved, context.getByPath(PathUtil.get(username, "dest", "moved")).join().get(), context);
    }

    @Test
    public void cleanupKeepsLinkedFiles() throws Exception {
        // cleaning up failed uploads keeps a file whose transaction stayed open: in its folder, moved to another, or in
        // its folder renamed; and still frees what failed uploads stored, in a folder still there or in one since deleted
        // whose name a new folder or a file now has
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "terriblepassword", network, crypto);
        int size = 12 * 1024 * 1024;
        byte[] kept = new byte[size], moved = new byte[size], renamed = new byte[size];
        random.nextBytes(kept);
        random.nextBytes(moved);
        random.nextBytes(renamed);
        FileWrapper txnDir = context.getByPath(PathUtil.get(username, UserContext.TRANSACTIONS_DIR_NAME)).join().get();
        TransactionService txns = new NonClosingTransactionService(network, crypto, txnDir);
        List<FileWrapper.FileUploadProperties> files = Arrays.asList(
                new FileWrapper.FileUploadProperties("kept", () -> AsyncReader.build(kept), 0, size, Optional.empty(), Optional.empty(), false, false, x -> {}),
                new FileWrapper.FileUploadProperties("moved", () -> AsyncReader.build(moved), 0, size, Optional.empty(), Optional.empty(), false, false, x -> {}));
        context.getUserRoot().join().uploadSubtree(Stream.of(
                new FileWrapper.FolderUploadProperties(Arrays.asList("dir"), files),
                new FileWrapper.FolderUploadProperties(Arrays.asList("olddir"), Arrays.asList(
                        new FileWrapper.FileUploadProperties("renamed", () -> AsyncReader.build(renamed), 0, size, Optional.empty(), Optional.empty(), false, false, x -> {})))),
                context.mirrorBatId(), context.network, crypto, txns, f -> Futures.of(false), f -> Futures.of(true), () -> true).join();
        FileWrapper dest = context.getUserRoot().join().mkdir("dest", network, false, context.mirrorBatId(), crypto).join()
                .getChild("dest", crypto.hasher, network).join().get();
        context.getByPath(PathUtil.get(username, "dir", "moved")).join().get()
                .moveTo(dest, context.getByPath(PathUtil.get(username, "dir")).join().get(), PathUtil.get(username, "dir", "moved"), context, () -> Futures.of(true)).join();
        context.getByPath(PathUtil.get(username, "olddir")).join().get()
                .rename("newdir", context.getUserRoot().join(), PathUtil.get(username, "olddir"), context).join();

        // uploads cut off past the 20 MiB a commit waits for, which is what the clean-up is for
        int failedSize = 50 * 1024 * 1024;
        byte[] failed = new byte[failedSize];
        random.nextBytes(failed);
        for (String folder : Arrays.asList("dir", "recreated", "tofile")) {
            if (! folder.equals("dir"))
                context.getUserRoot().join().mkdir(folder, network, false, context.mirrorBatId(), crypto).join();
            try {
                context.getByPath(PathUtil.get(username, folder)).join().get().uploadFileJS("failed", new ThrowingStream(failed, failedSize / 2), 0, failedSize, false,
                        context.mirrorBatId(), context.network, crypto, x -> {}, context.getTransactionService(), f -> Futures.of(false)).join();
                Assert.fail();
            } catch (CompletionException expected) {}
        }
        for (String folder : Arrays.asList("recreated", "tofile"))
            context.getByPath(PathUtil.get(username, folder)).join().get()
                    .remove(context.getUserRoot().join(), PathUtil.get(username, folder), context).join();
        context.getUserRoot().join().mkdir("recreated", network, false, context.mirrorBatId(), crypto).join();
        context.getUserRoot().join().uploadFileJS("tofile", AsyncReader.build(new byte[10]), 0, 10, false,
                context.mirrorBatId(), context.network, crypto, x -> {}, context.getTransactionService(), f -> Futures.of(false)).join();
        Set<Transaction> open = context.getTransactionService().getOpenTransactions(context.getUserRoot().join().getUpdated(network).join().version).join();
        Assert.assertEquals(6, open.size());
        List<FileUploadTransaction> cutOff = open.stream()
                .map(t -> (FileUploadTransaction) t)
                .filter(t -> t.targetFilename().equals("failed"))
                .collect(Collectors.toList());
        Assert.assertEquals(3, cutOff.size());

        context.cleanPartialUploads().join();
        Snapshot after = context.getUserRoot().join().getUpdated(network).join().version;
        Assert.assertTrue(context.getTransactionService().getOpenTransactions(after).join().isEmpty());
        checkFileContents(kept, context.getByPath(PathUtil.get(username, "dir", "kept")).join().get(), context);
        checkFileContents(moved, context.getByPath(PathUtil.get(username, "dest", "moved")).join().get(), context);
        checkFileContents(renamed, context.getByPath(PathUtil.get(username, "newdir", "renamed")).join().get(), context);
        for (FileUploadTransaction t : cutOff)
            Assert.assertFalse("the upload cut off in " + t.folderPath() + " is freed",
                    network.retrieveMetadata(t.writeCap(), after).join().isPresent());
    }

    @Test
    public void appendToFile() {
        String username = generateUsername();
        String password = "test";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().join();
        FileWrapper userRootCopy = context.getUserRoot().join();

        String filename = "file1.txt";
        String contents = "Hello ";
        byte[] data = contents.getBytes();
        userRootCopy = userRoot.uploadFileJS(filename, new AsyncReader.ArrayBacked(data), 0,data.length, false,
                userRoot.mirrorBatId(), network, crypto, l -> {}, context.getTransactionService(), f -> Futures.of(false)).join();
        checkFileContents(data, context.getUserRoot().join().getDescendentByPath(filename, crypto.hasher, context.network).join().get(), context);

        contents = "World!";
        data = contents.getBytes();
        userRootCopy = userRootCopy.appendFileJS(filename, new AsyncReader.ArrayBacked(data), 0,data.length, network, crypto, l -> {}).join();
        checkFileContents("Hello World!".getBytes(), context.getUserRoot().join().getDescendentByPath(filename, crypto.hasher, context.network).join().get(), context);

    }

    @Test
    public void concurrentUploadSucceeds() {
        String username = generateUsername();
        String password = "test";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().join();
        FileWrapper userRootCopy = context.getUserRoot().join();

        String filename = "file1.bin";
        byte[] data = randomData(6*1024*1024);
        userRoot.uploadFileJS(filename, new AsyncReader.ArrayBacked(data), 0,data.length, false,
                userRoot.mirrorBatId(), network, crypto, l -> {}, context.getTransactionService(), f -> Futures.of(false)).join();
        checkFileContents(data, context.getUserRoot().join().getDescendentByPath(filename, crypto.hasher, context.network).join().get(), context);

        String file2name = "file2.bin";
        byte[] data2 = randomData(6*1024*1024);
        userRootCopy.uploadFileJS(file2name, new AsyncReader.ArrayBacked(data2), 0,data2.length, false,
                userRootCopy.mirrorBatId(), network, crypto, l -> {}, context.getTransactionService(), f -> Futures.of(false)).join();
        checkFileContents(data2, context.getUserRoot().join().getDescendentByPath(file2name, crypto.hasher, context.network).join().get(), context);
    }

    @Test
    public void renameFile() throws Exception {
        String username = generateUsername();
        String password = "test";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "somedata.txt";
        // write empty file
        byte[] data = new byte[0];
        userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length, context.network,
                context.crypto, () -> false, l -> {}).get();
        checkFileContents(data, context.getUserRoot().get().getDescendentByPath(filename, crypto.hasher, context.network).get().get(), context);

        //rename
        String newname = "newname.txt";
        FileWrapper parent = context.getUserRoot().get();
        FileWrapper file = context.getByPath(username + "/" + filename).get().get();

        file.rename(newname, parent, PathUtil.get(username, filename), context).get();

        FileWrapper updatedRoot = context.getUserRoot().get();
        FileWrapper updatedFile = context.getByPath(updatedRoot.getName() + "/" + newname).get().get();
        checkFileContents(data, updatedFile, context);
    }

    /**
     * A link over several items resolves to all of them, at their own paths, with the writability
     * each was given. The link string is the same shape as a single item link - the members live
     * inside the encrypted payload, so nothing about the URL says how many there are.
     */
    @Test
    public void newLinkAfterDeletingOneAndUploading() throws Exception {
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "test", network, crypto);
        for (String dir : Arrays.asList("a", "b"))
            context.getUserRoot().join().mkdir(dir, context.network, false, context.mirrorBatId(), crypto).join();
        String a = username + "/a", b = username + "/b";
        byte[] data = "data".getBytes();
        LinkProperties link = context.createSecretLink(Arrays.asList(a, b), Collections.emptyList(),
                Optional.empty(), Optional.empty(), "", false).join();
        context.deleteSecretLinkFrom(link.label, Arrays.asList(a, b)).join();
        uploadFileSection(context.getByPath(a).join().get(), "later.txt", new AsyncReader.ArrayBacked(data),
                0, data.length, context.network, context.crypto, l -> {}).get();
        context.createSecretLink(Arrays.asList(a, b), Collections.emptyList(),
                Optional.empty(), Optional.empty(), "", false).join();
    }

    @Test
    public void multiItemSecretLink() throws Exception {
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "test", network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();
        userRoot.mkdir("one", context.network, false, context.mirrorBatId(), crypto).join();
        context.getUserRoot().join().mkdir("two", context.network, false, context.mirrorBatId(), crypto).join();
        context.getUserRoot().join().mkdir("three", context.network, false, context.mirrorBatId(), crypto).join();

        List<String> paths = Arrays.asList(username + "/one", username + "/two", username + "/three");
        LinkProperties link = context.createSecretLink(paths, Collections.singletonList(username + "/two"),
                Optional.empty(), Optional.empty(), "", false).join();

        Assert.assertEquals("every member is recorded", 3, link.members.size());
        Assert.assertTrue("writable if any member is", link.isLinkWritable);
        Assert.assertEquals(Arrays.asList(false, true, false),
                link.members.stream().map(m -> m.writable).collect(Collectors.toList()));

        UserContext fromLink = UserContext.fromSecretLinkV2(link.toLinkString(context.signer.publicKeyHash),
                () -> Futures.of(""), network.clear(), crypto).join();
        for (String path : paths)
            Assert.assertTrue(path + " resolves through the link", fromLink.getByPath(path).join().isPresent());
        Assert.assertFalse(fromLink.getByPath(username + "/one").join().get().isWritable());
        Assert.assertTrue("exactly the writable member is writable",
                fromLink.getByPath(username + "/two").join().get().isWritable());
        Assert.assertFalse(fromLink.getByPath(username + "/three").join().get().isWritable());
    }

    /**
     * Renaming an item that is in a link. The capability is unaffected, so the link keeps working;
     * what must also survive is the owner's ability to edit the link afterwards, which re-resolves
     * every member by path.
     */
    @Test
    public void renamingAMemberKeepsTheLinkEditable() throws Exception {
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "test", network, crypto);
        for (String name : Arrays.asList("one", "two", "three"))
            context.getUserRoot().join().mkdir(name, context.network, false, context.mirrorBatId(), crypto).join();

        LinkProperties link = context.createSecretLink(
                Arrays.asList(username + "/one", username + "/two"), Collections.emptyList(),
                Optional.empty(), Optional.empty(), "", false).join();
        String linkString = link.toLinkString(context.signer.publicKeyHash);

        context.getByPath(username + "/two").join().get()
                .rename("renamed", context.getUserRoot().join(), PathUtil.get(username, "two"), context).join();

        // the payload holds capabilities, so the link still resolves the renamed item
        UserContext fromLink = UserContext.fromSecretLinkV2(linkString, () -> Futures.of(""), network.clear(), crypto).join();
        Assert.assertTrue(fromLink.getByPath(username + "/renamed").join().isPresent());

        // and reading the members reports where it is now, not where it was
        UserContext owner = PeergosNetworkUtils.ensureSignedUp(username, "test", network, crypto);
        List<LinkMember> members = owner.getSecretLinkMembers(link).join();
        Assert.assertEquals(Arrays.asList("/" + username + "/one", "/" + username + "/renamed"),
                members.stream().map(m -> m.path).collect(Collectors.toList()));

        // so an edit built on that succeeds, where one built on the recorded path used to throw
        List<String> current = members.stream().map(m -> m.path).collect(Collectors.toList());
        List<String> grownPaths = new ArrayList<>(current);
        grownPaths.add(username + "/three");
        LinkProperties grown = owner.setSecretLinkMembers(grownPaths, Collections.emptyList(), link).join();
        Assert.assertEquals(3, grown.members.size());
        Assert.assertEquals("the link string is unchanged by all of this",
                linkString, grown.toLinkString(context.signer.publicKeyHash));
    }

    /** A link to a single file must land where it always did: on the file's parent. */
    @Test
    public void aSingleFileLinkLandsOnItsParent() throws Exception {
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "test", network, crypto);
        context.getUserRoot().join().mkdir("holder", context.network, false, context.mirrorBatId(), crypto).join();
        byte[] data = "hello".getBytes();
        context.getByPath(username + "/holder").join().get()
                .uploadOrReplaceFile("note.txt", AsyncReader.build(data), data.length,
                        context.network, crypto, () -> false, l -> {}).join();

        LinkProperties link = context.createSecretLink(username + "/holder/note.txt", false,
                Optional.empty(), Optional.empty(), "", false).join();
        UserContext fromLink = UserContext.fromSecretLinkV2(link.toLinkString(context.signer.publicKeyHash),
                () -> Futures.of(""), network.clear(), crypto).join();
        Assert.assertEquals("/" + username + "/holder", fromLink.getEntryPath().join());
    }

    /**
     * A recipient lands on the first item in the link, which is the owner's order and not the
     * alphabetical one a directory listing would give. So this names its members backwards.
     */
    @Test
    public void aMultiItemLinkLandsOnItsFirstMember() throws Exception {
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "test", network, crypto);
        context.getUserRoot().join().mkdir("zeta", context.network, false, context.mirrorBatId(), crypto).join();
        context.getUserRoot().join().mkdir("alpha", context.network, false, context.mirrorBatId(), crypto).join();

        LinkProperties link = context.createSecretLink(
                Arrays.asList(username + "/zeta", username + "/alpha"), Collections.emptyList(),
                Optional.empty(), Optional.empty(), "", false).join();

        UserContext fromLink = UserContext.fromSecretLinkV2(link.toLinkString(context.signer.publicKeyHash),
                () -> Futures.of(""), network.clear(), crypto).join();
        Assert.assertEquals("lands on the first member, not the first alphabetically",
                "/" + username + "/zeta", fromLink.getEntryPath().join());
        Assert.assertTrue("and the other member is still reachable",
                fromLink.getByPath(username + "/alpha").join().isPresent());

        // and reordering the members moves where it lands, without the link changing
        context.setSecretLinkMembers(Arrays.asList(username + "/alpha", username + "/zeta"),
                Collections.emptyList(), link).join();
        UserContext reordered = UserContext.fromSecretLinkV2(link.toLinkString(context.signer.publicKeyHash),
                () -> Futures.of(""), network.clear(), crypto).join();
        Assert.assertEquals("/" + username + "/alpha", reordered.getEntryPath().join());
    }

    /**
     * The point of the feature: a link handed out once can grow afterwards, and the string does
     * not change. That is also the hazard - whoever holds it gets the new items with no further
     * action by the sender - so pin it rather than leave it implied.
     */
    @Test
    public void addingAnItemKeepsTheSameLinkString() throws Exception {
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "test", network, crypto);
        context.getUserRoot().join().mkdir("first", context.network, false, context.mirrorBatId(), crypto).join();
        context.getUserRoot().join().mkdir("second", context.network, false, context.mirrorBatId(), crypto).join();

        LinkProperties link = context.createSecretLink(username + "/first", false, Optional.empty(),
                Optional.empty(), "", false).join();
        String before = link.toLinkString(context.signer.publicKeyHash);
        Assert.assertEquals(1, link.members.size());

        LinkProperties grown = context.setSecretLinkMembers(
                Arrays.asList(username + "/first", username + "/second"), Collections.emptyList(), link).join();
        Assert.assertEquals("the same url, now with more in it",
                before, grown.toLinkString(context.signer.publicKeyHash));
        Assert.assertEquals(2, grown.members.size());

        UserContext fromLink = UserContext.fromSecretLinkV2(before, () -> Futures.of(""), network.clear(), crypto).join();
        Assert.assertTrue(fromLink.getByPath(username + "/first").join().isPresent());
        Assert.assertTrue("the item added after the link was handed out",
                fromLink.getByPath(username + "/second").join().isPresent());
    }

    @Test
    public void movingOneItemKeepsTheLinkEditableFromTheOthers() throws Exception {
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "test", network, crypto);
        for (String dir : Arrays.asList("first", "second", "dest"))
            context.getUserRoot().join().mkdir(dir, context.network, false, context.mirrorBatId(), crypto).join();
        context.createSecretLink(Arrays.asList(username + "/first", username + "/second"), Collections.emptyList(),
                Optional.empty(), Optional.empty(), "", false).join();

        FileWrapper first = context.getByPath(username + "/first").join().get();
        FileWrapper root = context.getUserRoot().join();
        FileWrapper dest = context.getByPath(username + "/dest").join().get();
        first.moveTo(dest, root, PathUtil.get(username, "first"), context, () -> Futures.of(true)).join();

        String moved = username + "/dest/first";
        LinkProperties fromMoved = context.sharedWith(PathUtil.get(moved)).join().links.iterator().next();
        LinkProperties fromOther = context.sharedWith(PathUtil.get(username, "second")).join().links.iterator().next();
        for (LinkProperties recorded : Arrays.asList(fromMoved, fromOther))
            Assert.assertEquals(Set.of(moved, username + "/second"),
                    recorded.members.stream().map(m -> m.path).collect(Collectors.toSet()));

        LinkProperties updated = context.updateSecretLink(username + "/second", fromOther.with("pw", "", Optional.empty(), false)).join();
        Assert.assertEquals(2, updated.members.size());
    }

    /**
     * Removing an item stops new visitors seeing it, and does not take it back from anyone who
     * already opened the link. Capabilities cannot be recalled; that is what revoking is for, and
     * conflating the two in the UI would be the dangerous mistake.
     */
    /** A link carries one owner, so a member belonging to someone else is refused at creation. */
    @Test
    public void aLinkCannotSpanOwners() throws Exception {
        String a = generateUsername(), b = generateUsername();
        UserContext ca = PeergosNetworkUtils.ensureSignedUp(a, "test", network, crypto);
        UserContext cb = PeergosNetworkUtils.ensureSignedUp(b, "test", network, crypto);
        ca.getUserRoot().join().mkdir("mine", ca.network, false, ca.mirrorBatId(), crypto).join();
        cb.getUserRoot().join().mkdir("theirs", cb.network, false, cb.mirrorBatId(), crypto).join();
        PeergosNetworkUtils.friendBetweenGroups(Collections.singletonList(ca), Collections.singletonList(cb));
        cb.shareReadAccessWith(PathUtil.get(b, "theirs"), Collections.singleton(a)).join();
        Assert.assertTrue("the other user's folder is readable before we try to link it",
                ca.getByPath(b + "/theirs").join().isPresent());

        try {
            ca.createSecretLink(Arrays.asList(a + "/mine", b + "/theirs"), Collections.emptyList(),
                    Optional.empty(), Optional.empty(), "", false).join();
            Assert.fail("should have refused a member owned by someone else");
        } catch (Exception expected) {
            Assert.assertTrue("the message should say why: " + expected.getMessage(),
                    expected.getMessage().contains("your own files"));
        }
    }

    /** More members than a link may hold is refused before anything is written. */
    @Test
    public void tooManyMembersIsRefused() throws Exception {
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "test", network, crypto);
        context.getUserRoot().join().mkdir("only", context.network, false, context.mirrorBatId(), crypto).join();
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i <= UserContext.MAX_LINK_MEMBERS; i++)
            tooMany.add(username + "/only");
        try {
            context.createSecretLink(tooMany, Collections.emptyList(), Optional.empty(), Optional.empty(), "", false).join();
            Assert.fail("should have refused " + tooMany.size() + " members");
        } catch (Exception expected) {
            Assert.assertTrue(expected.getMessage().contains("at most"));
        }
    }

    @Test
    public void renameWriteSharedDir() throws Exception {
        String username = generateUsername();
        String password = "test";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String dirName = "dir";
        userRoot.mkdir(dirName, context.network, false, context.mirrorBatId(), crypto).join();

        // share write access
        LinkProperties link = context.createSecretLink(username + "/" + dirName, true, Optional.empty(), Optional.empty(), "", false).join();

        //rename
        String newname = "dir2";
        FileWrapper parent = context.getUserRoot().get();
        FileWrapper file = context.getByPath(username + "/" + dirName).join().get();

        file.rename(newname, parent, PathUtil.get(username, dirName), context).get();

        FileWrapper updatedRoot = context.getUserRoot().get();
        FileWrapper updatedDir = context.getByPath(updatedRoot.getName() + "/" + newname).get().get();
        FileProperties linkProps = updatedDir.getLinkPointer().getProperties();
        Assert.assertTrue(linkProps.isLink);
        PublicKeyHash linkWriter = updatedDir.getLinkPointer().capability.writer;
        PublicKeyHash rootWriter = parent.writer();
        Assert.assertEquals(linkWriter, rootWriter);
        PublicKeyHash dirWriter = updatedDir.getPointer().capability.writer;
        Assert.assertNotEquals(dirWriter, rootWriter);
        SecretLink thelink = SecretLink.fromLink(link.toLinkString(file.owner()));
        AbsoluteCapability linkCap = network.getSecretLink(thelink)
                .thenCompose(retrieved -> retrieved.decryptFromPassword(thelink.labelString(), link.linkPassword, crypto))
                .join().get(0);
        Assert.assertEquals(linkCap.writer, rootWriter);

        UserContext fromLink = UserContext.fromSecretLinkV2(link.toLinkString(file.owner()), () -> Futures.of(""), network.clear(), crypto).join();
        String entryPath = fromLink.getEntryPath().join();
        assertEquals(entryPath, "/" + username + "/" + newname);
        Optional<FileWrapper> oldPathFromLink = fromLink.getByPath(username + "/" + dirName).join();
        Optional<FileWrapper> dirFromLink = fromLink.getByPath(username + "/" + newname).join();
        Assert.assertTrue(oldPathFromLink.isEmpty());
        Assert.assertTrue(dirFromLink.isPresent());
        assertTrue(dirFromLink.get().isWritable());

        FileProperties dirFromLinkProps = dirFromLink.get().getLinkPointer().getProperties();
        assertEquals(dirFromLinkProps.name, newname);
        FileProperties props = dirFromLink.get().getPointer().getProperties();
        assertEquals(props.name, newname);
    }

    @Test
    public void fileModifiedDateShouldChangeAfterOverwrite() throws Exception {
        String username = generateUsername();
        String password = "test";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "somedata.txt";
        byte[] data = randomData(1024);
        userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length, context.network,
                context.crypto, () -> false, l -> {}).get();

        userRoot = context.getUserRoot().get();

        userRoot.getChild(filename, context.crypto.hasher, context.network).thenCompose(file -> {
            FileWrapper existingFile = file.get();
            LocalDateTime modified = existingFile.getFileProperties().modified;
            byte[] bytes = randomData(1024 * 2);
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ie) {
                ie.printStackTrace();
            }
            return file.get().overwriteFile(AsyncReader.build(bytes), bytes.length, context.network, context.crypto,
                    x -> {})
                    .thenApply(updatedFile -> {
                        LocalDateTime newTimestamp = updatedFile.getFileProperties().modified;
                        Assert.assertTrue("modified date", ! newTimestamp.equals(modified));
                        return updatedFile;
                    });
        }).join();
    }

    @Test
    public void directoryEncryptionKey() throws Exception {
        // ensure that a directory's child links are encrypted with the base key, not the parent key
        String username = generateUsername();
        String password = "test";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String dirname = "somedir";
        userRoot.mkdir(dirname, network, false, userRoot.mirrorBatId(), crypto).join();

        FileWrapper dir = context.getByPath("/" + username + "/" + dirname).get().get();
        RetrievedCapability pointer = dir.getPointer();
        SymmetricKey baseKey = pointer.capability.rBaseKey;
        SymmetricKey parentKey = dir.getParentKey();
        Assert.assertTrue("parent key different from base key", ! parentKey.equals(baseKey));
        pointer.fileAccess.getDirectChildren(pointer.capability, dir.version, network).join();
    }

    @Test
    public void fileEncryptionKey() throws Exception {
        // ensure that a directory's child links are encrypted with the base key, not the parent key
        String username = generateUsername();
        String password = "test";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "somedir";
        byte[] data = new byte[200*1024];
        userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length, context.network,
                context.crypto, () -> false, l -> {}).join();

        FileWrapper file = context.getByPath("/" + username + "/" + filename).join().get();
        RetrievedCapability pointer = file.getPointer();
        SymmetricKey baseKey = pointer.capability.rBaseKey;
        SymmetricKey dataKey = pointer.fileAccess.getDataKey(baseKey);
        Assert.assertTrue("data key different from base key", ! dataKey.equals(baseKey));
        pointer.fileAccess.getLinkedData(file.owner(), dataKey, c -> ((CborObject.CborByteArray)c).value, crypto.hasher, network, x -> {}).join();
    }

    @Test
    public void concurrentWritesToDir() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);

        // write empty file
        int concurrency = 8;
        int fileSize = 1024;
        ForkJoinPool pool = new ForkJoinPool(concurrency);
        Set<CompletableFuture<Boolean>> futs = IntStream.range(0, concurrency)
                .mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                    byte[] data = randomData(fileSize);
                    String filename = i + ".bin";
                    FileWrapper userRoot = context.getUserRoot().join();
                    FileWrapper result = userRoot.uploadOrReplaceFile(filename,
                            new AsyncReader.ArrayBacked(data),
                            data.length, context.network, context.crypto, () -> false, l -> {}).join();
                    Optional<FileWrapper> childOpt = result.getChild(filename, crypto.hasher, network).join();
                    checkFileContents(data, childOpt.get(), context);
                    LOG.info("Finished a file");
                    return true;
                }, pool)).collect(Collectors.toSet());

        boolean success = Futures.combineAll(futs).get().stream().reduce(true, (a, b) -> a && b);

        Set<FileWrapper> files = context.getUserRoot().get().getChildren(crypto.hasher, context.network).get();
        Set<String> names = files.stream().filter(f -> ! f.getFileProperties().isHidden).map(f -> f.getName()).collect(Collectors.toSet());
        Set<String> expectedNames = IntStream.range(0, concurrency).mapToObj(i -> i + ".bin").collect(Collectors.toSet());
        Assert.assertTrue("All children present and accounted for: " + names, names.equals(expectedNames));
    }

    @Test
    public void concurrentMkdirs() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);

        // write empty file
        int concurrency = 8;
        int fileSize = 1024;
        ForkJoinPool pool = new ForkJoinPool(concurrency);
        Set<CompletableFuture<Boolean>> futs = IntStream.range(0, concurrency)
                .mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                    byte[] data = randomData(fileSize);
                    String filename = "folder" + i;
                        FileWrapper userRoot = context.getUserRoot().join();
                        FileWrapper result = userRoot.uploadOrReplaceFile(filename,
                                new AsyncReader.ArrayBacked(data), data.length, context.network, context.crypto, () -> false, l -> {}).join();
                        return true;
                }, pool)).collect(Collectors.toSet());

        boolean success = Futures.combineAll(futs).get().stream().reduce(true, (a, b) -> a && b);

        Set<FileWrapper> files = context.getUserRoot().get().getChildren(crypto.hasher, context.network).get();
        Set<String> names = files.stream().filter(f -> ! f.getFileProperties().isHidden).map(f -> f.getName()).collect(Collectors.toSet());
        Set<String> expectedNames = IntStream.range(0, concurrency).mapToObj(i -> "folder" + i).collect(Collectors.toSet());
        Assert.assertTrue("All children present and accounted for: " + names, names.equals(expectedNames));
    }

    @Test
    public void concurrentWritesToFile() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);

        // write a n chunk file, then concurrently modify each of the chunks
        int concurrency = 2;
        int CHUNK_SIZE = 5 * 1024 * 1024;
        int fileSize = concurrency * CHUNK_SIZE;
        String filename = "afile.bin";
        FileWrapper userRoot = context.getUserRoot().get();
        FileWrapper newRoot = userRoot.uploadOrReplaceFile(filename,
                new AsyncReader.ArrayBacked(randomData(fileSize)),
                fileSize, context.network, context.crypto, () -> false, l -> {}).get();

        List<byte[]> sections = Collections.synchronizedList(new ArrayList<>(concurrency));
        for (int i=0; i < concurrency; i++)
            sections.add(null);

        ForkJoinPool pool = new ForkJoinPool(concurrency);
        Set<CompletableFuture<Boolean>> futs = IntStream.range(0, concurrency)
                .mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                    FileWrapper root = context.getUserRoot().join();

                    byte[] data = randomData(CHUNK_SIZE);
                    FileWrapper result = uploadFileSection(root, filename,
                            new AsyncReader.ArrayBacked(data),
                            i * CHUNK_SIZE, (i + 1) * CHUNK_SIZE,
                            context.network, context.crypto, l -> {}).join();
                    Optional<FileWrapper> childOpt = result.getChild(filename, crypto.hasher, network).join();
                    sections.set(i, data);
                    return true;
                }, pool)).collect(Collectors.toSet());

        boolean success = Futures.combineAll(futs).get().stream().reduce(true, (a, b) -> a && b);

        FileWrapper file = context.getByPath("/" + username + "/" + filename).get().get();
        byte[] all = new byte[concurrency * CHUNK_SIZE];
        for (int i=0; i < concurrency; i++)
            System.arraycopy(sections.get(i), 0, all, i * CHUNK_SIZE, CHUNK_SIZE);
        checkFileContents(all, file, context);
    }

    @Test
    public void smallFileWrite() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "small.txt";
        byte[] data = "G'day mate".getBytes();
        AtomicLong writeCount = new AtomicLong(0);
        userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length, context.network,
                context.crypto, () -> false, writeCount::addAndGet).get();
        FileWrapper file = context.getByPath(PathUtil.get(username, filename).toString()).get().get();
        String mimeType = file.getFileProperties().mimeType;
        Assert.assertTrue("Incorrect mimetype: " + mimeType, mimeType.equals("text/plain"));
        Assert.assertTrue("No thumbnail", ! file.getFileProperties().thumbnail.isPresent());
        Assert.assertTrue("Completed progress monitor", writeCount.get() == data.length + FileWrapper.THUMBNAIL_PROGRESS_OFFSET);
        AbsoluteCapability cap = file.getPointer().capability;
        CryptreeNode fileAccess = file.getPointer().fileAccess;
        RelativeCapability toParent = fileAccess.getParentCapability(fileAccess.getParentKey(cap.rBaseKey)).get();
        Assert.assertTrue("parent link shouldn't include write access",
                ! toParent.wBaseKeyLink.isPresent());
        Assert.assertTrue("parent link shouldn't include public write key",
                ! toParent.writer.isPresent());

        FileWrapper home = context.getByPath(PathUtil.get(username).toString()).get().get();
        RetrievedCapability homePointer = home.getPointer();
        List<NamedRelativeCapability> children = homePointer.fileAccess.getDirectChildren(homePointer.capability, home.version, network).get();
        for (NamedRelativeCapability child : children) {
            Assert.assertTrue("child pointer is minimal",
                    ! child.cap.writer.isPresent() && child.cap.wBaseKeyLink.isPresent());
        }
    }

    static class ThrowingStream implements AsyncReader {
        private final byte[] data;
        private int index = 0;
        private final int throwAtIndex;

        public ThrowingStream(byte[] data, int throwAtIndex) {
            this.data = data;
            this.throwAtIndex = throwAtIndex;
        }

        @Override
        public CompletableFuture<AsyncReader> seekJS(int high32, int low32) {
            if (high32 != 0)
                throw new IllegalArgumentException("Cannot have arrays larger than 4GiB!");
            if (index + low32 > throwAtIndex)
                throw new RuntimeException("Simulated IO Error");
            index += low32;
            return CompletableFuture.completedFuture(this);
        }

        @Override
        public CompletableFuture<Integer> readIntoArray(byte[] res, int offset, int length) {
            if (index + length > throwAtIndex)
                throw new RuntimeException("Simulated IO Error");
            System.arraycopy(data, index, res, offset, length);
            index += length;
            return CompletableFuture.completedFuture(length);
        }

        @Override
        public CompletableFuture<AsyncReader> reset() {
            index = 0;
            return CompletableFuture.completedFuture(this);
        }

        @Override
        public void close() {}
    }

    @Test
    public void mp3ThatGoesBeforeItsCoverIsRead() throws Exception {
        UserContext context = PeergosNetworkUtils.ensureSignedUp(generateUsername(), "test01", network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();
        byte[] data = new byte[1024 * 1024];
        System.arraycopy("ID3".getBytes(), 0, data, 0, 3);
        // read whole once to be stored, and then again for its cover
        AsyncReader goesOnceRead = new AsyncReader.ArrayBacked(data) {
            private int wholeReads = 0;

            @Override
            public CompletableFuture<Integer> readIntoArray(byte[] res, int offset, int length) {
                return length == data.length && wholeReads++ > 0 ?
                        Futures.errored(new IOException("The file has gone")) :
                        super.readIntoArray(res, offset, length);
            }
        };
        userRoot.uploadFileJS("song.mp3", goesOnceRead, 0, data.length, false, userRoot.mirrorBatId(), context.network,
                context.crypto, l -> {}, context.getTransactionService(), f -> Futures.of(false)).get(30, TimeUnit.SECONDS);
        FileWrapper song = context.getByPath(PathUtil.get(context.username, "song.mp3")).get().get();
        Assert.assertEquals("audio/mpeg", song.getFileProperties().mimeType);
        checkFileContents(data, song, context);
    }

    @Test
    public void repeatFailedUpload() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "small.txt";
        byte[] data = new byte[2*5*1024*1024];
        ThrowingStream throwingReader = new ThrowingStream(data, 5 * 1024 * 1024);

        TransactionService transactions = context.getTransactionService();
        try {
            userRoot.uploadFileJS(filename, throwingReader, 0, data.length, false,
                    userRoot.mirrorBatId(), context.network, context.crypto, l -> {}, transactions, f -> Futures.of(false)).join();
        } catch (Exception e) {}

        userRoot.uploadFileJS(filename, AsyncReader.build(data), 0, data.length, false,
                userRoot.mirrorBatId(), context.network, context.crypto, l -> {}, transactions, f -> Futures.of(true)).join();
    }

    @Test
    public void javaThumbnail() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "small.png";
        byte[] data = Files.readAllBytes(PathUtil.get("assets", "logo.png"));
        userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length, context.network,
                context.crypto, () -> false, l -> {}).get();
        FileWrapper file = context.getByPath(PathUtil.get(username, filename).toString()).get().get();
        String thumbnail = file.getBase64Thumbnail();
        Assert.assertTrue("Has thumbnail", thumbnail.length() > 0);

        data = Files.readAllBytes(PathUtil.get("assets", "logos", "peergos-logo.png"));
        userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length, context.network,
                context.crypto, () -> false, l -> {}).get();
        file = context.getByPath(PathUtil.get(username, filename).toString()).get().get();
        boolean res = file.calculateAndUpdateThumbnail(context.network, context.crypto).join();
        Assert.assertTrue("Has updated Thumbnail", res);
        file = context.getByPath(PathUtil.get(username, filename).toString()).get().get();
        String thumbnailAfter = file.getBase64Thumbnail();
        Assert.assertTrue("Thumbnail NOT changed", !thumbnail.equals(thumbnailAfter));
    }

    @Test
    public void copyFileWithThumbnail() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        FileWrapper userRoot = context.getUserRoot().join();
        Path home = PathUtil.get(username);

        String filename = "logo.png";
        byte[] data = Files.readAllBytes(PathUtil.get("assets", filename));

        FileWrapper updatedUserRoot = userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data),
                data.length, context.network, crypto, () -> false, x -> {}).join();
        // copy the file
        String foldername = "afolder";
        updatedUserRoot.mkdir(foldername, context.network, false, userRoot.mirrorBatId(), crypto).join();
        FileWrapper subfolder = context.getByPath(home.resolve(foldername)).join().get();
        FileWrapper original = context.getByPath(home.resolve(filename)).join().get();
        Boolean res = original.copyTo(subfolder, context).join();
        Assert.assertTrue("Copied", res);
        FileWrapper copy = context.getByPath(home.resolve(foldername).resolve(filename)).join().get();
        String thumbnail = copy.getBase64Thumbnail();
        Assert.assertTrue("Has thumbnail", thumbnail.length() > 0);
        checkFileContents(data, copy, context);
    }

    @Ignore // until we figure out how to manage javafx in tests
    @Test
    public void javaVideoThumbnail() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "trailer.mp4";
        byte[] data = Files.readAllBytes(PathUtil.get("assets", filename));
        userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length, context.network,
                context.crypto, () -> false, l -> {}).get();
        FileWrapper file = context.getByPath(PathUtil.get(username, filename).toString()).get().get();
        String thumbnail = file.getBase64Thumbnail();
        Assert.assertTrue("Has thumbnail", thumbnail.length() > 0);
    }

    @Test
    public void legacyFileModification() throws Exception {
        // test that a legacy file without BATs can be modified and extended, and all new fragments have BATs
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        PublicKeyHash owner = context.signer.publicKeyHash;
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "mediumfile.bin";
        byte[] data = new byte[4*1024*1024];
        random.nextBytes(data);
        FileWrapper userRoot2 = userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length,
                context.network, context.crypto, () -> false, l -> {}, crypto.random.randomBytes(32), Optional.empty(), Optional.empty()).get();

        // Remove BATs from cryptree node and fragments in file
        FileWrapper file = context.getByPath(PathUtil.get(username, filename)).join().get();
        CborObject.CborMap cbor = (CborObject.CborMap) file.getPointer().fileAccess.toCbor();
        // add blocks without bat prefix
        List<Multihash> rawBlockLinks = cbor.links();
        List<BatWithId> bats = (List<BatWithId>)((CborObject.CborList)((CborObject.CborMap)cbor.get("d")).get("bats")).value;
        List<Multihash> newFragmentCids = IntStream.range(0, rawBlockLinks.size()).mapToObj(i -> {
            Cid original = (Cid) rawBlockLinks.get(i);
            BatWithId bat = bats.get(i);
            byte[] originalBlock = context.network.dhtClient.getRaw(owner, original, Optional.of(bat)).join().get();
            byte[] newBlock = Bat.removeRawBlockBatPrefix(originalBlock);
            return context.network.uploadFragments(Arrays.asList(new Fragment(newBlock)), userRoot.owner(),
                    userRoot.signingPair(), x -> {}, TransactionId.build("tid")).join().get(0);
        }).collect(Collectors.toList());

        Map<String, Cborable> modified = new LinkedHashMap<>();
        cbor.applyToAll(modified::put);
        CborObject.CborMap d = (CborObject.CborMap) modified.get("d");
        d.put("bats", new CborObject.CborList(Collections.emptyList()));
        d.put("f", new CborObject.CborList(newFragmentCids
                .stream()
                .map(CborObject.CborMerkleLink::new)
                .collect(Collectors.toList())));
        modified.put("d", d);
        modified.remove("bats");
        CborObject.CborMap noBats = CborObject.CborMap.build(modified);
        CommittedWriterData cwd = WriterData.getWriterData(owner, file.writer(), network.mutable, network.dhtClient).join();
        WriterData wd = cwd.props.get();
        SigningPrivateKeyAndPublicHash signingPair = file.signingPair();
        Cid cryptreeCid = network.dhtClient.put(owner, signingPair, noBats.serialize(), crypto.hasher,
                TransactionId.build("hey")).join();
        byte[] mapKey = file.readOnlyPointer().getMapKey();

        // also update child pointer in parent
        FileWrapper root = context.getUserRoot().join();
        FileWrapper cFile = file;
        network.synchronizer.applyComplexUpdate(owner, signingPair,
                (s, c) -> {
                    WriterData newWd = network.tree.put(wd, owner, signingPair, mapKey,
                            cFile.getPointer().fileAccess.committedHash(), cryptreeCid, TransactionId.build("hey")).join();
                    return c.commit(owner, signingPair, newWd, cwd, TransactionId.build("123"));
                }).join();
        WritableAbsoluteCapability cap = cFile.writableFilePointer();
        WritableAbsoluteCapability batlessCap = cap.withMapKey(cFile.readOnlyPointer().getMapKey(), Optional.empty());
        network.synchronizer.applyComplexUpdate(owner, signingPair,
                (s, c) -> root.getPointer().fileAccess.updateChildLink(s, c, root.writableFilePointer(), root.signingPair(),
                        cap, new NamedAbsoluteCapability(filename, batlessCap, Optional.empty(), Optional.empty(), Optional.empty()), network, crypto.random, crypto.hasher)).join();

        // check there are no BATs for this file
        UserContext newContext = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        file = newContext.getByPath(PathUtil.get(username, filename)).join().get();
        Assert.assertTrue(file.writableFilePointer().bat.isEmpty());

        // Check fragments are retrievable without a BAT
        Multihash originalFragmentWithoutBatPrefix = file.getPointer().fileAccess.toCbor().links().get(0);
        CompletableFuture<Optional<byte[]>> originalRaw = network.clear().dhtClient.getRaw(owner, (Cid) originalFragmentWithoutBatPrefix, Optional.empty());
        Assert.assertTrue(originalRaw.join().isPresent());

        //overwrite with 2 chunk file
        byte[] threeChunkData = new byte[11*1024*1024];
        random.nextBytes(threeChunkData);
        FileWrapper userRoot3 = uploadFileSection(userRoot2, filename, new AsyncReader.ArrayBacked(threeChunkData), 0,
                threeChunkData.length, newContext.network, newContext.crypto, l -> {}).join();
        FileWrapper updatedFile = newContext.getByPath(PathUtil.get(username, filename)).join().get();
        checkFileContents(threeChunkData, updatedFile, newContext);
        assertTrue("10MiB file size", threeChunkData.length == updatedFile.getFileProperties().size);

        WritableAbsoluteCapability newcap = updatedFile.writableFilePointer();
        Assert.assertTrue(newcap.bat.isEmpty());
        // check later chunks don't have BATs
        Pair<byte[], Optional<Bat>> nextChunkRel = updatedFile.getPointer().fileAccess.getNextChunkLocation(updatedFile.getKey(),
                updatedFile.getFileProperties().streamSecret, newcap.getMapKey(), Optional.empty(), crypto.hasher).join();
        Assert.assertTrue(nextChunkRel.right.isEmpty());
        NetworkAccess cleared = network.clear();
        CommittedWriterData uwd = WriterData.getWriterData(owner, updatedFile.writer(), network.mutable, network.dhtClient).join();
        Optional<CryptreeNode> secondChunk = cleared.getMetadata(uwd, newcap.withMapKey(nextChunkRel.left, Optional.empty())).join();
        Assert.assertTrue(secondChunk.isPresent());
        // now the third chunk
        Pair<byte[], Optional<Bat>> thirdChunkRel = secondChunk.get().getNextChunkLocation(updatedFile.getKey(),
                updatedFile.getFileProperties().streamSecret, newcap.getMapKey(), Optional.empty(), crypto.hasher).join();
        Assert.assertTrue(thirdChunkRel.right.isEmpty());
        Optional<CryptreeNode> thirdChunk = cleared.getMetadata(uwd, newcap.withMapKey(thirdChunkRel.left, Optional.empty())).join();
        Assert.assertTrue(thirdChunk.isPresent());

        // check cryptree node can still be retrieved without a BAT
        Assert.assertTrue(network.clear().getFile(updatedFile.version, newcap, Optional.of(updatedFile.signingPair()), username).join().isPresent());

        // check retrieval of fragments fail without bat
        Multihash fragment = updatedFile.getPointer().fileAccess.toCbor().links().get(0);
        Optional<byte[]> raw = network.clear().dhtClient.getRaw(owner, (Cid) fragment, Optional.empty()).exceptionally(e -> Optional.empty()).join();
        Assert.assertTrue(raw.isEmpty());
    }

    @Test
    public void mediumFileWrite() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "mediumfile.bin";
        byte[] data = new byte[0];
        FileWrapper userRoot2 = userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length,
                context.network, context.crypto, () -> false, l -> {}).get();

        //overwrite with 2 chunk file
        byte[] data5 = new byte[10*1024*1024];
        random.nextBytes(data5);
        FileWrapper userRoot3 = uploadFileSection(userRoot2, filename, new AsyncReader.ArrayBacked(data5), 0, data5.length, context.network,
                context.crypto, l -> {}).join();
        checkFileContents(data5, userRoot3.getDescendentByPath(filename, crypto.hasher, context.network).get().get(), context);
        assertTrue("10MiB file size", data5.length == userRoot3.getDescendentByPath(filename,
                crypto.hasher, context.network).get().get().getFileProperties().size);

        // insert data in the middle of second chunk
        LOG.info("\n***** Mid 2nd chunk write test");
        byte[] dataInsert = "some data to insert somewhere else".getBytes();
        int start = 5*1024*1024 + 4*1024;
        FileWrapper userRoot4 = uploadFileSection(userRoot3, filename, new AsyncReader.ArrayBacked(dataInsert), start, start + dataInsert.length,
                context.network, context.crypto, l -> {}).get();
        System.arraycopy(dataInsert, 0, data5, start, dataInsert.length);
        FileWrapper file = userRoot4.getDescendentByPath(filename, crypto.hasher, context.network).get().get();
        checkFileContents(data5, file, context);

        // check used space
        long totalSpaceUsed = context.getSpaceUsage(false).get();
        while (totalSpaceUsed < 10*1024*1024) {
            Thread.sleep(1_000);
            totalSpaceUsed = context.getSpaceUsage(false).get();
        }
        Assert.assertTrue("Correct used space", totalSpaceUsed > 10*1024*1024);

        // check second chunk BAT is different from first
        Pair<byte[], Optional<Bat>> nextChunkRel = file.getPointer().fileAccess.getNextChunkLocation(file.getKey(),
                file.getFileProperties().streamSecret, file.writableFilePointer().getMapKey(), file.writableFilePointer().bat, crypto.hasher).join();
        Assert.assertTrue(! nextChunkRel.right.get().equals(file.writableFilePointer().bat.get()));

        // check retrieval of cryptree node or data both fail without bat
        WritableAbsoluteCapability cap = file.writableFilePointer();
        WritableAbsoluteCapability badCap = cap.withMapKey(cap.getMapKey(), Optional.empty());
        NetworkAccess cleared = network.clear();
        CompletableFuture<Optional<FileWrapper>> badFileGet = cleared.getFile(file.version, badCap, Optional.of(file.signingPair()), username);
        Assert.assertTrue(badFileGet.exceptionally(t -> Optional.empty()).join().isEmpty());

        Multihash fragment = file.getPointer().fileAccess.toCbor().links().get(0);
        CompletableFuture<Optional<byte[]>> raw = cleared.dhtClient.getRaw(context.signer.publicKeyHash, (Cid) fragment, Optional.empty());
        Assert.assertTrue(raw.exceptionally(t -> Optional.empty()).join().isEmpty());
    }

    @Test
    public void truncate() {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().join();

        String filename = "mediumfile.bin";
        byte[] data = new byte[15*1024*1024];
        random.nextBytes(data);
        FileWrapper userRoot2 = userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length,
                context.network, context.crypto, () -> false, l -> {}).join();

        FileWrapper original = context.getByPath(PathUtil.get(username, filename)).join().get();
        Pair<byte[], Optional<Bat>> thirdChunkLabel = original.getMapKey(12 * 1024 * 1024, network, crypto).join();

        int truncateLength = 7 * 1024 * 1024;
        FileWrapper truncated = original.truncate(truncateLength, network, crypto).join();
        checkFileContents(Arrays.copyOfRange(data, 0, truncateLength), truncated, context);
        // check we can't get the third chunk any more
        WritableAbsoluteCapability pointer = original.writableFilePointer();
        CommittedWriterData cwd = network.synchronizer.getValue(pointer.owner, pointer.writer).join().get(pointer.writer);
        Optional<CryptreeNode> thirdChunk = network.getMetadata(cwd, pointer.withMapKey(thirdChunkLabel.left, thirdChunkLabel.right)).join();
        Assert.assertTrue("File is truncated", ! thirdChunk.isPresent());
        Assert.assertTrue("File has correct size", truncated.getFileProperties().size == truncateLength);

        // truncate to first chunk
        int truncateLength2 = 1 * 1024 * 1024;
        Pair<byte[], Optional<Bat>> secondChunkLabel = truncated.getMapKey(6 * 1024 * 1024, network, crypto).join();
        FileWrapper truncated2 = truncated.truncate(truncateLength2, network, crypto).join();
        checkFileContents(Arrays.copyOfRange(data, 0, truncateLength2), truncated2, context);
        Assert.assertTrue("File has correct size", truncated2.getFileProperties().size == truncateLength2);
        // check we can't get the second chunk any more
        WritableAbsoluteCapability pointer2 = truncated.writableFilePointer();
        CommittedWriterData cwd2 = network.synchronizer.getValue(pointer2.owner, pointer2.writer).join().get(pointer2.writer);
        Optional<CryptreeNode> secondChunk = network.getMetadata(cwd2, pointer2.withMapKey(secondChunkLabel.left, secondChunkLabel.right)).join();
        Assert.assertTrue("Orphaned chunk is deleted", ! secondChunk.isPresent());

        // truncate within first chunk
        int truncateLength3 = 1024 * 1024 / 2;
        FileWrapper truncated3 = truncated2.truncate(truncateLength3, network, crypto).join();
        checkFileContents(Arrays.copyOfRange(data, 0, truncateLength2), truncated2, context);
        Assert.assertTrue("File has correct size", truncated3.getFileProperties().size == truncateLength3);
    }

    @Test
    public void fileSeek() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "mediumfile.bin";

        int MB = 1024*1024;
        byte[] data = new byte[15 * MB];
        random.nextBytes(data);
        uploadFileSection(userRoot, filename, new AsyncReader.ArrayBacked(data), 0, data.length, context.network,
                context.crypto, l -> {}).join();
        byte[] buf = new byte[2 * MB];

        for (int offset: Arrays.asList(10, 4*MB, 6*MB, 11*MB)) {
            AsyncReader reader = context.getByPath(PathUtil.get(username, filename)).join()
                    .get().getInputStream(network, crypto, x -> { }).join();
            AsyncReader seeked = reader.seek(offset).join();
            seeked.readIntoArray(buf, 0, buf.length).join();
            if (! Arrays.equals(buf, Arrays.copyOfRange(data, offset, offset + buf.length)))
                throw new IllegalStateException("Seeked data incorrect! Offset: " + offset);
        }

        for (int mb = 0; mb < 13; mb++) {
            AsyncReader reader = context.getByPath(PathUtil.get(username, filename)).join()
                    .get().getInputStream(network, crypto, x -> { }).join();
            for (int count = 0; count < mb; count++) {
                reader = reader.seek(count * MB).join();
                reader.readIntoArray(buf, 0, buf.length).join();
                if (!Arrays.equals(buf, Arrays.copyOfRange(data, count * MB, count * MB + buf.length)))
                    throw new IllegalStateException("Seeked data incorrect! Offset: " + count * MB);
            }
        }
    }

    @Test
    public void writeTiming() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "mediumfile.bin";
        byte[] data = new byte[0];
        FileWrapper updatedRoot = userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length,
                context.network, context.crypto, () -> false, l -> {}).get();

        //overwrite with 2 chunk file
        byte[] data5 = new byte[10*1024*1024];
        random.nextBytes(data5);
        long t1 = System.currentTimeMillis();
        uploadFileSection(updatedRoot, filename, new AsyncReader.ArrayBacked(data5), 0, data5.length,
                context.network, context.crypto, l -> {}).get();
        long t2 = System.currentTimeMillis();
        LOG.info("Write time per chunk " + (t2-t1)/2 + "mS");
        Assert.assertTrue("Timely write", (t2-t1)/2 < 20000);
    }

    @Test
    public void publiclySharedFile() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "afile.bin";
        byte[] data = new byte[128*1024];
        random.nextBytes(data);
        uploadFileSection(userRoot, filename, new AsyncReader.ArrayBacked(data), 0, data.length,
                context.network, context.crypto, l -> {}).get();
        String path = "/" + username + "/" + filename;
        FileWrapper file = context.getByPath(path).get().get();
        context.makePublic(file).get();

        FileWrapper publicFile = context.getPublicFile(PathUtil.get(username, filename)).join().get();
        byte[] returnedData = Serialize.readFully(publicFile.getInputStream(context.network, crypto, x -> {}).join(), data.length).join();
        Assert.assertTrue("Correct data returned for publicly shared file", Arrays.equals(data, returnedData));
    }

    @Test
    public void publiclySharedDirectory() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "afile.bin";
        byte[] data = new byte[128*1024];
        random.nextBytes(data);
        String dirName = "subdir";
        userRoot.mkdir(dirName, network, false, userRoot.mirrorBatId(), crypto).get();
        String dirPath = "/" + username + "/" + dirName;
        FileWrapper subdir = context.getByPath(dirPath).get().get();
        FileWrapper updatedSubdir = uploadFileSection(subdir, filename, new AsyncReader.ArrayBacked(data), 0,
                data.length, context.network, context.crypto, l -> {}).get();
        context.makePublic(updatedSubdir).get();

        FileWrapper publicFile = context.getPublicFile(PathUtil.get(username, dirName, filename)).join().get();
        byte[] returnedData = Serialize.readFully(publicFile.getInputStream(context.network, crypto, x -> {}).join(), data.length).join();
        Assert.assertTrue("Correct data returned for publicly shared file", Arrays.equals(data, returnedData));
    }

    @Test
    public void publishedFileResolvesThroughItsLink() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "afile.bin";
        byte[] data = new byte[1024];
        random.nextBytes(data);
        uploadFileSection(userRoot, filename, new AsyncReader.ArrayBacked(data), 0, data.length,
                context.network, context.crypto, l -> {}).get();
        Path path = PathUtil.get(username, filename);
        context.makePublic(context.getByPath(path).join().get()).join();

        SecretLink link = UserContext.getPublishedLink(path, network).join();
        UserContext viaLink = UserContext.fromSecretLinkV2(link.toLink(), () -> Futures.of(""), network, crypto).join();
        FileWrapper linked = viaLink.getByPath(path).join().get();
        byte[] returnedData = Serialize.readFully(linked.getInputStream(network, crypto, x -> {}).join(), data.length).join();
        Assert.assertTrue("Correct data through the published link", Arrays.equals(data, returnedData));

        context.makePublic(context.getByPath(path).join().get()).join();
        Assert.assertEquals("Republishing unchanged keeps its link", link.toLink(),
                UserContext.getPublishedLink(path, network).join().toLink());

        context.unPublishFile(path).join();
        try {
            UserContext.fromSecretLinkV2(link.toLink(), () -> Futures.of(""), network, crypto).join();
            Assert.fail("Unpublishing should delete the link");
        } catch (Exception e) {
            // the ram storage throws synchronously, not inside the future
            Throwable cause = e instanceof CompletionException ? e.getCause() : e;
            Assert.assertTrue(cause.getMessage(), cause.getMessage().startsWith(SecretLink.MISSING));
        }
    }

    @Test
    public void publicLinkToFile() throws Exception {
        PeergosNetworkUtils.publicLinkToFile(random, network, network, () -> {});
    }

    @Test
    public void publicLinkToDir() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "mediumfile.bin";
        byte[] data = new byte[128*1024];
        random.nextBytes(data);
        String dirName = "subdir";
        userRoot.mkdir(dirName, context.network, false, userRoot.mirrorBatId(), context.crypto).get();
        FileWrapper subdir = context.getByPath("/" + username + "/" + dirName).get().get();
        String anotherDirName = "anotherDir";
        subdir.mkdir(anotherDirName, context.network, false, userRoot.mirrorBatId(), context.crypto).get();
        FileWrapper anotherDir = context.getByPath("/" + username + "/" + dirName + "/" + anotherDirName).get().get();
        uploadFileSection(anotherDir, filename, new AsyncReader.ArrayBacked(data), 0, data.length, context.network,
                context.crypto, l -> {}).get();

        String path = "/" + username + "/" + dirName + "/" + anotherDirName;
        FileWrapper theDir = context.getByPath(path).get().get();
        String link = theDir.toLink();
        UserContext linkContext = UserContext.fromSecretLink(link, network, crypto).get();
        String entryPath = linkContext.getEntryPath().get();
        Assert.assertTrue("public link to folder has correct entry path", entryPath.equals(path));

        Optional<FileWrapper> fileThroughLink = linkContext.getByPath(path + "/" + filename).get();
        Assert.assertTrue("File present through link", fileThroughLink.isPresent());

        SharedWithState sharing = context.getDirectorySharingState(PathUtil.get(path)).join();
        Assert.assertTrue("Can retrieve (empty) sharing state in secret link", sharing.isEmpty());
    }

    @Test
    public void writablePublicLinkToDir() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "mediumfile.bin";
        byte[] data = new byte[128*1024];
        random.nextBytes(data);
        String dirName = "subdir";
        userRoot.mkdir(dirName, context.network, false, userRoot.mirrorBatId(), context.crypto).get();
        FileWrapper subdir = context.getByPath("/" + username + "/" + dirName).get().get();
        String anotherDirName = "anotherDir";
        subdir.mkdir(anotherDirName, context.network, false, userRoot.mirrorBatId(), context.crypto).get();
        FileWrapper anotherDir = context.getByPath("/" + username + "/" + dirName + "/" + anotherDirName).get().get();
        uploadFileSection(anotherDir, filename, new AsyncReader.ArrayBacked(data), 0, data.length, context.network,
                context.crypto, l -> {}).get();

        String path = "/" + username + "/" + dirName + "/" + anotherDirName;
        // move folder to new signing subspace
        context.shareWriteAccessWith(PathUtil.get(path), Collections.emptySet()).join();

        FileWrapper theDir = context.getByPath(path).get().get();
        String link = theDir.toWritableLink();
        UserContext linkContext = UserContext.fromSecretLink(link, network, crypto).get();
        String entryPath = linkContext.getEntryPath().get();
        Assert.assertTrue("public link to folder has correct entry path", entryPath.equals(path));

        Optional<FileWrapper> fileThroughLink = linkContext.getByPath(path + "/" + filename).get();
        Assert.assertTrue("File present through link", fileThroughLink.isPresent());

        Optional<FileWrapper> dirThroughLink = linkContext.getByPath(path).get();
        Assert.assertTrue("dir is writable", dirThroughLink.isPresent() && dirThroughLink.get().isWritable());

        byte[] newData = "Some dataaa".getBytes();
        dirThroughLink.get().uploadFileJS("anoterfile", AsyncReader.build(newData), 0, newData.length,
                false, dirThroughLink.get().mirrorBatId(), linkContext.network, linkContext.crypto, x -> {}, null, f -> Futures.of(false)).join();
    }

    @Test
    public void writableSecretLinkMoveTo() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "mediumfile.bin";
        byte[] data = new byte[128*1024];
        random.nextBytes(data);
        String dirName = "subdir";
        userRoot.mkdir(dirName, context.network, false, userRoot.mirrorBatId(), context.crypto).get();
        FileWrapper subdir = context.getByPath("/" + username + "/" + dirName).get().get();
        String anotherDirName = "anotherDir";
        subdir.mkdir(anotherDirName, context.network, false, userRoot.mirrorBatId(), context.crypto).get();
        FileWrapper anotherDir = context.getByPath("/" + username + "/" + dirName + "/" + anotherDirName).get().get();
        uploadFileSection(anotherDir, filename, new AsyncReader.ArrayBacked(data), 0, data.length, context.network,
                context.crypto, l -> {}).get();

        String path = "/" + username + "/" + dirName;
        // move folder to new signing subspace
        LinkProperties link = context.createSecretLink(path, true, Optional.empty(), Optional.empty(), "", false).join();

        UserContext linkContext = UserContext.fromSecretLinkV2(link.toLinkString(context.signer.publicKeyHash), () -> Futures.of(""), network, crypto).get();
        String entryPath = linkContext.getEntryPath().get();
        Assert.assertTrue("public link to folder has correct entry path", entryPath.equals(path));

        String filePath = "/" + username + "/" + dirName + "/" + anotherDirName + "/" + filename;
        FileWrapper file = linkContext.getByPath(filePath).join().get();
        FileWrapper target = linkContext.getByPath("/" + username + "/" + dirName).join().get();
        FileWrapper parent = linkContext.getByPath("/" + username + "/" + dirName+ "/" + anotherDirName).join().get();
        file.moveTo(target, parent, PathUtil.get(filePath), linkContext, () -> Futures.of(true)).join();
    }

    @Test
    public void recursiveDelete() {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        FileWrapper userRoot = context.getUserRoot().join();
        Path home = PathUtil.get(username);

        String foldername = "afolder";
        userRoot.mkdir(foldername, context.network, false, userRoot.mirrorBatId(), crypto).join();
        FileWrapper folder = context.getByPath(home.resolve(foldername)).join().get();

        String subfoldername = "subfolder";
        folder = folder.mkdir(subfoldername, context.network, false, userRoot.mirrorBatId(), crypto).join();
        Path subfolderPath = PathUtil.get(username, foldername, subfoldername);
        FileWrapper subfolder = context.getByPath(subfolderPath).join().get();

        folder.remove(context.getUserRoot().join(), subfolderPath, context).join();

        AbsoluteCapability pointer = subfolder.getPointer().capability;
        CommittedWriterData cwd = network.synchronizer.getValue(pointer.owner, pointer.writer).join().get(pointer.writer);
        Optional<CryptreeNode> subdir = network.getMetadata(cwd, pointer).join();
        Assert.assertTrue("Child deleted", ! subdir.isPresent());
    }

    @Test
    public void profileTest() {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);

        String firstName = "john";
        String lastName = "doe";
        String bio = "asleep";
        String phone = "555 5555";
        String email = "joe@doesnt.exist";
        String status = "busy";
        String dir = "webroot";
        Path webroot = PathUtil.get(username, dir);
        String webrootString = "/" + username + "/" + dir;
        context.getUserRoot().join().mkdir(dir, context.network, false, context.mirrorBatId(), crypto).join();

        byte[] thumbnail = randomData(100);
        byte[] hires = randomData(1000);

        ProfilePaths.setFirstName(context, firstName).join();
        ProfilePaths.setLastName(context, lastName).join();
        ProfilePaths.setBio(context, bio).join();
        ProfilePaths.setPhone(context, phone).join();
        ProfilePaths.setEmail(context, email).join();
        ProfilePaths.setStatus(context, status).join();
        ProfilePaths.setWebRoot(context, webrootString).join();
        ProfilePaths.setProfilePhoto(context, thumbnail).join();
        ProfilePaths.setHighResProfilePhoto(context, hires).join();

        assertTrue("Correct value", ProfilePaths.getFirstName(username, context).join().get().equals(firstName));
        assertTrue("Correct value", ProfilePaths.getLastName(username, context).join().get().equals(lastName));
        assertTrue("Correct value", ProfilePaths.getBio(username, context).join().get().equals(bio));
        assertTrue("Correct value", ProfilePaths.getPhone(username, context).join().get().equals(phone));
        assertTrue("Correct value", ProfilePaths.getEmail(username, context).join().get().equals(email));
        assertTrue("Correct value", ProfilePaths.getStatus(username, context).join().get().equals(status));
        assertTrue("Correct value", ProfilePaths.getWebRoot(username, context).join().get().equals(webrootString));
        assertTrue("Correct value", Arrays.equals(ProfilePaths.getProfilePhoto(username, context).join().get(), thumbnail));
        assertTrue("Correct value", Arrays.equals(ProfilePaths.getHighResProfilePhoto(username, context).join().get(), hires));

        Profile profile = ProfilePaths.getProfile(username, context).join();
        assertTrue("Correct value", profile.firstName.get().equals(firstName));
        assertTrue("Correct value", profile.lastName.get().equals(lastName));
        assertTrue("Correct value", profile.bio.get().equals(bio));
        assertTrue("Correct value", profile.phone.get().equals(phone));
        assertTrue("Correct value", profile.email.get().equals(email));
        assertTrue("Correct value", profile.status.get().equals(status));
        assertTrue("Correct value", profile.webRoot.get().equals(webrootString));
        assertTrue("Correct value", Arrays.equals(profile.profilePhoto.get(), thumbnail));

        ProfilePaths.publishWebroot(context).join();
        Optional<FileWrapper> fw = context.getPublicFile(webroot).join();
        assertTrue("webroot", fw.isPresent());

        ProfilePaths.unpublishWebRoot(context).join();
        Optional<FileWrapper> currentCap = context.getPublicFile(webroot).join();
        assertTrue(currentCap.isEmpty());
        ProfilePaths.publishWebroot(context).join();
        Optional<FileWrapper> fw2 = context.getPublicFile(webroot).join();
        assertTrue("webroot", fw2.isPresent());
    }

    @Test
    public void rename() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String dirName = "subdir";
        userRoot.mkdir(dirName, context.network, false, userRoot.mirrorBatId(), context.crypto).get();
        FileWrapper subdir = context.getByPath("/" + username + "/" + dirName).get().get();
        String anotherDirName = "anotherDir";
        subdir.mkdir(anotherDirName, context.network, false, userRoot.mirrorBatId(), context.crypto).get();

        String path = "/" + username + "/" + dirName;
        FileWrapper theDir = context.getByPath(path).get().get();
        FileWrapper userRoot2 = context.getByPath("/" + username).get().get();
        FileWrapper renamed = theDir.rename("subdir2", userRoot2, PathUtil.get(username, dirName), context).get();
    }

    // This one takes a while, so disable most of the time
//    @Test
    public void hugeFolder() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        List<String> names = new ArrayList<>();
        int nChildren = 2000;
        IntStream.range(0, nChildren).forEach(i -> names.add(randomString()));

        for (int i=0; i < names.size(); i++) {
            String filename = names.get(i);
            context.getUserRoot().get().mkdir(filename, context.network, false, context.mirrorBatId(), context.crypto);
            Set<FileWrapper> children = context.getUserRoot().get().getChildren(crypto.hasher, context.network).get();
            Assert.assertTrue("All children present", children.size() == i + 3); // 3 due to .keystore and shared
        }
    }

    public static void checkFileContents(byte[] expected, FileWrapper f, UserContext context) {
        long size = f.getFileProperties().size;
        byte[] retrievedData = Serialize.readFully(f.getInputStream(context.network, context.crypto,
            size, l-> {}).join(), f.getSize()).join();
        assertEquals(expected.length, size);
        assertTrue("Correct contents", Arrays.equals(retrievedData, expected));
    }

    private static void checkFileContentsChunked(byte[] expected, FileWrapper f, UserContext context, int  nReads) throws Exception {

        AsyncReader in = f.getInputStream(context.network, context.crypto,
                f.getFileProperties().size, l -> {}).get();
        assertTrue(nReads > 1);

        long size = f.getSize();
        long readLength = size/nReads;

        ByteArrayOutputStream bout = new ByteArrayOutputStream();

        for (int i = 0; i < nReads; i++) {
            long pos = i * readLength;
            long len = i < nReads - 1 ? readLength : expected.length - pos;
            LOG.info("Reading from "+ pos +" to "+ (pos + len) +" with total "+ expected.length);
            byte[] retrievedData = Serialize.readFully(in, len).get();
            bout.write(retrievedData);
        }
        byte[] readBytes = bout.toByteArray();
        assertEquals("Lengths correct", readBytes.length, expected.length);

        String start = ArrayOps.bytesToHex(Arrays.copyOfRange(expected, 0, 10));

        for (int i = 0; i < readBytes.length; i++)
            assertEquals("position  " + i + " out of " + readBytes.length + ", start of file " + start,
                    ArrayOps.byteToHex(readBytes[i] & 0xFF),
                    ArrayOps.byteToHex(expected[i] & 0xFF));

        assertTrue("Correct contents", Arrays.equals(readBytes, expected));
    }


    @Test
    public void readWriteTest() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        Set<FileWrapper> children = userRoot.getChildren(crypto.hasher, context.network).get();

        children.stream()
                .map(FileWrapper::toString)
                .forEach(System.out::println);

        String name = randomString();
        byte[] data = randomData(10*1024*1024); // 2 chunks to test block chaining

        AsyncReader resetableFileInputStream = new AsyncReader.ArrayBacked(data);
        FileWrapper updatedRoot = userRoot.uploadOrReplaceFile(name, resetableFileInputStream, data.length,
                context.network, context.crypto, () -> false, l -> {}).get();

        Optional<FileWrapper> opt = updatedRoot.getChildren(crypto.hasher, context.network).get()
                .stream()
                .filter(e -> e.getFileProperties().name.equals(name))
                .findFirst();

        assertTrue("found uploaded file", opt.isPresent());

        FileWrapper fileWrapper = opt.get();
        long size = fileWrapper.getFileProperties().size;
        AsyncReader in = fileWrapper.getInputStream(context.network, context.crypto, size, (l) -> {}).get();
        byte[] retrievedData = Serialize.readFully(in, fileWrapper.getSize()).get();

        boolean  dataEquals = Arrays.equals(data, retrievedData);

        assertTrue("retrieved same data", dataEquals);
    }

    @Test
    public void deleteTest() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String name = randomString();
        byte[] data = randomData(10*1024*1024); // 2 chunks to test block chaining

        AsyncReader fileData = new AsyncReader.ArrayBacked(data);

        FileWrapper updatedRoot = userRoot.uploadOrReplaceFile(name, fileData, data.length,
                context.network, context.crypto, () -> false, l -> {}).get();
        String otherName = name + ".other";

        FileWrapper updatedRoot2 = updatedRoot.uploadOrReplaceFile(otherName, fileData.reset().join(),
                data.length, context.network, context.crypto, () -> false, l -> {}).get();

        Optional<FileWrapper> opt = updatedRoot2.getChildren(crypto.hasher, context.network).get()
                        .stream()
                        .filter(e -> e.getFileProperties().name.equals(name))
                        .findFirst();

        assertTrue("found uploaded file", opt.isPresent());

        FileWrapper fileWrapper = opt.get();
        long size = fileWrapper.getFileProperties().size;
        AsyncReader in = fileWrapper.getInputStream(context.network, context.crypto, size, (l) -> {}).get();
        byte[] retrievedData = Serialize.readFully(in, fileWrapper.getSize()).get();

        boolean  dataEquals = Arrays.equals(data, retrievedData);

        assertTrue("retrieved same data", dataEquals);

        //delete the file
        fileWrapper.remove(updatedRoot2, PathUtil.get(username, name), context).get();

        //re-create user-context
        UserContext context2 = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        FileWrapper userRoot2 = context2.getUserRoot().get();


        //check the file is no longer present
        boolean isPresent = userRoot2.getChildren(crypto.hasher, context2.network).get()
                .stream()
                .anyMatch(e -> e.getFileProperties().name.equals(name));

        Assert.assertFalse("uploaded file is deleted", isPresent);


        //check content of other file in same directory that was not removed
        FileWrapper otherFileWrapper = userRoot2.getChildren(crypto.hasher, context2.network).get()
                .stream()
                .filter(e -> e.getFileProperties().name.equals(otherName))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Missing other file"));

        AsyncReader asyncReader = otherFileWrapper.getInputStream(context2.network, context2.crypto, l -> {}).get();

        byte[] otherRetrievedData = Serialize.readFully(asyncReader, otherFileWrapper.getSize()).get();
        boolean  otherDataEquals = Arrays.equals(data, otherRetrievedData);
        Assert.assertTrue("other file data is  intact", otherDataEquals);
    }

    @Test
    public void bulkDeleteTest() {
        CryptreeNode.setMaxChildLinkPerBlob(10);
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        FileWrapper userRoot = context.getUserRoot().join();

        Set<String> filenames = new HashSet<>();

        for (int i=0; i < 20; i++) {
            String name = randomString();
            byte[] data = randomData(8 * 1024);

            AsyncReader fileData = new AsyncReader.ArrayBacked(data);
            userRoot = userRoot.uploadOrReplaceFile(name, fileData, data.length,
                    context.network, context.crypto, () -> false, l -> {}).join();
            filenames.add(name);
        }

        Set<FileWrapper> kids = userRoot.getChildren(crypto.hasher, context.network).join();
        Set<String> kidNames = kids
                .stream()
                .map(f -> f.getName())
                .collect(Collectors.toSet());

        assertTrue("found uploaded files", kidNames.containsAll(filenames));

        //delete the files
        List<FileWrapper> toDelete = kids.stream()
                .filter(f -> filenames.contains(f.getName()))
                .collect(Collectors.toList());
        FileWrapper deleted = FileWrapper.deleteChildren(userRoot, toDelete, PathUtil.get(username), context).join();

        //re-create user-context
        UserContext context2 = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        FileWrapper userRoot2 = context2.getUserRoot().join();

        //check the files are no longer present
        List<FileWrapper> remaining = userRoot2.getChildren(crypto.hasher, context2.network).join().stream()
                .filter(f -> filenames.contains(f.getName()))
                .collect(Collectors.toList());
        Assert.assertTrue("uploaded files are deleted", remaining.isEmpty());
    }

    @Test
    public void bulkDeleteRemovesSecretLinks() {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        Path home = PathUtil.get(username);
        Path folder = home.resolve("folder");
        Path own = home.resolve("own");
        context.getUserRoot().join().mkdir("folder", context.network, false, context.mirrorBatId(), crypto).join();
        context.getUserRoot().join().mkdir("own", context.network, false, context.mirrorBatId(), crypto).join();
        // a folder of its own writer, as one shared for writing is
        context.shareWriteAccessWith(own, Collections.emptySet()).join();
        context.getByPath(folder).join().get().mkdir("inner", context.network, false, context.mirrorBatId(), crypto).join();
        byte[] data = randomData(1024);
        for (Path file : Arrays.asList(folder.resolve("inner").resolve("nested.txt"), home.resolve("loose.txt"), own.resolve("a.txt")))
            context.getByPath(file.getParent()).join().get().uploadOrReplaceFile(file.getFileName().toString(),
                    new AsyncReader.ArrayBacked(data), data.length, context.network, crypto, () -> false, l -> {}).join();

        // links to a file, to a folder and to a file inside it, and to a file in the other writer's folder:
        // each goes with what it points to
        List<SecretLink> links = Stream.of(home.resolve("loose.txt"), folder, folder.resolve("inner").resolve("nested.txt"), own.resolve("a.txt"))
                .map(p -> context.createSecretLink(p.toString(), false, Optional.empty(), Optional.empty(), "", false).join()
                        .toLink(context.signer.publicKeyHash))
                .collect(Collectors.toList());
        links.forEach(link -> context.network.getSecretLink(link).join());

        FileWrapper userRoot = context.getUserRoot().join();
        List<FileWrapper> toDelete = userRoot.getChildren(crypto.hasher, context.network).join().stream()
                .filter(f -> f.getName().equals("loose.txt") || f.getName().equals("folder"))
                .collect(Collectors.toList());
        Assert.assertEquals(2, toDelete.size());
        FileWrapper.deleteChildren(userRoot, toDelete, home, context).join();
        FileWrapper ownFolder = context.getByPath(own).join().get();
        FileWrapper.deleteChildren(ownFolder, Arrays.asList(context.getByPath(own.resolve("a.txt")).join().get()), own, context).join();

        for (SecretLink link : links) {
            try {
                context.network.getSecretLink(link).join();
                Assert.fail("a link to something deleted is still there");
            } catch (RuntimeException e) {
                // the ram storage throws synchronously, not inside the future
                Throwable cause = e instanceof CompletionException ? e.getCause() : e;
                Assert.assertTrue(cause.getMessage(), cause.getMessage().startsWith(SecretLink.MISSING));
            }
        }
    }

    @Test
    public void moveToTrashRevokesAccess() {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        Path home = PathUtil.get(username);
        Path trash = home.resolve(".trash");
        context.getUserRoot().join().mkdir(".trash", context.network, true, context.mirrorBatId(), crypto).join();
        for (String dir : Arrays.asList("plain", "open", "old", "own", "linkedDir"))
            context.getUserRoot().join().mkdir(dir, context.network, false, context.mirrorBatId(), crypto).join();
        // a folder of its own writer, as one shared for writing is
        context.shareWriteAccessWith(home.resolve("own"), Collections.emptySet()).join();
        byte[] data = randomData(1024);
        Path published = home.resolve("open").resolve("published.txt");
        Path publishedBeforeLinks = home.resolve("old").resolve("published.txt");
        Path underLink = home.resolve("linkedDir").resolve("inner.txt");
        Path retried = home.resolve("retried.txt");
        for (Path file : Arrays.asList(home.resolve("plain").resolve("a.txt"), published, publishedBeforeLinks, home.resolve("linked.txt"),
                home.resolve("own").resolve("a.txt"), underLink, retried))
            context.getByPath(file.getParent()).join().get().uploadOrReplaceFile(file.getFileName().toString(),
                    new AsyncReader.ArrayBacked(data), data.length, context.network, crypto, () -> false, l -> {}).join();
        AbsoluteCapability oldCap = context.getByPath(publishedBeforeLinks).join().get().getPointer().capability.readOnly();
        publishWithoutLink(context, publishedBeforeLinks, oldCap);
        context.makePublic(context.getByPath(published).join().get()).join();
        AbsoluteCapability publishedCap = context.getByPath(published).join().get().getPointer().capability.readOnly();
        Assert.assertTrue(context.getPublicFile(published).join().isPresent());
        Assert.assertTrue(context.getPublicFile(publishedBeforeLinks).join().isPresent());
        SecretLink link = context.createSecretLink(home.resolve("linked.txt").toString(), false,
                Optional.empty(), Optional.empty(), "", false).join().toLink(context.signer.publicKeyHash);
        AbsoluteCapability linkedCap = context.getByPath(home.resolve("linked.txt")).join().get().getPointer().capability.readOnly();
        AbsoluteCapability plainCap = context.getByPath(home.resolve("plain")).join().get().getPointer().capability;
        // the folder's link reaches the file in it, and so does whoever opened it
        context.createSecretLink(home.resolve("linkedDir").toString(), false, Optional.empty(), Optional.empty(), "", false).join();
        AbsoluteCapability underLinkCap = context.getByPath(underLink).join().get().getPointer().capability.readOnly();
        context.makePublic(context.getByPath(retried).join().get()).join();
        AbsoluteCapability retriedCap = context.getByPath(retried).join().get().getPointer().capability.readOnly();

        Map<Path, String> trashNames = Map.of(PathUtil.get("plain"), "t1", PathUtil.get("open"), "t2", PathUtil.get("linked.txt"), "t3",
                PathUtil.get("old"), "t4", PathUtil.get("own", "a.txt"), "t5", PathUtil.get("linkedDir", "inner.txt"), "t6");
        for (Map.Entry<Path, String> e : trashNames.entrySet()) {
            Path path = home.resolve(e.getKey());
            context.getByPath(path).join().get().moveToTrash(context.getByPath(trash).join().get(),
                    context.getByPath(path.getParent()).join().get(), path, e.getValue(), context).join();
        }

        // a move that fails leaves the publish, so the next try still rotates
        try {
            context.getByPath(retried).join().get().moveToTrash(context.getByPath(trash).join().get(),
                    context.getUserRoot().join(), retried, "t1", context).join();
            Assert.fail("moved onto a name the trash already has");
        } catch (CompletionException expected) {}
        Assert.assertFalse("the publish is left for the retry", context.publishedAtOrBelow(retried).join().isEmpty());
        context.getByPath(retried).join().get().moveToTrash(context.getByPath(trash).join().get(),
                context.getUserRoot().join(), retried, "t7", context).join();
        Assert.assertTrue("unpublished on the retry", context.getPublicFile(retried).join().isEmpty());
        Assert.assertTrue("no public capability left on the retry", context.publishedAtOrBelow(retried).join().isEmpty());
        Assert.assertTrue("old keys rotated on the retry", context.network.getFile(retriedCap, username).join().isEmpty());
        Assert.assertTrue("keys reached through a linked folder rotated", context.network.getFile(underLinkCap, username).join().isEmpty());

        // nothing shared: the folder keeps its keys and only its pointers change
        Assert.assertEquals(plainCap, context.getByPath(trash.resolve("t1")).join().get().getPointer().capability);
        // a folder with something published below it is rotated, though the publish was its only share
        Assert.assertTrue("unpublished", context.getPublicFile(published).join().isEmpty());
        Assert.assertTrue("old keys rotated", context.network.getFile(publishedCap, username).join().isEmpty());
        // and so is one published before publishing went through a link, which no share records
        Assert.assertTrue("unpublished", context.getPublicFile(publishedBeforeLinks).join().isEmpty());
        Assert.assertTrue("old keys rotated", context.network.getFile(oldCap, username).join().isEmpty());
        // the public capabilities themselves are gone, not just made useless by the rotation
        for (String dir : Arrays.asList("open", "old"))
            Assert.assertTrue("no public capability left in " + dir, context.publishedAtOrBelow(home.resolve(dir)).join().isEmpty());
        boolean linkResolves = true;
        try {
            context.network.getSecretLink(link).join();
        } catch (RuntimeException expected) {
            linkResolves = false;
        }
        Assert.assertFalse("link deleted", linkResolves);
        Assert.assertTrue("linked file's keys rotated", context.network.getFile(linkedCap, username).join().isEmpty());
        Snapshot now = context.network.synchronizer.getValue(context.signer.publicKeyHash, context.signer.publicKeyHash).join();
        Assert.assertTrue("no shares left", context.sharedWithCache.getAllDescendantShares(trash, now).join().isEmpty());
        Assert.assertTrue("no record left where it was", context.sharedWithCache.getAllDescendantShares(home.resolve("open"), now).join().isEmpty());

        for (Path inTrash : Arrays.asList(PathUtil.get("t1", "a.txt"), PathUtil.get("t2", "published.txt"), PathUtil.get("t3"),
                PathUtil.get("t4", "published.txt"), PathUtil.get("t5"), PathUtil.get("t6"), PathUtil.get("t7"))) {
            FileWrapper f = context.getByPath(trash.resolve(inTrash)).join().get();
            byte[] read = Serialize.readFully(f.getInputStream(context.network, crypto, x -> {}).join(), data.length).join();
            Assert.assertArrayEquals(data, read);
        }
    }

    /** Publishes the way it was done before publishing went through a link: a public capability and nothing else. */
    private static void publishWithoutLink(UserContext context, Path path, AbsoluteCapability cap) {
        SigningPrivateKeyAndPublicHash signer = context.signer;
        NetworkAccess network = context.network;
        network.synchronizer.applyComplexUpdate(signer.publicKeyHash, signer, (s, c) -> IpfsTransaction.call(signer.publicKeyHash, tid -> {
            CommittedWriterData current = s.get(signer);
            WriterData wd = current.props.get();
            return InodeFileSystem.createEmpty(signer.publicKeyHash, signer, network.dhtClient, network.hasher, tid)
                    .thenCompose(empty -> empty.addCap(signer.publicKeyHash, signer, path.toString(), cap, Optional.empty(), tid))
                    .thenCompose(updated -> network.dhtClient.put(signer.publicKeyHash, signer, updated.serialize(), network.hasher, tid))
                    .thenCompose(root -> c.commit(signer.publicKeyHash, signer, wd.withPublicRoot(root), current, tid));
        }, network.dhtClient)).join();
    }

    @Test
    public void internalCopy() {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        FileWrapper userRoot = context.getUserRoot().join();
        Path home = PathUtil.get(username);

        String filename = "initialfile.bin";
        byte[] data = randomData(10*1024*1024); // 2 chunks to test block chaining

        FileWrapper updatedUserRoot = userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data),
                data.length, context.network, crypto, () -> false, x -> {}).join();

        // copy the file
        String foldername = "afolder";
        updatedUserRoot.mkdir(foldername, context.network, false, userRoot.mirrorBatId(), crypto).join();
        FileWrapper subfolder = context.getByPath(home.resolve(foldername)).join().get();
        FileWrapper original = context.getByPath(home.resolve(filename)).join().get();
        Boolean res = original.copyTo(subfolder, context).join();
        FileWrapper copy = context.getByPath(home.resolve(foldername).resolve(filename)).join().get();
        Assert.assertTrue("Different base key", ! copy.getPointer().capability.rBaseKey.equals(original.getPointer().capability.rBaseKey));
        Assert.assertTrue("Different metadata key", ! getMetaKey(copy).equals(getMetaKey(original)));
        Assert.assertTrue("Different data key", ! getDataKey(copy).equals(getDataKey(original)));
        checkFileContents(data, copy, context);
    }

    @Test
    public void internalCopyDirToDir() {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        FileWrapper userRoot = context.getUserRoot().join();
        Path home = PathUtil.get(username);

        String filename = "initialfile.bin";
        byte[] data = randomData(10*1024*1024); // 2 chunks to test block chaining

        String foldername = "afolder";
        userRoot = userRoot.mkdir(foldername, context.network, false, userRoot.mirrorBatId(), crypto).join();
        String foldername2 = "bfolder";
        userRoot.mkdir(foldername2, context.network, false, userRoot.mirrorBatId(), crypto).join();
        FileWrapper folder2 = context.getByPath(home.resolve(foldername2)).join().get();


        FileWrapper subfolder = context.getByPath(home.resolve(foldername)).join().get();
        subfolder = subfolder.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data),
                data.length, context.network, crypto, () -> false, x -> {}).join();

        subfolder.copyTo(folder2, context).join();
        Optional<FileWrapper> file = context.getByPath(PathUtil.get(username, foldername2, foldername, filename)).join();
        Assert.assertTrue("File copied in dir", file.isPresent());
    }

    @Test
    public void internalCopyLargeDir() {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network.clear(), crypto);
        Path home = PathUtil.get(username);
        int originalMaxLinks = CryptreeNode.getMaxChildLinksPerBlob();
        CryptreeNode.setMaxChildLinkPerBlob(10);
        try {
            context.getUserRoot().join().mkdir("source", context.network, false, context.mirrorBatId(), crypto).join();
            context.getUserRoot().join().mkdir("dest", context.network, false, context.mirrorBatId(), crypto).join();

            // more children than fit in one directory chunk, so their links have to be spread over several
            int nFiles = 35;
            Map<String, byte[]> expected = new HashMap<>();
            for (int i = 0; i < nFiles; i++) {
                byte[] data = randomData(300 + i);
                expected.put("file-" + i, data);
                context.getByPath(home.resolve("source")).join().get()
                        .uploadOrReplaceFile("file-" + i, new AsyncReader.ArrayBacked(data), data.length,
                                context.network, crypto, () -> false, x -> {}).join();
            }
            byte[] big = randomData(10 * 1024 * 1024); // 2 chunks to test block chaining
            expected.put("big.bin", big);
            context.getByPath(home.resolve("source")).join().get()
                    .uploadOrReplaceFile("big.bin", new AsyncReader.ArrayBacked(big), big.length,
                            context.network, crypto, () -> false, x -> {}).join();
            context.getByPath(home.resolve("source")).join().get()
                    .mkdir("sub", context.network, false, context.mirrorBatId(), crypto).join();
            byte[] nested = randomData(1024);
            context.getByPath(home.resolve("source").resolve("sub")).join().get()
                    .uploadOrReplaceFile("nested.bin", new AsyncReader.ArrayBacked(nested), nested.length,
                            context.network, crypto, () -> false, x -> {}).join();

            context.getByPath(home.resolve("source")).join().get()
                    .copyTo(context.getByPath(home.resolve("dest")).join().get(), context).join();

            Path copied = home.resolve("dest").resolve("source");
            assertEquals(nFiles + 2, context.getByPath(copied).join().get()
                    .getChildren(crypto.hasher, context.network).join().size());
            for (Map.Entry<String, byte[]> e : expected.entrySet())
                checkFileContents(e.getValue(), context.getByPath(copied.resolve(e.getKey())).join().get(), context);
            checkFileContents(nested, context.getByPath(copied.resolve("sub").resolve("nested.bin")).join().get(), context);

            assertEquals(nFiles + 2, context.getByPath(home.resolve("source")).join().get()
                    .getChildren(crypto.hasher, context.network).join().size());
        } finally {
            CryptreeNode.setMaxChildLinkPerBlob(originalMaxLinks);
        }
    }

    @Test
    public void usage() {
        String username = generateUsername();
        String password = "password";
        Assert.assertTrue(network.instanceAdmin.acceptingSignups().join().free);
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        long quota = context.getQuota().join();
        long usage = context.getSpaceUsage(false).join();
        Assert.assertTrue("non zero quota", quota > 0);
        Assert.assertTrue("non zero space usage", usage > 0);

        CompletableFuture<List<SpaceUsage.LabelledSignedSpaceRequest>> nonAdmin = context.getPendingSpaceRequests();

        Assert.assertTrue("Non admins get an empty list", nonAdmin.join().isEmpty());

        // Now let's request some more quota and get it approved by an admin
        context.requestSpace(quota * 2, false).join();

        // retrieve, decode and approve request as admin
        UserContext admin = PeergosNetworkUtils.ensureSignedUp("peergos", "testpassword", network.clear(), crypto);
        List<SpaceUsage.LabelledSignedSpaceRequest> spaceReqs = admin.getPendingSpaceRequests().join();
        try {
            List<DecodedSpaceRequest> parsed = admin.decodeSpaceRequests(spaceReqs).join();
            DecodedSpaceRequest req = parsed.stream().filter(r -> r.getUsername().equals(username)).findFirst().get();
            admin.approveSpaceRequest(req).join();
        } catch (Exception e) {
            List<DecodedSpaceRequest> parsed = admin.decodeSpaceRequests(spaceReqs).join();
            DecodedSpaceRequest req = parsed.stream().filter(r -> r.getUsername().equals(username)).findFirst().get();
            admin.approveSpaceRequest(req).join();
        }

        long updatedQuota = context.getQuota().join();
        Assert.assertTrue("Quota updated " + updatedQuota + " != 2 * " + quota, updatedQuota == 2 * quota);
    }

    /** The server recalculates a user's usage asynchronously, off a queue of mutable
     *  pointer events, so the figure it reports lags writes by an unbounded amount
     *  under a loaded CI machine. checkRawUsage compares that figure against the real
     *  block sizes for an exact match, so call it in a bounded poll rather than once:
     *  a genuine accounting bug still fails, but a recalc that simply hasn't run yet
     *  no longer does. */
    protected static void checkRawUsageEventually(UserContext context) throws Exception {
        for (int i = 0; i < 60; i++) {
            try {
                UserCleanup.checkRawUsage(context);
                return;
            } catch (IllegalStateException e) {
                Thread.sleep(1_000);
            }
        }
        UserCleanup.checkRawUsage(context);
    }

    @Test
    public void correctUsageAndSpaceRecovery() throws Exception {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        // usage is updated asynchronously, so read it once sign-up's writes are all counted
        checkRawUsageEventually(context);
        long initialUsage = context.getSpaceUsage(false).join();

        String filename = "test.bin";
        context.getUserRoot().join().uploadFileJS(filename, AsyncReader.build(new byte[10*1024*1024]),
                0, 10*1024*1024, true, context.mirrorBatId(), network, crypto, x-> {},
                context.getTransactionService(), f -> Futures.of(true)).join();
        String dirName = "subdir";
        context.getUserRoot().join().mkdir(dirName, network, false, context.mirrorBatId(), crypto).join();
        checkRawUsageEventually(context);

        // now delete the file and dir
        Path filePath = PathUtil.get(username, filename);
        context.getByPath(filePath).join().get().remove(context.getUserRoot().join(), filePath, context).join();
        Path dirPath = PathUtil.get(username, dirName);
        context.getByPath(dirPath).join().get().remove(context.getUserRoot().join(), dirPath, context).join();
        long finalUsage = context.getSpaceUsage(false).join();
        // Bounded poll — under parallel CI the server's async usage recalc can lag,
        // but if it never settles we want a clean assertion failure rather than a
        // build-blocking hang.
        for (int i = 0; i < 60 && finalUsage > initialUsage + 5000; i++) {
            Thread.sleep(1_000);
            finalUsage = context.getSpaceUsage(false).join();
        }
        checkRawUsageEventually(context);

        long diff = finalUsage - initialUsage;
        Assert.assertTrue("usage didn't return to initial after delete", diff < 5000);
    }

    @Test
    public void serverMessaging() {
        String username = generateUsername();
        String password = "password";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);

        String serverMsgBody = "Welcome to the world of Peergos!";
        ServerMessageStore msgStore = (ServerMessageStore) service.serverMessages;
        msgStore.addMessage(username, new ServerMessage(1, ServerMessage.Type.FromServer,
                System.currentTimeMillis(), serverMsgBody, Optional.empty(), false));

        String replyBody = "Thanks for making Peergos awesome!";
        context.sendReply(context.getNewMessages().join().get(0), replyBody).join();
        List<ServerMessage> afterReply = context.getNewMessages().join();
        Assert.assertTrue(afterReply.size() == 0);

        String msgBody = "Peergos really is amazing! I love it!";
        context.sendFeedback(msgBody).join();
        List<ServerMessage> messages = context.getNewMessages().join();
        Assert.assertTrue(messages.size() == 0);

        List<ServerMessage> onServer = msgStore.getMessages(username);
        Assert.assertTrue(onServer.size() == 3);
        ServerMessage reply = onServer.get(2);
        Assert.assertTrue(reply.contents.equals(msgBody));

        List<ServerConversation> convs = context.getServerConversations().join();
        Assert.assertTrue(convs.size() == 0);

        msgStore.addMessage(username, new ServerMessage(1, ServerMessage.Type.FromServer,
                System.currentTimeMillis(), "Thank you for supporting Peergos.", Optional.empty(), false));
        context.dismissMessage(context.getNewMessages().join().get(0)).join();
        List<ServerMessage> updatedMessages = context.getNewMessages().join();
        Assert.assertTrue(updatedMessages.size() == 0);
        // Test that we get rate limited
        try {
            for (int i = 0; i < 20; i++)
                context.sendFeedback("SPAM " + i).join();
            Assert.fail();
        } catch (RuntimeException e) {}
    }

    public static SymmetricKey getDataKey(FileWrapper file) {
        return file.getPointer().fileAccess.getDataKey(file.getPointer().capability.rBaseKey);
    }

    public static SymmetricKey getMetaKey(FileWrapper file) {
        return file.getPointer().capability.rBaseKey;
    }

    @Test
    public void deleteDirectoryTest() throws Exception {
        String username = generateUsername();
        String password = "test01";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        Set<FileWrapper> children = userRoot.getChildren(crypto.hasher, context.network).get();

        children.stream()
                .map(FileWrapper::toString)
                .forEach(System.out::println);

        String folderName = "a_folder";
        boolean isSystemFolder = false;

        //create the directory
        userRoot.mkdir(folderName, context.network, isSystemFolder, userRoot.mirrorBatId(), context.crypto).get();

        FileWrapper updatedUserRoot = context.getUserRoot().get();
        FileWrapper directory = updatedUserRoot.getChildren(crypto.hasher, context.network)
                .get()
                .stream()
                .filter(e -> e.getFileProperties().name.equals(folderName))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Missing created folder " + folderName));

        // check the parent link doesn't include write access
        AbsoluteCapability cap = directory.getPointer().capability;
        CryptreeNode fileAccess = directory.getPointer().fileAccess;
        RelativeCapability toParent = fileAccess.getParentCapability(fileAccess.getParentKey(cap.rBaseKey)).get();
        Assert.assertTrue("parent link shouldn't include write access",
                ! toParent.wBaseKeyLink.isPresent());
        Assert.assertTrue("parent link shouldn't include public write key",
                ! toParent.writer.isPresent());

        //remove the directory
        directory.remove(updatedUserRoot, PathUtil.get(username, folderName), context).get();

        //ensure folder directory not  present
        boolean isPresent = context.getUserRoot().get().getChildren(crypto.hasher, context.network)
                .get()
                .stream()
                .filter(e -> e.getFileProperties().name.equals(folderName))
                .findFirst()
                .isPresent();

        Assert.assertFalse("folder not present after remove", isPresent);

        //can sign-in again
        try {
            UserContext context2 = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
            FileWrapper userRoot2 = context2.getUserRoot().get();
        } catch (Exception ex) {
            fail("Failed to log-in and see user-root " + ex.getMessage());
        }

    }

    @Test
    public void overwriteContentsOfFileGrowFile() throws Exception {
        String username = generateUsername();
        String password = "test";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "somedata.txt";
        Path filePath = PathUtil.get(username, filename);
        byte[] data = randomData(6);
        userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length, context.network,
                context.crypto, () -> false, l -> {}).get();
        checkFileContents(data, context.getByPath(filePath).join().get(), context);

        FileWrapper fileV2 = context.getByPath(filePath).join().get();

        byte[] bytes = "11111111".getBytes();
        AsyncReader java_reader = peergos.shared.user.fs.AsyncReader.build(bytes);
        int newSizeLo = bytes.length;
        fileV2.overwriteFileJS(java_reader, 0, newSizeLo,
                context.network, context.crypto, len -> {}).join();

        checkFileContents(bytes, context.getByPath(filePath).join().get(), context);
    }

    @Test
    public void overwriteContentsOfFileShrinkFile() throws Exception {
        String username = generateUsername();
        String password = "test";
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, password, network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        String filename = "somedata.txt";
        Path filePath = PathUtil.get(username, filename);
        byte[] data = randomData(6000);
        for(int i=0; i < data.length; i++) {
            if(data[i] == 0) {
                data[i] = 1;
            }
        }
        userRoot.uploadOrReplaceFile(filename, new AsyncReader.ArrayBacked(data), data.length, context.network,
                context.crypto, () -> false, l -> {}).get();
        checkFileContents(data, context.getByPath(filePath).join().get(), context);

        FileWrapper fileV2 = context.getByPath(filePath).join().get();

        byte[] bytes = "11111111".getBytes();
        AsyncReader java_reader = peergos.shared.user.fs.AsyncReader.build(bytes);
        int newSizeLo = bytes.length;
        fileV2.overwriteFileJS(java_reader, 0, newSizeLo,
                context.network, context.crypto, len -> {}).join();

        checkFileContents(bytes, context.getByPath(filePath).join().get(), context);

        FileWrapper fileV3 = context.getByPath(filePath).join().get();
        byte[] retrievedData = Serialize.readFully(fileV3.getInputStream(context.network, context.crypto,
                6000, l-> {}).join(), 6000).join();
        int nonZeroBytes = (int)IntStream.range(0, retrievedData.length).map(i-> retrievedData[i]).filter(a -> a != 0).count();
        Assert.assertTrue("File truncated", nonZeroBytes == bytes.length);


    }

    @Test
    public void deleteWithOwnSubtreeWriterLeavesNoOrphanedChampEntries() throws Exception {
        String username = generateUsername();
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "test01", network, crypto);
        FileWrapper userRoot = context.getUserRoot().get();

        // Create toDelete/ and give it its own signing key (writer W) so this becomes a
        // multi-writer delete
        userRoot.mkdir("toDelete", context.network, false, userRoot.mirrorBatId(), context.crypto).get();
        String toDeletePath = "/" + username + "/toDelete";
        context.shareWriteAccessWith(PathUtil.get(toDeletePath), Collections.emptySet()).join();

        // Upload files after shareWriteAccessWith so they live in W's CHAMP, not P's.
        FileWrapper freshToDelete = context.getByPath(toDeletePath).get().get();
        byte[] data = "hello".getBytes();
        uploadFileSection(freshToDelete, "a.txt", new AsyncReader.ArrayBacked(data), 0, data.length,
                context.network, context.crypto, l -> {}).get();
        uploadFileSection(freshToDelete, "b.txt", new AsyncReader.ArrayBacked(data), 0, data.length,
                context.network, context.crypto, l -> {}).get();

        // Build a network backed by the same storage but with a mutable-pointer layer that
        // throws after the FIRST successful setPointer call, simulating a crash between the
        // two sequential writer pointer updates in BufferedNetworkAccess.commit().
        AtomicInteger pointerCommits = new AtomicInteger(0);
        MutablePointers failAfterFirst = new MutablePointers() {
            @Override
            public CompletableFuture<Optional<byte[]>> getPointer(PublicKeyHash owner, PublicKeyHash writer) {
                return service.mutable.getPointer(owner, writer);
            }
            @Override
            public CompletableFuture<Boolean> setPointer(PublicKeyHash owner, PublicKeyHash writer, byte[] signed) {
                if (pointerCommits.incrementAndGet() > 1)
                    return Futures.errored(new RuntimeException("Simulated crash after 1st pointer commit"));
                return service.mutable.setPointer(owner, writer, signed);
            }
            @Override
            public CompletableFuture<Boolean> setPointers(PublicKeyHash owner, List<SignedPointerUpdate> updates) {
                // Simulate an old server: apply sequentially, crashing after the first commit
                return Futures.reduceAll(updates, true,
                        (b, u) -> setPointer(owner, u.writer, u.signed),
                        (a, b) -> a && b);
            }
            @Override
            public MutablePointers clearCache() {
                return this;
            }
        };
        // A bulk commit applies every pointer update in one atomic call, so the crash this test
        // simulates can only happen against a server without that endpoint. Refuse it the way such a
        // server does, so the client falls back to the sequential path the failure lives on.
        ContentAddressedStorage noBulkCommit = new DelegatingStorage(service.storage) {
            @Override
            public ContentAddressedStorage directToOrigin() {
                return this;
            }

            @Override
            public CompletableFuture<List<Cid>> bulkCommit(PublicKeyHash owner, BulkCommit commit) {
                return Futures.errored(new IllegalStateException("Unimplemented call!"));
            }
        };
        NetworkAccess deleteNetwork = NetworkAccess.buildBuffered(noBulkCommit, service.bats,
                service.coreNode, service.account, failAfterFirst, 0, service.social,
                service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
        UserContext deleteContext = PeergosNetworkUtils.ensureSignedUp(username, "test01", deleteNetwork, crypto);

        FileWrapper deleteParent = deleteContext.getByPath("/" + username).get().get();
        FileWrapper deleteToDelete = deleteContext.getByPath(toDeletePath).get().get();
        PublicKeyHash owner = deleteParent.owner();
        PublicKeyHash writerW = deleteToDelete.writer();

        // Run the actual delete — it must throw after the first pointer commit.
        try {
            FileWrapper.deleteChildren(deleteParent, Collections.singleton(deleteToDelete),
                    PathUtil.get("/" + username), deleteContext).get();
            Assert.fail("Expected delete to fail after first pointer commit");
        } catch (ExecutionException expected) { }

        // Enumerate all CHAMP entries committed for writer W
        Set<ByteArrayWrapper> champKeysW = getAllChampKeys(owner, writerW, deleteContext);

        // Enumerate every map key reachable by DFS from the filesystem root
        FileWrapper updatedRoot = deleteContext.getByPath("/" + username).get().get();
        Set<ByteArrayWrapper> reachableKeys = collectReachableMapKeys(updatedRoot,
                deleteContext.crypto.hasher, deleteContext.network);

        // Any key in W's CHAMP not reachable from the filesystem root is an orphan
        Set<ByteArrayWrapper> orphaned = new HashSet<>(champKeysW);
        orphaned.removeAll(reachableKeys);

        Assert.assertTrue("No orphaned CHAMP entries in W's tree after partial delete",
                orphaned.isEmpty());
    }

    private static Set<ByteArrayWrapper> getAllChampKeys(PublicKeyHash owner, PublicKeyHash writer, UserContext ctx) {
        PointerUpdate ptr = ctx.network.mutable.getPointerTarget(owner, writer, ctx.network.dhtClient).join();
        if (!ptr.updated.isPresent())
            return Collections.emptySet();
        WriterData wd = WriterData.getWriterData(owner, (Cid) ptr.updated.get(), ptr.sequence, ctx.network.dhtClient).join().props.get();
        if (!wd.tree.isPresent())
            return Collections.emptySet();
        Set<ByteArrayWrapper> keys = new HashSet<>();
        ChampWrapper.create(owner, (Cid) wd.tree.get(), Optional.empty(),
                k -> Futures.of(k.data),
                ctx.network.dhtClient, ctx.crypto.hasher,
                c -> (CborObject.CborMerkleLink) c).join()
                .applyToAllMappings(owner, pair -> {
                    keys.add(pair.left);
                    return Futures.of(true);
                }).join();
        return keys;
    }

    private static Set<ByteArrayWrapper> collectReachableMapKeys(FileWrapper f, Hasher hasher, NetworkAccess network) {
        Set<ByteArrayWrapper> result = new HashSet<>();
        result.add(new ByteArrayWrapper(f.getPointer().capability.getMapKey()));
        if (f.isDirectory()) {
            try {
                f.getChildren(hasher, network).join()
                        .forEach(child -> result.addAll(collectReachableMapKeys(child, hasher, network)));
            } catch (Exception e) {
                // directory entry exists in listing but its blocks are gone — dead reference, not orphan
            }
        }
        return result;
    }

    public static String randomString() {
        return UUID.randomUUID().toString();
    }

    public static byte[] randomData(int length) {
        byte[] data = new byte[length];
        random.nextBytes(data);
        return data;
    }

    private static Path TMP_DIR = PathUtil.get("test","resources","tmp");

    private static void ensureTmpDir() {
        File dir = TMP_DIR.toFile();
        if (! dir.isDirectory() &&  ! dir.mkdirs())
            throw new IllegalStateException("Could not find or create specified tmp directory "+ TMP_DIR);
    }

    private static Path createTmpFile(String filename) throws IOException {
        ensureTmpDir();
        Path resolve = TMP_DIR.resolve(filename);
        File file = resolve.toFile();
        file.createNewFile();
        file.deleteOnExit();
        return resolve;
    }
}
