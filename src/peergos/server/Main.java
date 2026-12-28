package peergos.server;

import com.webauthn4j.data.client.*;
import io.libp2p.core.PeerId;
import io.libp2p.core.crypto.PrivKey;
import org.eclipse.jetty.server.Server;
import org.peergos.HostBuilder;
import org.peergos.RamAddressBook;
import peergos.server.cli.CLI;
import peergos.server.crypto.hash.ScryptJava;
import peergos.server.login.*;
import peergos.server.messages.*;
import peergos.server.net.LocalApiAuth;
import peergos.server.net.MountConfigHandler;
import peergos.server.net.OnlinePoster;
import peergos.server.net.ProxyChooser;
import peergos.server.net.SyncConfigHandler;
import peergos.server.webdav.MountConfig;
import peergos.server.space.*;
import peergos.server.routing.*;
import peergos.shared.routing.IdentityRouting;
import peergos.shared.routing.IdentityKeys;
import peergos.server.sql.*;
import peergos.server.storage.admin.*;
import peergos.server.storage.auth.*;
import peergos.server.sync.DirectorySync;
import peergos.server.sync.SyncConfig;
import peergos.server.sync.SyncRunner;
import peergos.shared.*;
import peergos.server.corenode.*;
import peergos.server.fuse.*;
import peergos.server.webdav.*;
import peergos.server.mutable.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.password.*;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.MultiAddress;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.io.ipfs.api.JSONParser;
import peergos.shared.login.OfflineAccountStore;
import peergos.shared.login.mfa.*;
import peergos.shared.mutable.*;
import peergos.server.social.*;
import peergos.shared.social.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.storage.controller.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.logging.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static peergos.server.net.SyncConfigHandler.SYNC_CONFIG_FILENAME;

public class Main extends Builder {

    static {
        // Has to happen before the first HttpServer is created anywhere in the process, because the
        // JDK reads these once in a static initialiser. A static block on Main is the earliest point
        // every entry path shares - main() is bypassed by tests, which start servers directly.
        Threads.boundHttpServerExchanges();
    }

    public static final String PEERGOS_PATH = "PEERGOS_PATH";
    public static final Path DEFAULT_PEERGOS_DIR_PATH =
            Paths.get(System.getProperty("user.home"), ".peergos");

    public static final Command.Arg ARG_TRANSACTIONS_SQL_FILE =
        new Command.Arg("transactions-sql-file", "The filename for the transactions datastore", false, "transactions.sql");
    public static final Command.Arg ARG_BAT_STORE =
                    new Command.Arg("bat-store", "The filename for the BAT store (or :memory: for ram based)", true, "bats.sql");
    public static final Command.Arg ARG_PARTITIONED_STATUS =
                    new Command.Arg("partition-status-file", "The filename for the partition status db", true, "partition-status.sql");
    public static final Command.Arg ARG_USE_IPFS =
        new Command.Arg("useIPFS", "Use IPFS for storage or a local disk store if not", false, "true");
    public static final Command.Arg ARG_IPFS_API_ADDRESS =
        new Command.Arg("ipfs-api-address", "IPFS API address", true, "/ip4/127.0.0.1/tcp/5001");
    public static final Command.Arg ARG_IPFS_PROXY_TARGET =
        new Command.Arg("proxy-target", "Proxy target for p2p http requests", false, "/ip4/127.0.0.1/tcp/8003");

    public static final Command.Arg ARG_BOOTSTRAP_NODES = new Command.Arg("ipfs-config-bootstrap-node-list",
            "Comma separated list of IPFS bootstrap nodes.", false, IpfsWrapper.DEFAULT_BOOTSTRAP_LIST);

    public static final Command.Arg ARG_ANNOUNCE_ADDRESSES = new Command.Arg("ipfs-announce-addresses",
            "Comma separated list of extra announce multi-addresses. e.g. a public NAT address with port forwarding: /ip4/$IP/tcp/4001", false);
    public static final Command.Arg ARG_PREVIOUS_IDENTITY_SWARM_PORT = new Command.Arg("ipfs-previous-identity-swarm-port",
            "Also run the identity this server rotated away from, on this port, for servers that still dial it. " +
            "Give it the port the old identity used, and ipfs-swarm-port a new one.", false);
    public static final String PEERGOS_IDENTITY_HASH = "z59vuwzfFDp3ZA8ZpnnmHEuMtyA1q34m3Th49DYXQVJntWpxdGrRqXi";
    /** Every peerid the pki node has had, the current one last. Saved configs naming an earlier one are migrated. */
    public static final List<String> PKI_NODE_IDS = List.of(
            "QmVdFZgHnEgcedCS2G2ZNiEN59LuVrnRm7z3yXtEBv2XiF",
            "12D3KooWECxU4RW4PbhczgwP6dduYBTjT5Bfg2HByR3kiSDEdnUa"
    );
    public static final Command.Arg ARG_HTTP_PROXY = new Command.Arg("http_proxy", "Use a http proxy for all requests, format host:port", false);
    public static final Command.Arg ARG_SERVER_URL = new Command.Arg("server-url", "Address of the remote Peergos or self-hosted server to use in app/proxy mode", false);
    public static final Command.Arg ARG_NATIVE_TWEETNACL_PATH = new Command.Arg("native-tweetnacl-path",
            "Path to write the native TweetNaCl library, e.g. /opt/peergos/libtweetnacl.so. " +
            "If not supplied a temp file is used. If the path is not writable but the file already exists, the existing file is loaded.", false);
    public static final Command.Arg ARG_NATIVE_SQLITE_PATH = new Command.Arg("native-sqlite-path",
            "Path to write the native SQLite library, e.g. /opt/peergos/libsqlitejdbc.so. " +
            "If not supplied a temp file is used. If the path is not writable but the file already exists, the existing file is loaded.", false);

    public static final Command.Arg LISTEN_HOST = new Command.Arg("listen-host", "The hostname/interface to listen on", true, "localhost");
    public static final Command.Arg QUOTA_UPLOAD_LIMIT_SECONDS = new Command.Arg("quota-upload-limit-seconds", "The minimum time period during which a user is allowed to upload their total quota, in seconds. Faster uploads will be rejected.", false, "86400");
    public static final Command.Arg GLOBAL_DOWNLOAD_BANDWIDTH_LIMIT = new Command.Arg("global-download-bandwidth-limit", "The maximum amount of data allowed to be downloaded from this server in bytes per second.", false, "1000000000");
    public static final Command.Arg USER_DOWNLOAD_BANDWIDTH_LIMIT = new Command.Arg("user-download-bandwidth-limit", "The maximum amount of data allowed to be downloaded per user in bytes per second.", false, "100000000");
    public static final Command.Arg GLOBAL_S3_READ_REQUESTS_LIMIT = new Command.Arg("global-s3-read-requests-limit", "The maximum number of S3 read requests allowed from this server per second.", false, "100000");
    public static final Command.Arg USER_S3_READ_REQUESTS_LIMIT = new Command.Arg("user-s3-read-requests-limit", "The maximum number of S3 read requests allowed from this server per user per second.", false, "1000");
    public static final Command.Arg VERSIONED_S3 = new Command.Arg("s3.versioned-bucket", "If the S3 bucket is versioned", false, "false");

    public static Command<IpfsWrapper> IPFS = new Command<>("ipfs",
            "Configure and start IPFS daemon",
            Main::startStandaloneIpfs,
            Arrays.asList(
                    new Command.Arg("IPFS_PATH", "Path to IPFS directory. Defaults to $PEERGOS_PATH/.ipfs, or ~/.peergos/.ipfs", false),
                    ARG_IPFS_API_ADDRESS,
                    new Command.Arg("ipfs-gateway-address", "IPFS Gateway port", false, "/ip4/127.0.0.1/tcp/8080"),
                    new Command.Arg("ipfs-swarm-port", "IPFS Swarm port", false, "4001"),
                    new Command.Arg("ipfs-swarm-addrs", "IPFS Swarm addresses comma separated (overrides ipfs-swarm-port if present) e.g. /ip4/0.0.0.0/tcp/4001", false),
                    ARG_IPFS_PROXY_TARGET,
                    ARG_BOOTSTRAP_NODES,
                    ARG_ANNOUNCE_ADDRESSES,
                    ARG_PREVIOUS_IDENTITY_SWARM_PORT,
                    new Command.Arg("collect-metrics", "Export aggregated metrics", false, "false"),
                    new Command.Arg("metrics.address", "Listen address for serving aggregated metrics", false, "localhost"),
                    new Command.Arg("ipfs.metrics.port", "Port for serving aggregated ipfs metrics", false, "8101"),
                    ServerIdentity.ARG_SERVERIDS_SQL_FILE
                    )
    );


    public static final Command<ServerProcesses> PEERGOS = new Command<>("daemon",
            "The user facing Peergos server",
            Main::startPeergos,
            Stream.concat(Stream.of(
                    new Command.Arg("port", "service port", false, "8000"),
                    new Command.Arg("peergos.identity.hash", "The hash of peergos user's public key, this is used to bootstrap the pki", true, PEERGOS_IDENTITY_HASH),
                    new Command.Arg("pki-node-id", "Ipfs node id of the pki node", true, PKI_NODE_IDS.get(PKI_NODE_IDS.size() - 1)),
                    new Command.Arg("pki.node.ipaddress", "IP address of the pki node", true, "172.104.157.121"),
                    new Command.Arg("pki-require-rotation-approval", "On the pki node: take an account's rotation from an Ed25519 identity only with its home server's approval, given after its login", false, "false"),
                    ARG_IPFS_API_ADDRESS,
                    new Command.Arg("ipfs-gateway-address", "IPFS Gateway address", false, "/ip4/127.0.0.1/tcp/8080"),
                    ARG_IPFS_PROXY_TARGET,
                    ARG_BOOTSTRAP_NODES,
                    ARG_ANNOUNCE_ADDRESSES,
                    ARG_PREVIOUS_IDENTITY_SWARM_PORT,
                    new Command.Arg("pki.node.swarm.port", "Swarm port of the pki node", true, "5001"),
                    LISTEN_HOST,
                    new Command.Arg("public-domain", "The public domain name for this server (required if TLS is managed upstream)", false),
                    ARG_USE_IPFS,
                    ARG_BAT_STORE,
                    ARG_PARTITIONED_STATUS,
                    new Command.Arg("allow-external-secret-links", "Allow external secret links to be served from this server", false),
                    new Command.Arg("allow-external-login", "Allow users from other servers to login through this server", false),
                    new Command.Arg("mutable-pointers-file", "The filename for the mutable pointers datastore", true, "mutable.sql"),
                    new Command.Arg("social-sql-file", "The filename for the follow requests datastore", true, "social.sql"),
                    new Command.Arg("space-requests-sql-file", "The filename for the space requests datastore", true, "space-requests.sql"),
                    new Command.Arg("account-sql-file", "The filename for the login datastore", true, "login.sql"),
                    new Command.Arg("quotas-sql-file", "The filename for the quotas datastore", true, "quotas.sql"),
                    new Command.Arg("space-usage-sql-file", "The filename for the space usage datastore", true, "space-usage.sql"),
                    new Command.Arg("link-counts-sql-file", "The filename for the secret link counts datastore", true, "link-counts.sql"),
                    new Command.Arg("server-messages-sql-file", "The filename for the server messages datastore", true, "server-messages.sql"),
                    ARG_TRANSACTIONS_SQL_FILE,
                    QUOTA_UPLOAD_LIMIT_SECONDS,
                    GLOBAL_DOWNLOAD_BANDWIDTH_LIMIT,
                    GLOBAL_S3_READ_REQUESTS_LIMIT,
                    USER_DOWNLOAD_BANDWIDTH_LIMIT,
                    USER_S3_READ_REQUESTS_LIMIT,
                    VERSIONED_S3,
                    ServerIdentity.ARG_SERVERIDS_SQL_FILE,
                    new Command.Arg("enable-gc", "Enable the blockstore garbage collector", false, "true"),
                    new Command.Arg("gc.period.millis", "Garbage collect frequency in millis (default 12h)", false, "43200000"),
                    new Command.Arg("webroot", "the path to the directory to serve as the web root", false),
                    new Command.Arg("default-quota", "default maximum storage per user", false, Long.toString(1024L * 1024 * 1024)),
                    new Command.Arg("admin-usernames", "A comma separated list of usernames who can approve local space requests", false),
                    new Command.Arg("mirror.node.id", "Mirror a server's data locally", false),
                    new Command.Arg("mirror.username", "Mirror a user's data locally", false),
                    new Command.Arg("mirror.bat", "BatWithId to enable mirroring a user's private data", false),
                    new Command.Arg("mirror-pki", "Keep a local copy of the whole PKI, otherwise look users up on the PKI node", true, "true"),
                    new Command.Arg("login-keypair", "The keypair used to mirror the login data for a user (use with 'mirror.username' arg)", false),
                    new Command.Arg("public-server", "Are we a public server? (allow http GETs to API)", false, "false"),
                    new Command.Arg("run-gateway", "Run a local Peergos gateway", false),
                    new Command.Arg("gateway-port", "Port to run a local gateway on", false, "9000"),
                    new Command.Arg("unlisted-usernames", "List of usernames removed from the auto-complete", false),
                    new Command.Arg("app-dev-target", "URL for app assets for localhost app development", false),
                    new Command.Arg("collect-metrics", "Export aggregated metrics", false, "false"),
                    new Command.Arg("metrics.address", "Listen address for serving aggregated metrics", false, "localhost"),
                    new Command.Arg("metrics.port", "Port for serving aggregated metrics", false, "8001"),
                    new Command.Arg("ipfs.metrics.port", "Port for serving aggregated ipfs metrics", false),
                    ARG_NATIVE_TWEETNACL_PATH,
                    ARG_NATIVE_SQLITE_PATH
            ), RoutingService.ARGS.stream()).collect(Collectors.toList())
    );

    private static Args bootstrap(Args args) {
        try {
            // This means creating a pki keypair and publishing the public key
            Crypto crypto = initCrypto();
            // setup peergos user and pki keys
            String peergosPassword = args.getArg("peergos.password");
            String pkiUsername = "peergos";
            UserWithRoot peergos = UserUtil.generateUser(pkiUsername, peergosPassword, crypto, SecretGenerationAlgorithm.getDefaultWithoutExtraSalt()).get();

            boolean useIPFS = args.getBoolean("useIPFS");
            ContentAddressedStorage dht = useIPFS ?
                    new ContentAddressedStorage.HTTP(Builder.buildIpfsApi(args), false, crypto.hasher) :
                    new FileContentAddressedStorage(blockstorePath(args), new Cid(1, Cid.Codec.LibP2pKey, Multihash.Type.sha2_256, RAMStorage.hash("FileStorage".getBytes())),
                            JdbcTransactionStore.build(getDBConnector(args, "transactions-sql-file"), new SqliteCommands()),
                            (a, b, c, d) -> Futures.of(true), PartitionStatus.DONE, crypto.hasher);

            SigningKeyPair peergosIdentityKeys = peergos.getUser();
            PublicKeyHash peergosPublicHash = ContentAddressedStorage.hashKey(peergosIdentityKeys.publicSigningKey);

            String pkiPassword = args.getArg("pki.keygen.password");

            if (peergosPassword.equals(pkiPassword))
                throw new IllegalStateException("Pki password and peergos password must be different!!");
            SigningKeyPair pkiKeys = UserUtil.generateUser(pkiUsername, pkiPassword, crypto, SecretGenerationAlgorithm.getDefaultWithoutExtraSalt()).get().getUser();
            IpfsTransaction.call(peergosPublicHash,
                    tid -> dht.putSigningKey(peergosIdentityKeys.secretSigningKey.signMessage(
                            pkiKeys.publicSigningKey.serialize(), SigningDomain.SIGNING_KEY).join(),
                            peergosPublicHash,
                            pkiKeys.publicSigningKey, tid), dht).get();

            String pkiKeyfilePassword = args.getArg("pki.keyfile.password");
            Cborable cipherTextCbor = PasswordProtected.encryptWithPassword(pkiKeys.secretSigningKey.toCbor().toByteArray(),
                    pkiKeyfilePassword,
                    crypto.hasher,
                    crypto.symmetricProvider,
                    crypto.random);
            Files.write(args.fromPeergosDir("pki.secret.key.path"), cipherTextCbor.serialize());
            Files.write(args.fromPeergosDir("pki.public.key.path"), pkiKeys.publicSigningKey.toCbor().toByteArray());
            return args.setIfAbsent("peergos.identity.hash", peergosPublicHash.toString());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static final void poststrap(Args args) {
        try {
            // The final step of bootstrapping a new peergos network, which must be run once after network bootstrap
            // This means signing up the peergos user, and adding the pki public key to the peergos user
            Crypto crypto = initCrypto();
            // recreate peergos user and pki keys
            String password = args.getArg("peergos.password");
            String pkiUsername = "peergos";

            PublicSigningKey pkiPublic =
                    PublicSigningKey.fromByteArray(
                            Files.readAllBytes(args.fromPeergosDir("pki.public.key.path")));
            PublicKeyHash pkiPublicHash = ContentAddressedStorage.hashKey(pkiPublic);
            int webPort = args.getInt("port");
            Optional<String> basicAuth = args.getOptionalArg("basic-auth")
                    .map(a -> "Basic " + Base64.getEncoder().encodeToString(a.getBytes()));
            NetworkAccess network = Builder.buildJavaNetworkAccess(new URL("http://localhost:" + webPort),
                    false, basicAuth, Optional.empty(), Optional.empty()).get();
            String pkiFilePassword = args.getArg("pki.keyfile.password");
            SecretSigningKey pkiSecret =
                    SecretSigningKey.fromCbor(CborObject.fromByteArray(PasswordProtected.decryptWithPassword(
                            CborObject.fromByteArray(Files.readAllBytes(args.fromPeergosDir("pki.secret.key.path"))),
                            pkiFilePassword, crypto.hasher, crypto.symmetricProvider, crypto.random)));

            // sign up peergos user
            SecretGenerationAlgorithm algorithm = SecretGenerationAlgorithm.getDefaultWithoutExtraSalt();
            LocalDate expiry = LocalDate.now().plusMonths(2);
            UserContext context = UserContext.signUpGeneral(pkiUsername, password, "", Optional.empty(),
                    id -> {}, Optional.empty(), expiry, network, crypto, algorithm, x -> {}).join();
            Optional<PublicKeyHash> existingPkiKey = context.getNamedKey("pki").get();
            if (!existingPkiKey.isPresent() || existingPkiKey.get().equals(pkiPublicHash)) {
                SigningPrivateKeyAndPublicHash pkiKeyPair = new SigningPrivateKeyAndPublicHash(pkiPublicHash, pkiSecret);

                // write pki public key to ipfs
                IpfsTransaction.call(context.signer.publicKeyHash,
                        tid -> network.dhtClient.putSigningKey(context.signer.secret
                                .signMessage(pkiPublic.serialize(), SigningDomain.SIGNING_KEY).join(), context.signer.publicKeyHash, pkiPublic, tid),
                        network.dhtClient).join();
                context.addNamedOwnedKeyAndCommit("pki", pkiKeyPair).join();
            }
            System.out.println("Peergos user identity hash: " + context.signer.publicKeyHash);
            // Create /peergos/releases and make it public
            Optional<FileWrapper> releaseDir = context.getByPath(PathUtil.get(pkiUsername, "releases")).join();
            if (! releaseDir.isPresent()) {
                context.getUserRoot().join().mkdir("releases", network, false,
                        Optional.empty(), crypto).join();
                FileWrapper releases = context.getByPath(PathUtil.get(pkiUsername, "releases")).join().get();
                context.makePublic(releases).join();
            }

            // Create /peergos/app-gallery and make it public
            String appGalleryFolderName = "recommended-apps";
            Optional<FileWrapper> appGalleryDir = context.getByPath(PathUtil.get(pkiUsername, appGalleryFolderName)).join();
            if (! appGalleryDir.isPresent()) {
                context.getUserRoot().join().mkdir(appGalleryFolderName, network, false,
                        Optional.empty(), crypto).join();
                FileWrapper appGalleryFolder = context.getByPath(PathUtil.get(pkiUsername, appGalleryFolderName)).join().get();
                String contents = "<html></html>";
                byte[] data = contents.getBytes();
                appGalleryFolder = appGalleryFolder.uploadFileJS("index.html", new AsyncReader.ArrayBacked(data), 0,data.length, false,
                        appGalleryFolder.mirrorBatId(), network, crypto, l -> {}, context.getTransactionService(), f -> Futures.of(false)).join();
                context.makePublic(appGalleryFolder).join();
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static final Command<ServerProcesses> PKI_INIT = new Command<>("pki-init",
            "Bootstrap and start the Peergos PKI Server",
            args -> {
                try {
                    Crypto crypto = initCrypto();
                    PublicSigningKey.addProvider(PublicSigningKey.Type.Ed25519, crypto.signer);

                    IpfsWrapper ipfs = null;
                    boolean useIPFS = args.getBoolean("useIPFS");
                    if (useIPFS) {
                        ipfs = startIpfs(args);
                    }

                    args = bootstrap(args);

                    SqlSupplier sqlCommands = getSqlCommands(args);
                    BatCave batStore = new JdbcBatCave(getDBConnector(args, "bat-store"), sqlCommands);
                    BlockRequestAuthoriser blockRequestAuthoriser = Builder.blockAuthoriser(args, batStore, crypto.hasher);
                    PartitionStatus partitionStatus = new JdbcPartitionStatus(getDBConnector(args, "partition-status-file"), sqlCommands);
                    Multihash pkiIpfsNodeId = useIPFS ?
                            new ContentAddressedStorage.HTTP(Builder.buildIpfsApi(args), false, crypto.hasher).id().join() :
                            new FileContentAddressedStorage(blockstorePath(args), new Cid(1, Cid.Codec.LibP2pKey, Multihash.Type.sha2_256, RAMStorage.hash("FileStorage".getBytes())),
                                    JdbcTransactionStore.build(getDBConnector(args, "transactions-sql-file"), new SqliteCommands()),
                                    blockRequestAuthoriser, partitionStatus, crypto.hasher).id().get();

                    if (ipfs != null)
                        ipfs.stop();
                    args = args.setIfAbsent("pki-node-id", pkiIpfsNodeId.toString());
                    if (useIPFS) {
                        boolean saveConfigFile = !args.hasArg("ipfs.identity.peerid");
                        args = args.setArg("ipfs.identity.peerid", ipfs.ipfsConfigParams.identity.get().peerId.toBase58());
                        args = args.setArg("ipfs.identity.priv-key", Base64.getEncoder().encodeToString(ipfs.ipfsConfigParams.identity.get().privKeyProtobuf));
                        if (saveConfigFile) {
                            args.saveToFile();
                        }
                    }

                    ServerProcesses daemon = PEERGOS.main(args.with("partition-blockstore", "false"));
                    poststrap(args);
                    return daemon;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            },
            Arrays.asList(
                    new Command.Arg("listen-host", "The hostname/interface to listen on", true, "localhost"),
                    new Command.Arg("port", "The port for the local non tls server to listen on", true, "8000"),
                    new Command.Arg("useIPFS", "Whether to use IPFS or a local datastore", true, "false"),
                    new Command.Arg("legacy-raw-blocks-file", "The filename for the list of legacy raw blocks (or :memory: for ram based)", true, "legacyraw.sql"),
                    new Command.Arg("bat-store", "The filename for the BAT store (or :memory: for ram based)", true, "bats.sql"),
                    new Command.Arg("mutable-pointers-file", "The filename for the mutable pointers (or :memory: for ram based)", true, "mutable.sql"),
                    new Command.Arg("social-sql-file", "The filename for the follow requests (or :memory: for ram based)", true, "social.sql"),
                    new Command.Arg("transactions-sql-file", "The filename for the open transactions datastore", true, "transactions.sql"),
                    ServerIdentity.ARG_SERVERIDS_SQL_FILE,
                    new Command.Arg("space-requests-sql-file", "The filename for the space requests datastore", true, "space-requests.sql"),
                    new Command.Arg("account-sql-file", "The filename for the login datastore", true, "login.sql"),
                    new Command.Arg("space-usage-sql-file", "The filename for the space usage datastore", true, "space-usage.sql"),
                    new Command.Arg("link-counts-sql-file", "The filename for the secret link counts datastore", true, "link-counts.sql"),
                    new Command.Arg("ipfs-api-address", "ipfs api port", true, "/ip4/127.0.0.1/tcp/5001"),
                    new Command.Arg("ipfs-gateway-address", "ipfs gateway port", true, "/ip4/127.0.0.1/tcp/8080"),
                    ARG_PARTITIONED_STATUS,
                    ARG_IPFS_PROXY_TARGET,
                    new Command.Arg("pki.secret.key.path", "The path to the pki secret key file", true, "test.pki.secret.key"),
                    new Command.Arg("pki.public.key.path", "The path to the pki public key file", true, "test.pki.public.key"),
                    // Secret parameters
                    new Command.Arg("peergos.password", "The password for the 'peergos' user", true),
                    new Command.Arg("pki.keygen.password", "The password to generate the pki key from", true),
                    new Command.Arg("pki.keyfile.password", "The password protecting the pki keyfile", true)
            )
    );

    public static final Command<Boolean> STOP = new Command<>("stop",
            "Stop any running Peergos instance",
            args -> {
                try {
                    int port = args.getInt("port");
                    LocalApiAuth.post(port, args.getPeergosDir(), Constants.STOP);
                    return true;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            },
            Arrays.asList()
    );

    public static final Command<ServerProcesses> PKI = new Command<>("pki",
            "Start the Peergos PKI Server that has already been bootstrapped",
            args -> {
                try {
                    Crypto crypto = initCrypto();
                    PublicSigningKey.addProvider(PublicSigningKey.Type.Ed25519, crypto.signer);

                    IpfsWrapper ipfs = null;
                    boolean useIPFS = args.getBoolean("useIPFS");
                    if (useIPFS) {
                        ipfs = startIpfs(args);
                    }

                    Supplier<Connection> transactionDb = getDBConnector(args, "transactions-sql-file");
                    SqliteCommands sqlCommands = new SqliteCommands();
                    JdbcTransactionStore transactions = JdbcTransactionStore.build(transactionDb, sqlCommands);
                    BatCave batStore = new JdbcBatCave(getDBConnector(args, "bat-store", transactionDb), sqlCommands);
                    BlockRequestAuthoriser authoriser = Builder.blockAuthoriser(args, batStore, crypto.hasher);
                    PartitionStatus partitionStatus = new JdbcPartitionStatus(getDBConnector(args, "partition-status-file", transactionDb), sqlCommands);

                    if (S3Config.useS3(args))
                        throw new IllegalStateException("S3 not supported for PKI!");
                    ContentAddressedStorage storage = useIPFS ?
                            new ContentAddressedStorage.HTTP(Builder.buildIpfsApi(args), false, crypto.hasher) :
                            new FileContentAddressedStorage(blockstorePath(args), new Cid(1, Cid.Codec.LibP2pKey, Multihash.Type.sha2_256, RAMStorage.hash("FileStorage".getBytes())),
                                    transactions, authoriser, partitionStatus, crypto.hasher);
                    Multihash pkiIpfsNodeId = storage.id().get();

                    if (ipfs != null)
                        ipfs.stop();
                    args = args.setIfAbsent("pki-node-id", pkiIpfsNodeId.toString());
                    return PEERGOS.main(args);
                } catch (Exception e) {
                    throw new RuntimeException(e.getMessage(), e);
                }
            },
            Arrays.asList(
                    new Command.Arg("peergos.identity.hash", "The identity of the 'peergos' user which hosts the pki", true),
                    LISTEN_HOST,
                    new Command.Arg("port", "The port for the local non tls server to listen on", true, "8000"),
                    new Command.Arg("useIPFS", "Whether to use IPFS or a local datastore", true, "false"),
                    new Command.Arg("legacy-raw-blocks-file", "The filename for the list of legacy raw blocks (or :memory: for ram based)", true, "legacyraw.sql"),
                    new Command.Arg("bat-store", "The filename for the BAT store (or :memory: for ram based)", true, "bats.sql"),
                    new Command.Arg("mutable-pointers-file", "The filename for the mutable pointers (or :memory: for ram based)", true, "mutable.sql"),
                    new Command.Arg("social-sql-file", "The filename for the follow requests (or :memory: for ram based)", true, "social.sql"),
                    new Command.Arg("transactions-sql-file", "The filename for the open transactions datastore", true, "transactions.sql"),
                    ServerIdentity.ARG_SERVERIDS_SQL_FILE,
                    new Command.Arg("space-requests-sql-file", "The filename for the space requests datastore", true, "space-requests.sql"),
                    new Command.Arg("space-usage-sql-file", "The filename for the space usage datastore", true, "space-usage.sql"),
                    new Command.Arg("link-counts-sql-file", "The filename for the secret link counts datastore", true, "link-counts.sql"),
                    ARG_IPFS_API_ADDRESS,
                    new Command.Arg("ipfs-gateway-address", "ipfs gateway port", true, "/ip4/127.0.0.1/tcp/8080"),
                    ARG_PARTITIONED_STATUS,
                    ARG_IPFS_PROXY_TARGET,
                    ARG_PREVIOUS_IDENTITY_SWARM_PORT,
                    new Command.Arg("pki.secret.key.path", "The path to the pki secret key file", true, "test.pki.secret.key"),
                    new Command.Arg("pki.public.key.path", "The path to the pki public key file", true, "test.pki.public.key"),
                    // Secret parameters
                    new Command.Arg("pki.keyfile.password", "The password protecting the pki keyfile", true)
            )
    );

    public static final Command<Boolean> PKI_ROTATE = new Command<>("pki-rotate",
            "Replace the pki key with a hybrid one, then the peergos identity with an SLH-DSA one.\n" +
                    "            Stop the pki server first, run this on its machine, then restart the pki server, which\n" +
                    "            uses the new keyfile. It asks for the peergos user's password. A rerun after an\n" +
                    "            interruption carries on.",
            args -> {
                try {
                    Console console = System.console();
                    if (console == null)
                        throw new IllegalStateException("pki-rotate is interactive: run it from a terminal");
                    Crypto crypto = initCrypto();
                    PublicSigningKey.addProvider(PublicSigningKey.Type.Ed25519, crypto.signer);
                    if (PkiRotation.swapStarted(args)) {
                        // the rotation itself was done
                        PkiRotation.useNewKeyfiles(args);
                        System.out.println("Done: the keyfiles of a rotation that had finished are now in place. Restart the pki server.");
                        System.exit(0);
                    }
                    // checks the keyfile password before anything else
                    PkiRotation.currentKey(args, crypto);
                    String peergosPassword = new String(console.readPassword("Password of the peergos user: "));
                    SigningKeyPair newKey = PkiRotation.newKey(args, crypto);

                    // our own server is the one that may start part way through a rotation
                    PkiRotation.rotating = true;
                    // only reachable from here meanwhile, so nothing else writes
                    Args localOnly = args.with("listen-host", "localhost")
                            .with("ipfs-swarm-addrs", "/ip4/127.0.0.1/tcp/" + args.getArg("ipfs-swarm-port", "4001"))
                            .removeArg(ARG_PREVIOUS_IDENTITY_SWARM_PORT.name);
                    ServerProcesses server = PKI.main(localOnly);
                    IpfsCoreNode pki = server.pki.orElseThrow(() -> new IllegalStateException("This isn't the pki server"));
                    NetworkAccess network = Builder.buildJavaNetworkAccess(new URL("http://localhost:" + args.getInt("port")),
                            false, Optional.empty(), Optional.empty()).join();
                    PkiRotation.rotate(pki, newKey, peergosPassword,
                            req -> Futures.errored(new IllegalStateException("The peergos user has a second factor, which pki-rotate can't answer")),
                            network, crypto, System.out::println);
                    PkiRotation.useNewKeyfiles(args);
                    System.out.println("Done. Restart the pki server, which now uses the new keyfile. The old one is kept with the suffix "
                            + PkiRotation.OLD_SUFFIX + ". Servers keep the configured peergos.identity.hash and follow the chain from it.");
                    System.exit(0);
                    return true;
                } catch (Exception e) {
                    throw new RuntimeException(e.getMessage(), e);
                }
            },
            PKI.params
    );

    public static final Command<FuseProcess> FUSE = new Command<>("fuse",
            "Mount a Peergos user's filesystem natively\n"+
                    "            Password can be set via an environment variable.",
            Main::startFuse,
            Stream.of(
                    new Command.Arg("username", "Peergos username", true),
                    new Command.Arg("PEERGOS_PASSWORD", "Peergos password", true),
                    new Command.Arg("peergos-url", "Peergos service address", false, "https://peergos.net"),
                    new Command.Arg("mountPoint", "The directory to mount the Peergos filesystem in", true, "peergos")
            ).collect(Collectors.toList())
    );

    public static final Command<Server> WEBDAV = new Command<>("webdav",
            "Provide a webdav bridge to a Peergos user's filesystem\n" +
                    "            Passwords can be set via environment variables.",
            WebdavServer::start,
            Stream.of(
                    new Command.Arg("username", "Peergos username", true),
                    new Command.Arg("PEERGOS_PASSWORD", "Peergos password", true),
                    new Command.Arg("webdav.username", "Webdav username", true),
                    new Command.Arg("PEERGOS_WEBDAV_PASSWORD", "Webdav password", true),
                    new Command.Arg("webdav.authorization.scheme", "The auth scheme used in the HTTP Authorization request header. Options are: basic or digest", false, "digest"),
                    new Command.Arg("webdav.port", "The listen port for the webdav endpoint", false, "8090"),
                    new Command.Arg("peergos-url", "Peergos service address", false, "https://peergos.net")
            ).collect(Collectors.toList())
    );

    public static final Command<Boolean> SYNC_DIR = new Command<>("dir",
            "Sync a local folder to and from a Peergos folder",
            DirectorySync::syncDir,
            Stream.of(
                    new Command.Arg("links", "Writable links (path only) to Peergos directories (comma separated)", true),
                    new Command.Arg("peergos-url", "Peergos service address", false, "https://peergos.net"),
                    new Command.Arg("local-dirs", "The directories to sync to and from Peergos (comma separated)", true),
                    new Command.Arg("max-parallelism", "The maximum parallelism to download files with", false, "32"),
                    new Command.Arg("block-cache-size-bytes", "The size of the local block cache, e.g. 5g", false, "1g"),
                    new Command.Arg("run-once", "Only sync the directory once", false),
                    ARG_HTTP_PROXY
            ).collect(Collectors.toList())
    );

    public static final Command<Boolean> SYNC_INIT = new Command<>("init",
            "Setup a peergos folder for syncing and get required arguments for 'sync dir' command",
            DirectorySync::init,
            Stream.of(
                    new Command.Arg("peergos-url", "Peergos service address", false, "https://peergos.net"),
                    ARG_HTTP_PROXY
            ).collect(Collectors.toList())
    );

    public static final Command<Boolean> SYNC = new Command<>("sync",
            "Sync a local folder to a Peergos folder",
            args -> {
                System.out.println("Run sync init first, then sync dir with the resulting arguments");
                return null;
            },
            Collections.emptyList(),
            Arrays.asList(SYNC_INIT, SYNC_DIR)
    );

    public static final Command<InstanceAdmin.VersionInfo> VERSION = new Command<>("version",
            "Print the Peergos version",
            a -> {
                InstanceAdmin.VersionInfo version = new InstanceAdmin.VersionInfo(UserService.CURRENT_VERSION, Admin.getSourceVersion());
                System.out.println("Version: " + version);
                return version;
            },
            Collections.emptyList()
    );

    public static final Command<PublicGateway> GATEWAY = new Command<>("gateway",
            "Serve websites directly from Peergos",
            Main::startGateway,
            Stream.of(
                    new Command.Arg("port", "service port", false, "9000"),
                    new Command.Arg("peergos-url", "Address of the Peergos server to connect to", false, "http://localhost:8000"),
                    new Command.Arg("domain-suffix", "Domain suffix to accept", false, ".peergos.localhost:9000"),
                    new Command.Arg("listen-host", "Domain name to bind to", false, "localhost"),
                    new Command.Arg("public-server", "Are we a public server? (allow http GETs to API)", false, "false"),
                    new Command.Arg("collect-metrics", "Export aggregated metrics", false, "false"),
                    new Command.Arg("metrics.address", "Listen address for serving aggregated metrics", false, "localhost"),
                    new Command.Arg("metrics.port", "Port for serving aggregated metrics", false, "8001")
            ).collect(Collectors.toList())
    );

    public static final Command<Boolean> SHELL = new Command<>("shell",
            "An interactive command-line-interface to a Peergos server.",
            Main::startShell,
            Stream.of(
                    new Command.Arg("username", "Peergos username", false),
                    new Command.Arg("PEERGOS_PASSWORD", "Peergos password", false),
                    new Command.Arg("peergos-url", "Address of the Peergos server", false),
                    ARG_HTTP_PROXY
            ).collect(Collectors.toList())
    );

    public static final Command<Boolean> MIGRATE_FORCE = new Command<>("force",
            "Move a Peergos account to this server without their home server, which must be unreachable.\n" +
            "            This requires the user to already be mirrored here, and to have quota on this server.",
            Migrate::forceMigrate,
            Stream.of(
                      new Command.Arg("peergos-url", "Address of the Peergos server to migrate to", false, "http://localhost:8000")
            ).collect(Collectors.toList())
    );

    public static final Command<Boolean> MIGRATE = new Command<>("migrate",
            "Move a Peergos account to this server.",
            Main::migrate,
            Stream.of(
                      new Command.Arg("peergos-url", "Address of the Peergos server to migrate to", false, "http://localhost:8000")
            ).collect(Collectors.toList()),
            Arrays.asList(MIGRATE_FORCE)
    );

    public static final Command<Boolean> HOME = new Command<>("update-home-server-id",
            "Update the home server id for a user",
            a -> {
                try {
                    Crypto crypto = Main.initCrypto();
                    NetworkAccess network = Builder.buildJavaNetworkAccess(new URL(a.getArg("peergos-url")),
                            true, Optional.of("Peergos-" + UserService.CURRENT_VERSION + "-home"), Optional.empty()).join();
                    String username = a.getArg("username");
                    Console console = System.console();
                    String password = new String(console.readPassword("Enter password for " + username + ":"));
                    UserContext context = UserContext.signIn(username, password, Main::getMfaResponseCLI, network, crypto).join();
                    boolean updated = context.ensureCurrentHost().join();
                    if (updated)
                        System.out.println("Updated home server id successfully!");
                    else
                        System.out.println("Home server id already uptodate!");
                    return true;
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            },
            Stream.of(
                    new Command.Arg("peergos-url", "Address of the user's home server", false, "https://peergos.net"),
                    new Command.Arg("username", "Your Peergos username", true)
            ).collect(Collectors.toList())
    );

    public static final Command<Boolean> LINK_IDENTITY = new Command<>("link",
            "Link your Peergos identity to an account on another service.",
            a -> {
                try {
                    Crypto crypto = Main.initCrypto();
                    String peergosUrl = a.getArg("peergos-url");
                    URL api = new URL(peergosUrl);
                    NetworkAccess network = Builder.buildJavaNetworkAccess(api, peergosUrl.startsWith("https"), Optional.empty(), Optional.empty()).join();
                    LinkIdentity.link(a, network, crypto);
                    return true;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            },
            Stream.of(
                      new Command.Arg("peergos-url", "Address of the Peergos server", false, "http://localhost:8000"),
                      new Command.Arg("username", "Your Peergos username", true),
                      new Command.Arg("service", "The other service, e.g. Twitter", true),
                      new Command.Arg("service-username", "Your username on the other service", true),
                      new Command.Arg("publish", "Whether the identity proof file should be made public", false, "false"),
                      new Command.Arg("encrypted", "Whether the identity proof should be private", false, "false")
            ).collect(Collectors.toList())
    );

    public static final Command<Boolean> VERIFY_IDENTITY = new Command<>("verify",
            "Verify an identity link post from another service.",
            a -> {
                try {
                    Main.initCrypto();
                    String peergosUrl = a.getArg("peergos-url");
                    URL api = new URL(peergosUrl);
                    NetworkAccess network = Builder.buildJavaNetworkAccess(api, peergosUrl.startsWith("https"), Optional.empty(), Optional.empty()).join();
                    LinkIdentity.verify(a, network);
                    return true;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            },
            Stream.of(
                      new Command.Arg("peergos-url", "Address of the Peergos server", false, "http://localhost:8000"),
                      new Command.Arg("username", "Your Peergos username", true),
                      new Command.Arg("service", "The other service, e.g. Twitter", true),
                      new Command.Arg("service-username", "Your username on the other service", true),
                      new Command.Arg("signature", "The signature of the link included in the post", true)
                              ).collect(Collectors.toList())
    );

    public static final Command<Void> IDENTITY = new Command<>("identity",
            "Create or verify an identity proof",
            args -> {
                System.out.println("Run with -help to show options");
                return null;
            },
            Collections.emptyList(),
            Arrays.asList(
                    LINK_IDENTITY,
                    VERIFY_IDENTITY
            )
    );

    public static final Command<Void> PROXY = new Command<>("proxy",
            "Run a local proxy to a peergos server. \n" +
                    "            This allows you to get the security and caching benefits of localhost, \n" +
                    "            without running a daemon which exposes your IP address. ",
            a -> {
                try {
                    SqliteJdbcNativeLoader.load(a.getOptionalArg("native-sqlite-path").map(Paths::get));
                    Optional<Path> nativeLibPath = a.getOptionalArg("native-tweetnacl-path").map(Paths::get);
                    Crypto crypto = initCrypto(new ScryptJava(), nativeLibPath);
                    PublicSigningKey.addProvider(PublicSigningKey.Type.Ed25519, crypto.signer);
                    JvmThumbnailer.initJava(a);
                    URL target = new URL(getAppServerUrl(a));
                    Optional<ProxySelector> proxy = ProxyChooser.build(a);
                    if (proxy.isPresent())
                        System.out.println("Using http proxy " + proxy.get());
                    JavaPoster poster = new JavaPoster(target,
                            // a LAN server is usually a private one, which only accepts POSTs
                            ! isPrivateServer(target.getHost()),
                            Optional.empty(),
                            Optional.of("Peergos-" + UserService.CURRENT_VERSION + "-proxy"),
                            proxy);
                    ScryptJava hasher = new ScryptJava();
                    ContentAddressedStorage remote = NetworkAccess.buildLocalDht(poster, true, hasher);
                    // The server's ids and block store properties come from disk after the first run:
                    // nothing waits on the server before the page can load, and the page still loads,
                    // and a cached sign-in still works, when the server cannot be reached.
                    ContentAddressedStorage localDht = new RememberedServerInfo(remote, a.getPeergosDir().resolve(RememberedServerInfo.FILENAME), target.getAuthority());
                    CoreNode core = NetworkAccess.buildDirectCorenode(poster);
                    ContentAddressedStorage s3 = NetworkAccess.buildDirectS3Blockstore(localDht, core, poster, true, hasher).join();
                    MutablePointersProxy httpMutable = new HttpMutablePointers(poster, poster);
                    // Asked of the server itself, not the remembered answer, so the offline caches
                    // stay in use until it really answers again.
                    OnlineState online = new OnlineState(() -> remote.ids().thenApply(x -> true).exceptionally(t -> false));
                    online.check(); // so that it is known by the time somebody signs in
                    OnlinePoster onlinePoster = new OnlinePoster(poster, online);
                    Account account = new HttpAccount(onlinePoster, onlinePoster);

                    SocialNetworkProxy httpSocial = new HttpSocialNetwork(onlinePoster, onlinePoster);
                    SpaceUsageProxy httpUsage = new HttpSpaceUsage(onlinePoster, onlinePoster);
                    ServerMessager serverMessager = new ServerMessager.HTTP(onlinePoster);
                    BatCave batCave = new HttpBatCave(onlinePoster, onlinePoster);
                    HttpInstanceAdmin admin = new LocalVersionInstanceAdmin(onlinePoster);

                    FileBlockCache lruCache = new FileBlockCache(a.getPeergosDir().resolve(Paths.get("blocks", "cache")),
                            10*1024*1024*1024L);
                    Path offlineDir = a.getPeergosDir().resolve(Paths.get("blocks", "offline"));
                    PinnedBlockCache blockCache = new PinnedBlockCache(lruCache,
                            new FileBlockCache(offlineDir.resolve("blocks"), Long.MAX_VALUE, false));
                    ContentAddressedStorage locallyCachedStorage = new UnauthedCachingStorage(s3, blockCache, crypto.hasher);
                    DirectOnlyStorage withoutS3 = new DirectOnlyStorage(locallyCachedStorage);

                    Supplier<Connection> dbConnector = Builder.getDBConnector(a, "mutable-pointers-cache");
                    JdbcIpnsAndSocial rawPointers = Builder.buildRawPointers(a, dbConnector);
                    OfflinePointerCache pointerCache = new OfflinePointerCache(httpMutable, new JdbcPointerCache(rawPointers, locallyCachedStorage), online);
                    OfflinePinner offlinePinner = new OfflinePinner(blockCache, offlineDir, locallyCachedStorage, pointerCache, crypto.hasher);
                    offlinePinner.start(5 * 60_000L);

                    SqlSupplier commands = Builder.getSqlCommands(a);
                    OfflineCorenode offlineCorenode = new OfflineCorenode(core, new JdbcPkiCache(Builder.getDBConnector(a, "pki-cache-sql-file", dbConnector), commands), online);

                    int port = a.getInt("port");
                    Origin origin = new Origin("http://localhost:" + port);
                    JdbcAccount localAccount = new JdbcAccount(Builder.getDBConnector(a, "account-cache-sql-file", dbConnector), commands, origin, "localhost");
                    OfflineAccountStore offlineAccounts = new OfflineAccountStore(account, localAccount, online);

                    OfflineBatCache offlineBats = new OfflineBatCache(batCave, new JdbcBatCave(Builder.getDBConnector(a, "bat-cache-sql-file", dbConnector), commands));

                    Path peergosDir = a.getPeergosDir();
                    Path jsonSyncConfig = peergosDir.resolve(SYNC_CONFIG_FILENAME);
                    SyncConfig syncConfig = Files.exists(jsonSyncConfig) ?
                            SyncConfig.fromJson((Map<String, Object>) JSONParser.parse(Files.readString(jsonSyncConfig))) :
                            SyncConfig.fromArgs(a);

                    SyncRunner.ThreadBased syncer = new SyncRunner.ThreadBased(a, withoutS3, pointerCache, offlineCorenode, crypto);
                    boolean flatpak = a.hasArg("flatpak");
                    if (flatpak)
                        HostDirChooser.Flatpak.cleanupPortalOverrides();
                    Either<HostDirEnumerator, HostDirChooser> syncDirChooser = flatpak ?
                            Either.b(new HostDirChooser.Flatpak()) :
                            Either.a(new HostDirEnumerator.Java());

                    SyncProperties sync = new SyncProperties(syncConfig, peergosDir, syncer, syncDirChooser);
                    Path jsonMountConfig = peergosDir.resolve(MountConfig.FILENAME);
                    MountConfig mountConfig = jsonMountConfig.toFile().exists() ?
                            MountConfig.fromJson((Map<String, Object>) JSONParser.parse(Files.readString(jsonMountConfig))) :
                            MountConfig.disabled();
                    MountProperties mountProps = new MountProperties(mountConfig, peergosDir, getAppServerUrl(a));
                    LocalAppStorage pageStorage = new LocalAppStorage(withoutS3, hasher);
                    UserService server = new UserService(pageStorage, offlineBats, crypto, offlineCorenode, offlineAccounts,
                            httpSocial, pageStorage.afterWrites(pointerCache), admin, httpUsage, serverMessager, new IdentityRouting.HTTP(poster), null, Optional.of(sync),
                            Optional.of(new UserService.LocalAppProperties(peergosDir, getAppServerUrl(a))),
                            Optional.of(new MountConfigHandler(mountProps)), Optional.of(offlinePinner));

                    InetSocketAddress localAPIAddress = new InetSocketAddress("localhost", port);
                    List<String> appSubdomains = Arrays.asList("markup-viewer,calendar,address-book,code-editor,pdf".split(","));
                    int connectionBacklog = 50;
                    // a concurrency cap rather than a thread count: requests past it are refused
                    int handlerPoolSize = 1000;
                    server.initAndStart(localAPIAddress, Arrays.asList(), Optional.empty(), Optional.empty(),
                            Collections.emptyList(), Collections.emptyList(), appSubdomains, true,
                            Optional.empty(), Optional.empty(), Optional.empty(), true, false,
                            connectionBacklog, handlerPoolSize);
                    server.localAuth.writeTokenFile(peergosDir);
                    return null;
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            },
            Arrays.asList(
                    ARG_SERVER_URL,
                    new Command.Arg("peergos-url", "Address of the Peergos server", false, "https://peergos.net"),
                    ARG_HTTP_PROXY,
                    new Command.Arg("port", "Localhost server port", true, "7777"),
                    new Command.Arg("mutable-pointers-cache", "The filename for the mutable pointers cache", true, "pointer-cache.sqlite"),
                    new Command.Arg("account-cache-sql-file", "The filename for the account cache", true, "account-cache.sqlite"),
                    new Command.Arg("pki-cache-sql-file", "The filename for the pki cache", true, "pki-cache.sqlite"),
                    new Command.Arg("bat-cache-sql-file", "The filename for the bat cache", true, "bat-cache.sqlite"),
                    ARG_NATIVE_TWEETNACL_PATH,
                    ARG_NATIVE_SQLITE_PATH
            ),
            Collections.emptyList()
    );

    public static boolean isLanIP(String host) {
        try {
            if (host.contains(":"))
                host = host.substring(0, host.indexOf(":"));
            InetAddress ip = InetAddress.getByName(host);
            return ip.isSiteLocalAddress();
        } catch (Exception e) {
            return false;
        }
    }

    /** A name a mesh VPN gives its peers: Tailscale's MagicDNS, or NetBird's default. Whole labels only, so it can't
     *  depend on how an http stack reads an odd host. */
    private static final Pattern VPN_NAME = Pattern.compile("([a-z0-9-]+\\.)+(ts\\.net|netbird\\.cloud)");
    private static final Pattern IPV4_PART = Pattern.compile("0|[1-9][0-9]{0,2}");
    private static final Pattern IPV6_GROUP = Pattern.compile("[0-9a-f]{1,4}");

    /** Plain http only where the traffic stays on this machine, the local network or a private VPN: localhost, an IP
     *  address in those ranges, or a name under a VPN's own DNS. Any other name is refused rather than looked up, as
     *  it could resolve to a private address now and a public one later, and a lookup would hold up start up.
     */
    public static boolean allowsPlainHttp(String host) {
        // no name or address is longer, and a far longer one would only make the patterns below recurse deeply
        if (host == null || host.length() > 253)
            return false;
        String name = host.toLowerCase(Locale.ROOT);
        if (name.equals("localhost") || VPN_NAME.matcher(name).matches())
            return true;
        int[] ip = parseIpLiteral(name);
        if (ip == null)
            return false;
        if (ip.length == 4)
            return ip[0] == 127 || ip[0] == 10 || ip[0] == 172 && (ip[1] & 0xf0) == 16 || ip[0] == 192 && ip[1] == 168
                    // the shared address space, which NetBird and Tailscale use
                    || ip[0] == 100 && (ip[1] & 0xc0) == 64;
        // loopback, or a unique local address
        return Arrays.equals(ip, new int[]{0, 0, 0, 0, 0, 0, 0, 1}) || (ip[0] & 0xfe00) == 0xfc00;
    }

    /** An IPv4 address in dotted decimal, as its four parts, or a bracketed IPv6 address, as its eight groups, read
     *  without any lookup. Forms that parsers read differently - octal or hex parts, fewer than four parts, a zone, an
     *  embedded IPv4 address - are not taken as one.
     */
    private static int[] parseIpLiteral(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            String[] halves = host.substring(1, host.length() - 1).split("::", -1);
            if (halves.length > 2)
                return null;
            List<Integer> head = hexGroups(halves[0]);
            List<Integer> tail = halves.length == 2 ? hexGroups(halves[1]) : Collections.emptyList();
            if (head == null || tail == null)
                return null;
            int missing = 8 - head.size() - tail.size();
            if (halves.length == 2 ? missing < 1 : missing != 0)
                return null;
            int[] groups = new int[8];
            for (int i = 0; i < head.size(); i++)
                groups[i] = head.get(i);
            for (int i = 0; i < tail.size(); i++)
                groups[8 - tail.size() + i] = tail.get(i);
            return groups;
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4)
            return null;
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            if (! IPV4_PART.matcher(parts[i]).matches())
                return null;
            octets[i] = Integer.parseInt(parts[i]);
            if (octets[i] > 255)
                return null;
        }
        return octets;
    }

    private static List<Integer> hexGroups(String part) {
        List<Integer> groups = new ArrayList<>();
        if (part.isEmpty())
            return groups;
        for (String group : part.split(":", -1)) {
            if (! IPV6_GROUP.matcher(group).matches())
                return null;
            groups.add(Integer.parseInt(group, 16));
        }
        return groups;
    }

    /** Whether a server is probably a private one, which only accepts POSTs. Unlike allowsPlainHttp this looks a name
     *  up, which is fine for choosing how to talk to a server we already trust, as with an https one on the LAN.
     */
    private static boolean isPrivateServer(String host) {
        return allowsPlainHttp(host) || isLanIP(host) || isPrivateVpnIP(host);
    }

    /**
     * An address a mesh VPN gives its peers: the shared address space 100.64.0.0/10 (RFC 6598),
     * which NetBird and Tailscale both use, or an IPv6 unique local address, fc00::/7. This looks a
     * name up, so it only helps choose how to talk to a server; allowsPlainHttp decides where plain
     * http may go.
     */
    static boolean isPrivateVpnIP(String host) {
        try {
            byte[] ip = InetAddress.getByName(host).getAddress();
            if (ip.length == 4)
                return (ip[0] & 0xff) == 100 && (ip[1] & 0xc0) == 64;
            return (ip[0] & 0xfe) == 0xfc;
        } catch (Exception e) {
            return false;
        }
    }

    private static String getAppServerUrl(Args args) {
        String serverUrl = args.getArg(ARG_SERVER_URL.name, args.getArg("peergos-url", null));
        if (serverUrl == null)
            serverUrl = readSavedServerUrl(args.getPeergosDir()).orElse("https://peergos.net");
        try {
            URL target = new URL(serverUrl);
            boolean plainHttpAllowed = "http".equalsIgnoreCase(target.getProtocol()) && allowsPlainHttp(target.getHost());
            if (! "https".equalsIgnoreCase(target.getProtocol()) && ! plainHttpAllowed)
                throw new IllegalStateException("Warning: desktop/proxy mode should use https, or http only for a server on this machine, the local network or a VPN: " + serverUrl);
            return serverUrl;
        } catch (MalformedURLException e) {
            throw new IllegalStateException("Invalid server-url: " + serverUrl, e);
        }
    }

    private static Optional<String> readSavedServerUrl(Path peergosDir) {
        try {
            Path configFile = peergosDir.resolve("config");
            if (! Files.exists(configFile))
                return Optional.empty();
            for (String line : Files.readAllLines(configFile)) {
                String trimmed = line.trim();
                if (trimmed.startsWith("server-url") || trimmed.startsWith("peergos-url")) {
                    String[] parts = trimmed.split("=", 2);
                    if (parts.length == 2 && ! parts[1].trim().isEmpty())
                        return Optional.of(parts[1].trim());
                }
            }
        } catch (IOException e) {
            // Config unreadable — fall through to default
        }
        return Optional.empty();
    }

    private static PublicKeyHash getPkiKey(PublicKeyHash pkiOwnerIdentity,
                                           Multihash pkiPeerId,
                                           MutablePointers mutable,
                                           Function<Cid, Cborable> blockGet,
                                           Hasher hasher) {
        Optional<byte[]> pointer = mutable.getPointer(pkiOwnerIdentity, pkiOwnerIdentity).join();
        byte[] pkiIdPointer = pointer.get();
        PointerUpdate fresh = MutablePointers.parsePointerTarget(pkiIdPointer, pkiOwnerIdentity, pkiOwnerIdentity, new RAMStorage(hasher)).join();
        MaybeMultihash newPeergosRoot = fresh.updated;

        CommittedWriterData currentPeergosWd = new CommittedWriterData(MaybeMultihash.of(newPeergosRoot.get()),
                WriterData.fromCbor(blockGet.apply((Cid)newPeergosRoot.get())), fresh.sequence);
        return currentPeergosWd.props.get().namedOwnedKeys.get("pki").ownedKey;
    }

    public static ServerProcesses startPeergos(Args a) {
        try {
            SqliteJdbcNativeLoader.load(a.getOptionalArg("native-sqlite-path").map(Paths::get));
            Optional<Path> nativeLibPath = a.getOptionalArg("native-tweetnacl-path").map(Paths::get);
            Crypto crypto = initCrypto(new ScryptJava(), nativeLibPath);
            PublicSigningKey.addProvider(PublicSigningKey.Type.Ed25519, crypto.signer);
            JvmThumbnailer.initJava(a);
            Hasher hasher = crypto.hasher;
            PublicSigningKey.addProvider(PublicSigningKey.Type.Ed25519, crypto.signer);

            System.out.println("Starting Peergos daemon version: " + new InstanceAdmin.VersionInfo(UserService.CURRENT_VERSION, Admin.getSourceVersion()));

            SqlSupplier sqlCommands = getSqlCommands(a);

            boolean useIPFS = a.getBoolean("useIPFS");
            Supplier<Connection> dbConnectionPool = getDBConnector(a, "transactions-sql-file");
            JdbcBatCave batStore = new JdbcBatCave(getDBConnector(a, "bat-store", dbConnectionPool), sqlCommands);
            BlockRequestAuthoriser blockAuth = blockAuthoriser(a, batStore, hasher);
            BlockMetadataStore meta = buildBlockMetadata(a);
            JdbcServerIdentityStore ids = JdbcServerIdentityStore.build(getDBConnector(a, "serverids-file", dbConnectionPool), sqlCommands, crypto);
            IpfsWrapper ipfsWrapper = useIPFS ? IpfsWrapper.launch(a, ids) : null;
            if (ids.getIdentities().isEmpty()) {
                // initialise id db with our current peerid and sign an ipns record
                HostBuilder builder = new HostBuilder(new RamAddressBook()).generateIdentity();
                PrivKey peerPrivate = builder.getPrivateKey();
                byte[] signedRecord = ServerIdentity.generateSignedIpnsRecord(peerPrivate, Optional.empty(), false, 1);
                ids.addIdentity(PeerId.fromPubKey(peerPrivate.publicKey()), signedRecord);
            }

            boolean doExportAggregatedMetrics = a.getBoolean("collect-metrics");
            if (doExportAggregatedMetrics) {
                int exporterPort = a.getInt("metrics.port");
                String exporterAddress = a.getArg("metrics.address");
                AggregatedMetrics.startExporter(exporterAddress, exporterPort);
            }
            MultiAddress localP2PApi = new MultiAddress(a.getArg("proxy-target"));

            Multihash pkiServerNodeId = getPkiServerId(a);
            String listeningHost = a.getArg(LISTEN_HOST.name);
            int webPort = a.getInt("port");
            InetSocketAddress userAPIAddress = new InetSocketAddress(listeningHost, webPort);
            boolean localhostApi = userAPIAddress.getHostName().equals("localhost");
            if (! localhostApi)
                System.out.println("Warning: listening on non localhost address: " + listeningHost);

            JavaPoster p2pHttpProxy = buildP2pHttpProxy(a);

            TransactionStore transactions = buildTransactionStore(a, dbConnectionPool);

            Supplier<Connection> usageDb = getDBConnector(a, "space-usage-sql-file", dbConnectionPool);
            UsageStore usageStore = new JdbcUsageStore(usageDb, sqlCommands);
            Supplier<Connection> statusDb = getDBConnector(a, "partition-status-file", dbConnectionPool);
            PartitionStatus partitionStatus = new JdbcPartitionStatus(statusDb, sqlCommands);
            JdbcIpnsAndSocial rawPointers = buildRawPointers(a,
                    getDBConnector(a, "mutable-pointers-file", dbConnectionPool));
            DeletableContentAddressedStorage localStorageForLinks = buildLocalStorage(a, Builder.linkHost(a, webPort),
                    meta, batStore, transactions, blockAuth,
                    ids, usageStore, rawPointers, partitionStatus, crypto.hasher);

            MutablePointers localPointers = UserRepository.build(localStorageForLinks, rawPointers, hasher);
            MutablePointersProxy proxingMutable = new HttpMutablePointers(p2pHttpProxy, pkiServerNodeId);
            LinkRetrievalCounter linkCounts = new JdbcLinkRetrievalcounter(getDBConnector(a, "link-counts-sql-file", dbConnectionPool), sqlCommands);

            List<Cid> nodeIds = localStorageForLinks.ids().get();
            Logging.LOG().info("Our peerids: " + nodeIds);

            JdbcIpnsAndSocial rawSocial = new JdbcIpnsAndSocial(getDBConnector(a, "social-sql-file", dbConnectionPool), sqlCommands);
            HttpSpaceUsage httpSpaceUsage = new HttpSpaceUsage(p2pHttpProxy, p2pHttpProxy);

            Optional<String> tlsHostname = a.hasArg("tls.keyfile.password") ? Optional.of(listeningHost) : Optional.empty();
            Optional<String> publicHostname = tlsHostname.isPresent() ? tlsHostname : a.getOptionalArg("public-domain");
            Origin origin = new Origin(publicHostname.map(host -> (isLanIP(host) ? "http://" : "https://") + host).orElse("http://localhost:" + webPort));
            String rpId = publicHostname.orElse("localhost");
            // one sqlite connection per file, a second one gets SQLITE_BUSY whenever the other writes
            Supplier<Connection> accountDb = getDBConnector(a, "account-sql-file", dbConnectionPool);
            JdbcAccount rawAccount = new JdbcAccount(accountDb, sqlCommands, origin, rpId);
            AuthKeyStore authKeys = new AuthKeyStore(accountDb, sqlCommands);
            TimeLimitedAuth timeLimitedAuth = new TimeLimitedAuth(authKeys, hasher);
            Account account = new AccountWithStorage(localStorageForLinks, localPointers, rawAccount);
            AccountProxy accountProxy = new HttpAccount(p2pHttpProxy, pkiServerNodeId);

            boolean isPki = nodeIds.stream()
                    .map(Cid::bareMultihash)
                    .anyMatch(c -> c.equals(pkiServerNodeId.bareMultihash()));
            QuotaAdmin userQuotas = buildSpaceQuotas(a, localStorageForLinks,
                    getDBConnector(a, "space-requests-sql-file", dbConnectionPool),
                    getDBConnector(a, "quotas-sql-file", dbConnectionPool), isPki, localhostApi);

            boolean allowNonLocalLinks = a.getBoolean("allow-external-secret-links", "localhost".equals(listeningHost));
            DeletableContentAddressedStorage localStorage = new SecretLinkStorage(localStorageForLinks, localPointers, linkCounts, allowNonLocalLinks, userQuotas, batStore, hasher);
            boolean routingHasRun = RoutingService.hasRun(a);
            if (routingHasRun)
                localStorage.setIdentityKeys(IdentityKeys.NOT_READY);

            CoreNode pkiCore = buildCorenode(a, localStorage, transactions, rawPointers, localPointers, proxingMutable,
                    rawSocial, usageStore, userQuotas, rawAccount, batStore, account, linkCounts, crypto);
            RoutedCoreNode core = new RoutedCoreNode(pkiCore);
            localStorage.setPki(core);
            userQuotas.setPki(core);
            userQuotas.setTimeLimitedAuth(timeLimitedAuth);

            boolean mirrorUsers = a.getBoolean("mirror-users", true);
            if (a.hasArg("mirror.username") || isPki) // mirror pki before starting user mirror
                core.initialize(mirrorUsers);
            else
                new Thread(() -> core.initialize(mirrorUsers)).start();
            if (pkiCore instanceof IpfsCoreNode)
                PkiRotation.requireNamedKeyInUse(a, (IpfsCoreNode) pkiCore);

            boolean useS3 = S3Config.useS3(a);
            // without a local ipfs an S3 blockstore is gc'd separately
            boolean gcAvailable = useIPFS || ! useS3;
            GarbageCollector gc = null;
            if (gcAvailable) {
                boolean listRawBlocks = useS3 && a.getBoolean(VERSIONED_S3.name);
                PublicKeyHash pkiOwner = PublicKeyHash.fromString(a.getArg("peergos.identity.hash"));
                gc = new GarbageCollector(localStorageForLinks, rawPointers, usageStore, core, a.fromPeergosDir("", ""), (cd, rd, c, u) -> Futures.of(true), username -> Futures.of(true), listRawBlocks,
                        owner -> owner.equals(pkiOwner) ? RoutingService.keptPkiRoots(a) : List.of());
                if (a.getBoolean("enable-gc", false) && partitionStatus.isDone()) {
                    Function<Stream<Map.Entry<PublicKeyHash, byte[]>>, CompletableFuture<Boolean>> snapshotSaver = s -> Futures.of(true);
                    int gcInterval = 12 * 60 * 60 * 1000;
                    gc.start(a.getInt("gc.period.millis", gcInterval), snapshotSaver);
                }
            }

            // A blockstore that is already partitioned needs nothing here, and asking the pki for the
            // key it would be partitioned with is a network call: doing it unconditionally means a
            // server whose pki is unreachable cannot start at all, long after it last had work to do.
            if (a.getBoolean("partition-blockstore", true) && ! partitionStatus.isDone()) {
                ContentAddressedStorageProxy p2pGets = new ContentAddressedStorageProxy.HTTP(p2pHttpProxy);
                PublicKeyHash pkiOwnerIdentity = PublicKeyHash.fromString(a.getArg("peergos.identity.hash"));
                try {
                    PublicKeyHash pkiKey;
                    if (isPki) {
                        PublicSigningKey pkiPublic =
                                PublicSigningKey.fromByteArray(
                                        Files.readAllBytes(a.fromPeergosDir("pki.public.key.path")));
                        pkiKey = ContentAddressedStorage.hashKey(pkiPublic);
                    } else {
                        pkiKey = getPkiKey(pkiOwnerIdentity, pkiServerNodeId, proxingMutable,
                                cid -> p2pGets.get(pkiServerNodeId, pkiOwnerIdentity, cid, Optional.empty()).join().get(), hasher);
                    }
                    localStorage.partitionByUser(usageStore, rawPointers, pkiKey);
                } catch (Exception e) {
                    // the partitioning is a migration, so leaving it for a later start is better than
                    // refusing to serve the users we already have
                    Logging.LOG().log(Level.WARNING, "Couldn't partition the blockstore, will retry on the next start: "
                            + e.getMessage(), e);
                }
            }

            CoreNode signupFilter = new SignUpFilter(core, userQuotas, nodeIds.get(nodeIds.size() - 1), httpSpaceUsage, localStorage, hasher,
                    a.getInt("max-daily-paid-signups", isPaidInstance(a) ? 10 : 0), isPki);

            if (a.getBoolean("update-usage", true))
                new Thread(() -> SpaceCheckingKeyFilter.update(usageStore, userQuotas, core, localPointers, localStorage, hasher)).start();
            SpaceCheckingKeyFilter spaceChecker = new SpaceCheckingKeyFilter(core, localPointers, localStorage,
                    hasher, userQuotas, usageStore, a.getLong(QUOTA_UPLOAD_LIMIT_SECONDS.name, 3600), timeLimitedAuth);
            CorenodeEventPropagator corePropagator = new CorenodeEventPropagator(signupFilter);
            corePropagator.addListener(spaceChecker::accept);
            MutableEventPropagator localMutable = new MutableEventPropagator(localPointers);
            localMutable.addListener(spaceChecker::accept);

            Path blacklistPath = a.fromPeergosDir("blacklist_file", "blacklist.txt");
            PublicKeyBlackList blacklist = new UserBasedBlacklist(blacklistPath, core, localMutable, localStorage, hasher);
            MutablePointers blockingMutablePointers = new BlockingMutablePointers(
                    new OwnedWriterPointers(localMutable, spaceChecker::isOwnedWriter), blacklist);

            int blockCacheSize = a.getInt("max-cached-blocks", 1000);
            int maxCachedBlockSize = a.getInt("max-cached-block-size", 50 * 1024);
            // A bulk commit is applied where the owner lives, so the local block writes and the pointer
            // updates it consists of happen behind one call, below the proxying layer.
            ContentAddressedStorage filteringDht = new BulkCommitStorage(
                    new WriteFilter(localStorage, spaceChecker::allowWrite), localStorage, blockingMutablePointers,
                    hasher, spaceChecker::registerNewWriter, spaceChecker::allowCommit);
            ContentAddressedStorageProxy proxingDht = new ContentAddressedStorageProxy.HTTP(p2pHttpProxy);
            LRUCache<PublicKeyHash, Boolean> nonLocal = new LRUCache<>(100);
            ContentAddressedStorage p2pDht = new ContentAddressedStorage.Proxying(filteringDht, proxingDht, nodeIds,
                    core, allowNonLocalLinks, true, owner -> {
                synchronized (nonLocal) {
                    if (nonLocal.containsKey(owner))
                        return nonLocal.get(owner);
                }
                boolean isLocal = userQuotas.getQuota(core.getUsername(owner).join()) > 0;
                if (! isLocal) {
                    synchronized (nonLocal) {
                        nonLocal.put(owner, isLocal);
                    }
                }
                return isLocal;
            });
            LRUCache<PublicKeyHash, Boolean> nonLocalP2p = new LRUCache<>(100);
            ContentAddressedStorage p2pInboundStorage = new ContentAddressedStorage.Proxying(filteringDht, proxingDht, nodeIds,
                    core, allowNonLocalLinks, false, owner -> {
                synchronized (nonLocalP2p) {
                    if (nonLocalP2p.containsKey(owner))
                        return nonLocalP2p.get(owner);
                }
                boolean isLocal = userQuotas.getQuota(core.getUsername(owner).join()) > 0;
                synchronized (nonLocalP2p) {
                    nonLocalP2p.put(owner, isLocal);
                }
                return isLocal;
            });

            // We only mirror the data of a user we have given quota, which is what makes our copy of
            // their pointers and login data usable when their home server can't be reached
            LRUCache<PublicKeyHash, Boolean> mirrored = new LRUCache<>(100);
            Function<PublicKeyHash, Boolean> weMirror = owner -> {
                synchronized (mirrored) {
                    if (mirrored.containsKey(owner))
                        return mirrored.get(owner);
                }
                boolean hasQuota;
                try {
                    hasQuota = userQuotas.getQuota(core.getUsername(owner).join()) > 0;
                } catch (Exception e) {
                    hasQuota = false;
                }
                synchronized (mirrored) {
                    mirrored.put(owner, hasQuota);
                }
                return hasQuota;
            };
            MutablePointers p2mMutable = new ProxyingMutablePointers(nodeIds, core, blockingMutablePointers, proxingMutable, weMirror);

            SocialNetworkProxy httpSocial = new HttpSocialNetwork(p2pHttpProxy, p2pHttpProxy);

            FriendLinkSocialNetwork local = new FriendLinkSocialNetwork(UserRepository.build(localStorage, rawSocial, hasher, timeLimitedAuth, core),
                    localPointers, localStorage, batStore, hasher);
            local.setPki(core);
            SocialNetwork p2pSocial = new ProxyingSocialNetwork(nodeIds, core, local, httpSocial);

            Set<String> adminUsernames = Arrays.asList(a.getArg("admin-usernames", "").split(","))
                    .stream()
                    .filter(n -> ! n.isEmpty())
                    .collect(Collectors.toSet());
            boolean enableWaitlist = a.getBoolean("enable-wait-list", false);
            Admin storageAdmin = new Admin(adminUsernames, userQuotas, core, localStorage, enableWaitlist, timeLimitedAuth);
            ProxyingSpaceUsage p2pSpaceUsage = new ProxyingSpaceUsage(nodeIds, corePropagator, spaceChecker, httpSpaceUsage);

            Account p2pAccount = new ProxyingAccount(nodeIds, core, account, accountProxy, weMirror);
            boolean isPublicServer = a.getBoolean("public-server", false);
            boolean allowExternalLogin = a.getBoolean("allow-external-login", !isPublicServer);
            LocalOnlyAccount verifyingAccount = new LocalOnlyAccount(new VerifyingAccount(p2pAccount, core, localStorage, nodeIds, Optional.of(authKeys), timeLimitedAuth), userQuotas, core, nodeIds, allowExternalLogin);
            ContentAddressedStorage cachingStorage = new AuthedCachingStorage(p2pDht, blockAuth, hasher, blockCacheSize, maxCachedBlockSize);
            ContentAddressedStorage p2pInboundCachingStorage = new AuthedCachingStorage(p2pInboundStorage, blockAuth, hasher, blockCacheSize, maxCachedBlockSize);

            ProxyingBatCave p2pBats = new ProxyingBatCave(nodeIds, core,
                    new VerifyingBatCave(batStore, core, localStorage, timeLimitedAuth, hasher), new HttpBatCave(p2pHttpProxy, p2pHttpProxy));
            ServerMessageStore serverMessages = new ServerMessageStore(getDBConnector(a, "server-messages-sql-file", dbConnectionPool),
                    sqlCommands, core, p2pDht);
            serverMessages.setTimeLimitedAuth(timeLimitedAuth);
            SyncRunner.ThreadBased syncer = new SyncRunner.ThreadBased(a, cachingStorage, p2mMutable, corePropagator, crypto);

            Path jsonSyncConfig = a.getPeergosDir().resolve(SyncConfigHandler.SYNC_CONFIG_FILENAME);
            Path oldSyncConfig = a.getPeergosDir().resolve(SyncConfigHandler.OLD_SYNC_CONFIG_FILENAME);
            SyncConfig syncConfig = jsonSyncConfig.toFile().exists() ?
                    SyncConfig.fromJson((Map<String, Object>)JSONParser.parse(Files.readString(jsonSyncConfig))) :
                    oldSyncConfig.toFile().exists() ?
                            SyncConfig.fromArgs(Args.parse(new String[]{"-run-once", "true"}, Optional.of(oldSyncConfig), false)):
                            SyncConfig.fromArgs(a);
            boolean flatpak = a.hasArg("flatpak");
            if (flatpak)
                HostDirChooser.Flatpak.cleanupPortalOverrides();
            Either<HostDirEnumerator, HostDirChooser> syncDirChooser = flatpak ?
                    Either.b(new HostDirChooser.Flatpak()) :
                    Either.a(new HostDirEnumerator.Java());
            SyncProperties sync = new SyncProperties(syncConfig, a.getPeergosDir(), syncer, syncDirChooser);
            Path jsonMountConfigDaemon = a.getPeergosDir().resolve(MountConfig.FILENAME);
            MountConfig mountConfigDaemon = jsonMountConfigDaemon.toFile().exists() ?
                    MountConfig.fromJson((Map<String, Object>) JSONParser.parse(Files.readString(jsonMountConfigDaemon))) :
                    MountConfig.disabled();
            MountProperties mountPropsDaemon = new MountProperties(mountConfigDaemon, a.getPeergosDir(),
                    "http://localhost:" + a.getInt("port"));
            Optional<UserService.LocalAppProperties> noConfigApi = Optional.empty();
            HostedIdentityRouting identityRouting = new HostedIdentityRouting(core, userQuotas, rawAccount, localStorage,
                    nodeIds, target -> new HTTPCoreNode(p2pHttpProxy, target),
                    Optional.ofNullable(ipfsWrapper).flatMap(IpfsWrapper::identityKey)
                            .filter(peergos.server.routing.ServerSigningKeys::isEd25519)
                            .map(priv -> peergos.server.routing.ServerSigningKeys.fromLibp2p(priv, crypto.signer).secretSigningKey));
            core.resolveNamed(identityRouting::lookup);
            identityRouting.openRecovery(LegacyPins.RECOVERY_OPEN || a.getBoolean(RoutingService.ARG_ROUTING_RECOVERY.name, false));
            UserService localAPI = new UserService(cachingStorage, p2pBats, crypto, corePropagator, verifyingAccount,
                    p2pSocial, p2mMutable, storageAdmin, p2pSpaceUsage, serverMessages, identityRouting, gc, Optional.of(sync), noConfigApi,
                    Optional.of(new MountConfigHandler(mountPropsDaemon)));
            UserService p2pAPI = new UserService(p2pInboundCachingStorage, p2pBats, crypto, corePropagator, verifyingAccount,
                    p2pSocial, p2mMutable, storageAdmin, p2pSpaceUsage, serverMessages, IdentityRouting.DISABLED, gc, Optional.empty(), noConfigApi, Optional.empty());
            InetSocketAddress localAPIAddress = userAPIAddress;
            InetSocketAddress p2pAPIAddress = new InetSocketAddress("localhost", localP2PApi.getTCPPort());

            Optional<Path> webroot = a.hasArg("webroot") ?
                    Optional.of(PathUtil.get(a.getArg("webroot"))) :
                    Optional.empty();
            Optional<HttpPoster> appDevTarget = a.getOptionalArg("app-dev-target")
                    .map(url ->  new JavaPoster(HttpUtil.toURL(url),  true));
            boolean useWebAssetCache = a.getBoolean("webcache", appDevTarget.isEmpty());
            Optional<UserService.TlsProperties> tlsProps =
                    tlsHostname.map(host -> new UserService.TlsProperties(host, a.getArg("tls.keyfile.password")));
            int maxConnectionQueue = a.getInt("max-connection-queue", 500);
            int handlerThreads = a.getInt("handler-threads", 1000);
            Optional<String> basicAuth = a.getOptionalArg("basic-auth");
            List<String> blockstoreDomains = S3Config.getBlockstoreDomains(a);
            Optional<String> paymentDomain = a.getOptionalArg("payment-domain");
            List<String> appSubdomains = Arrays.asList(a.getArg("apps", "markup-viewer,email,calendar,address-book,code-editor,pdf").split(","));
            List<String> frameDomains = new ArrayList<>(paymentDomain.map(Arrays::asList).orElse(Collections.emptyList()));
            // only this page, not the bucket's host, as users can write to the rest of it
            S3Config.getS3UploaderUrl(a).ifPresent(frameDomains::add);

            localAPI.initAndStart(localAPIAddress, nodeIds, tlsProps, publicHostname, blockstoreDomains, frameDomains, appSubdomains,
                    a.getBoolean("include-csp", true), basicAuth, webroot, appDevTarget, useWebAssetCache, isPublicServer, maxConnectionQueue, handlerThreads);
            localAPI.startGcApi(partitionStatus, GcCLI.tokenFile(a));
            if (! isPublicServer && publicHostname.isEmpty()) {
                localAPI.localAuth.writeTokenFile(a.getPeergosDir());
                System.out.println("To manage sync and the drive from a browser on this machine, open "
                        + localAPI.localAuth.launchUrl(localAPIAddress.getPort()));
            }
            p2pAPI.initAndStart(p2pAPIAddress, nodeIds, Optional.empty(), publicHostname, blockstoreDomains, frameDomains, appSubdomains,
                    a.getBoolean("include-csp", true), basicAuth, webroot, Optional.empty(), useWebAssetCache, isPublicServer, maxConnectionQueue, handlerThreads);
            try {
                Optional<RoutingService> started = RoutingService.start(a, Optional.ofNullable(ipfsWrapper).flatMap(IpfsWrapper::identityKey),
                        Optional.ofNullable(ipfsWrapper).flatMap(IpfsWrapper::reachability),
                        () -> ipfsWrapper == null ? List.of() : ipfsWrapper.heldRelays(),
                        (peer, addrs) -> ipfsWrapper == null ? Futures.of(Optional.empty()) : ipfsWrapper.reach(peer, addrs), ids, crypto, sqlCommands, getDBConnector(a, RoutingService.ARG_ROUTING_SQL_FILE.name, dbConnectionPool),
                        // its own poster, so routing calls to slow servers can't hold the streams the rest of p2p needs
                        localStorageForLinks, buildP2pHttpProxy(a));
                if (started.isEmpty() && routingHasRun)
                    throw new IllegalStateException("The routing log has run on this server, so it must run: without it an identity's " +
                            "key from before a rotation would verify again. Check -" + RoutingService.ARG_ROUTING_LOG.name + " and the log above.");
                started.ifPresent(routing -> {
                            p2pAPI.startRoutingApi(new RoutingHandler(routing.node, server -> Optional.ofNullable(ipfsWrapper)
                                    .flatMap(IpfsWrapper::relays)
                                    .map(r -> r.vouchesFor(server))
                                    .orElse(false))
                                    .serveLegacyStates(pin -> RoutingService.legacyState(a, pin, crypto)));
                            localStorage.setIdentityKeys(identityRouting.keys(routing.lookup));
                            Optional<Hints> hints = Optional.ofNullable(ipfsWrapper).flatMap(IpfsWrapper::addressBook)
                                    .map(book -> new Hints(book, routing.node, routing.server.peerId, ipfsWrapper.swarmAddresses(), Hints::interfaceAddresses));
                            identityRouting.start(routing.server, routing.lookup, routing.node::dial, hints);
                            core.start(routing.lookup);
                            Optional.ofNullable(ipfsWrapper).flatMap(IpfsWrapper::relays)
                                    .ifPresent(relays -> relays.start(routing.lookup, routing.server.peerId));
                        });
                if (isPki)
                    RoutingService.exportLegacy(a, ContentAddressedStorage.hashKey(PublicSigningKey.fromByteArray(
                            Files.readAllBytes(a.fromPeergosDir("pki.public.key.path")))), localPointers, localStorageForLinks, crypto);
            } catch (Exception e) {
                if (routingHasRun) {
                    Logging.LOG().log(Level.SEVERE, "The routing log did not start: " + e.getMessage(), e);
                    localAPI.stop();
                    p2pAPI.stop();
                    if (ipfsWrapper != null)
                        ipfsWrapper.stop();
                    throw new IllegalStateException("The routing log did not start: " + e.getMessage(), e);
                }
                Logging.LOG().log(Level.WARNING, "The routing log did not start: " + e.getMessage(), e);
            }

            if (! isPki) {
                if (pkiCore instanceof MirrorCoreNode)
                    ((MirrorCoreNode) pkiCore).start();
            }
            if (a.getBoolean("update-usage", true))
                spaceChecker.calculateUsage();

            if (a.hasArg("mirror.node.id")) {
                Multihash nodeToMirrorId = Cid.decode(a.getArg("mirror.node.id"));
                new Thread(() -> {
                    while (true) {
                        try {
                            BatWithId instanceBat = a.getOptionalArg("mirror-instance-bat").map(BatWithId::decode)
                                    .orElseThrow(() -> new IllegalStateException("No target instance bat supplied"));
                            int errors = Mirror.mirrorNode(nodeToMirrorId, instanceBat, core, p2pHttpProxy, p2mMutable, localStorage, rawPointers,
                                    rawAccount, batStore, transactions, linkCounts, usageStore, hasher);
                            try {
                                int periodSeconds = a.getInt("server-mirror-period-seconds", 86400);
                                if (errors == 0)
                                    Thread.sleep(periodSeconds * 1_000L);
                                else
                                    Thread.sleep(30_000);
                            } catch (InterruptedException f) {}
                        } catch (Exception e) {
                            e.printStackTrace();
                            try {
                                Thread.sleep(30_000);
                            } catch (InterruptedException f) {}
                        }
                    }
                }).start();
            }
            if (a.hasArg("mirror.username")) {
                new Thread(() -> {
                    while (true) {
                        try {
                            Optional<SigningKeyPair> mirrorLoginDataPair = a.getOptionalArg("login-keypair").map(SigningKeyPair::fromString);
                            if (mirrorLoginDataPair.isEmpty())
                                System.out.println("WARNING: Mirroring users data, but not their login, see option 'login-keypair'");
                            String username = a.getArg("mirror.username");

                            Optional<BatWithId> mirrorBat = a.getOptionalArg("mirror.bat").map(BatWithId::decode);
                            if (mirrorBat.isEmpty())
                                System.out.println("WARNING: Mirroring users public blocks only, see option 'mirror.bat'");
                            else {
                                BatId mirrorId = mirrorBat.get().id();
                                Optional<Bat> existingMirrorBat = batStore.getBat(mirrorId);
                                if (existingMirrorBat.isEmpty())
                                    batStore.addBat(username, mirrorId, mirrorBat.get().bat, new byte[0]).join();
                            }
                            Mirror.mirrorUser(username, mirrorLoginDataPair, mirrorBat, core, p2mMutable, p2pAccount, localStorage,
                                    rawPointers, rawAccount, transactions, linkCounts, usageStore, hasher);
                            try {
                                Thread.sleep(60_000);
                            } catch (InterruptedException f) {}
                        } catch (Exception e) {
                            Logging.LOG().log(Level.SEVERE, e, () -> e.getMessage());
                            try {
                                Thread.sleep(5_000);
                            } catch (InterruptedException f) {}
                        }
                    }
                }).start();
            }
            if (a.getBoolean("run-gateway", false) && ! isPublicServer) {
                Args gatewayArgs = a.with("port", a.getArg("gateway-port"))
                        .with("peergos-url", "http://localhost:" + a.getArg("port"));
                GATEWAY.main(gatewayArgs);
            }

            if (useIPFS && !a.hasArg("ipfs.identity.peerid")) {
                Args args = a.with("ipfs.identity.peerid", ipfsWrapper.ipfsConfigParams.identity.get().peerId.toBase58());
                args = args.with("ipfs.identity.priv-key", Base64.getEncoder().encodeToString(ipfsWrapper.ipfsConfigParams.identity.get().privKeyProtobuf));
                args.saveToFile();
            } else {
                a.saveToFileIfAbsent();
            }
            System.out.println("\n" +
                    "█╗█╗█╗█╗   ██████╗ ███████╗███████╗██████╗  ██████╗  ██████╗ ███████╗   █╗█╗█╗█╗\n" +
                    " █████╔╝   ██╔══██╗██╔════╝██╔════╝██╔══██╗██╔════╝ ██╔═══██╗██╔════╝    █████╔╝\n" +
                    " ██ ██║    ██████╔╝█████╗  █████╗  ██████╔╝██║  ███╗██║   ██║███████╗    ██ ██║\n" +
                    " █████║    ██╔═══╝ ██╔══╝  ██╔══╝  ██╔══██╗██║   ██║██║   ██║╚════██║    █████║\n" +
                    "███████╗   ██║     ███████╗███████╗██║  ██║╚██████╔╝╚██████╔╝███████║   ███████╗\n" +
                    "╚══════╝   ╚═╝     ╚══════╝╚══════╝╚═╝  ╚═╝ ╚═════╝  ╚═════╝ ╚══════╝   ╚══════╝");
            boolean generateToken = a.getBoolean("generate-token", ! localhostApi);
            boolean anyInterface = localAPIAddress.getAddress() != null && localAPIAddress.getAddress().isAnyLocalAddress();
            String host = (publicHostname.isPresent() && ! isLanIP(publicHostname.get()) ? "https://" : "http://") +
                    (publicHostname.orElse(anyInterface ? "localhost" : localAPIAddress.getHostString())) +
                    (webPort == 80 ? "" : ":" + webPort);
            if (generateToken) {
                System.out.println("Generating signup token...");
                String token = userQuotas.generateToken(crypto.random);
                System.out.println("Peergos daemon started. Browse to " + host + "/?signup=true&token="
                        + token + " to sign up, or use the shell command with the token " + token);
            } else
                System.out.println("Peergos daemon started. Browse to " + host + "/ to sign up or login. \nRun with -generate-token true to generate a signup token.");
            InstanceAdmin.VersionInfo version = storageAdmin.getVersionInfo().join();
            System.out.println("Running version " + version);
            return new ServerProcesses(localAPI, p2pAPI, ipfsWrapper,
                    pkiCore instanceof IpfsCoreNode ? Optional.of((IpfsCoreNode) pkiCore) : Optional.empty());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static PublicGateway startGateway(Args a) {
        Crypto crypto = initCrypto();
        String peergosUrl = a.getArg("peergos-url");
        String domainSuffix = a.getArg("domain-suffix");
        try {
            URL api = new URL(peergosUrl);
            NetworkAccess network = Builder.buildJavaNetworkAccess(api,
                    ! peergosUrl.startsWith("http://localhost"), Optional.empty(), Optional.of("Peergos-" + UserService.CURRENT_VERSION + "-gateway"), Optional.empty()).join();
            PublicGateway gateway = new PublicGateway(domainSuffix, crypto, network);

            String domain = a.getArg("listen-host");
            int webPort = a.getInt("port");
            InetSocketAddress localAddress = new InetSocketAddress(domain, webPort);
            boolean isPublicServer = a.getBoolean("public-server", false);
            int maxConnectionQueue = a.getInt("max-connection-queue", 500);
            int handlerThreads = a.getInt("handler-threads", 1000);
            gateway.initAndStart(localAddress, isPublicServer, maxConnectionQueue, handlerThreads);
            return gateway;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    public static FuseProcess startFuse(Args a) {
        String username = a.getArg("username");
        String password = a.getArg("PEERGOS_PASSWORD");

        try {
            Files.createTempDirectory("peergos").toString();
        } catch (IOException ioe) {
            throw new IllegalStateException(ioe);
        }
        String mountPath = a.getArg("mountPoint");
        Path path = Paths.get(mountPath);

        path.toFile().mkdirs();

        try {
            String peergosUrl = a.getArg("peergos-url");
            URL api = new URL(peergosUrl);
            NetworkAccess network = buildJavaNetworkAccess(api, peergosUrl.startsWith("https"), Optional.of("Peergos-" + UserService.CURRENT_VERSION + "-fuse"), Optional.empty()).join();

            Crypto crypto = initCrypto();
            PublicSigningKey.addProvider(PublicSigningKey.Type.Ed25519, crypto.signer);
            JvmThumbnailer.initJava(a);
            UserContext userContext = UserContext.signIn(username, password, Main::getMfaResponseCLI, network, crypto).join();
            PeergosFS peergosFS = new PeergosFS(userContext);
            FuseProcess fuseProcess = new FuseProcess(peergosFS, path);

            Runtime.getRuntime().addShutdownHook(new Thread(() -> fuseProcess.close(), "Fuse shutdown"));

            fuseProcess.start();
            System.out.println("\n\nPeergos mounted at " + path + "\n\n");
            return fuseProcess;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static CompletableFuture<MultiFactorAuthResponse> getMfaResponseCLI(MultiFactorAuthRequest req) {
        Optional<MultiFactorAuthMethod> anyTotp = req.methods.stream().filter(m -> m.type == MultiFactorAuthMethod.Type.TOTP).findFirst();
        Optional<MultiFactorAuthMethod> anyBackup = req.methods.stream().filter(m -> m.type == MultiFactorAuthMethod.Type.BACKUP_CODES).findFirst();
        if (anyTotp.isEmpty() && anyBackup.isEmpty())
            throw new IllegalStateException("No supported 2 factor auth method! " + req.methods);
        MultiFactorAuthMethod method = anyTotp.orElseGet(anyBackup::get);
        if (anyTotp.isPresent())
            System.out.println("Enter TOTP code for login");
        else
            System.out.println("Enter a backup code for login");
        Console console = System.console();
        String code = console.readLine().trim();
        return Futures.of(new MultiFactorAuthResponse(method.credentialId, Either.a(code)));
    }

    public static IpfsWrapper startIpfs(Args a) {
        // test if ipfs is already running
        String ipfsApiAddress = a.getArg("ipfs-api-address");
        if (IpfsWrapper.isHttpApiListening(ipfsApiAddress)) {
            throw new IllegalStateException("IPFS is already running on api " + ipfsApiAddress);
        }
        return IpfsWrapper.launch(a);
    }

    public static IpfsWrapper startStandaloneIpfs(Args a) {
        IpfsWrapper ipfs = startIpfs(a);
        // otherwise a restart generates a new identity, which doesn't match the one in the server identity db
        if (!a.hasArg("ipfs.identity.peerid"))
            a.with("ipfs.identity.peerid", ipfs.ipfsConfigParams.identity.get().peerId.toBase58())
                    .with("ipfs.identity.priv-key", Base64.getEncoder().encodeToString(ipfs.ipfsConfigParams.identity.get().privKeyProtobuf))
                    .saveToFile();
        return ipfs;
    }

    public static Boolean startShell(Args args) {
        CLI.buildAndRun(args);
        return true;
    }

    /** This should be run on a Peergos server to which a user will be migrated
     *
     * @param a
     * @return
     */
    public static boolean migrate(Args a) {
        Crypto crypto = initCrypto();
        String peergosUrl = a.getArg("peergos-url");
        try {
            URL api = new URL(peergosUrl);
            NetworkAccess network = buildJavaNetworkAccess(api, ! peergosUrl.startsWith("http://localhost"), Optional.of("Peergos-" + UserService.CURRENT_VERSION + "-migrate"), Optional.empty()).join();
            Console console = System.console();
            String username = console.readLine("Enter username to migrate to this server: ");
            String password = new String(console.readPassword("Enter password for " + username + ": "));

            UserContext user = UserContext.signIn(username, password, Main::getMfaResponseCLI, network, crypto).join();
            List<UserPublicKeyLink> existing = user.network.coreNode.getChain(username).join();
            Multihash currentStorageNodeId = existing.get(existing.size() - 1).claim.storageProviders.stream().findFirst().get();
            Multihash newStorageNodeId = network.dhtClient.id().join();
            if (currentStorageNodeId.equals(newStorageNodeId)) {
                System.err.println("You are trying to migrate a user to their current server. Please supply the url of a different server.");
                return false;
            }
            System.out.println("Migrating user from node " + currentStorageNodeId + " to " + newStorageNodeId);
            List<UserPublicKeyLink> newChain = peergos.shared.user.Migrate.buildMigrationChain(existing, newStorageNodeId, user.signer.secret).join();
            user.ensureMirrorId().join().get();
            Optional<BatWithId> current = user.getMirrorBat().join();
            long usage = user.getSpaceUsage(false).join();
            user.network.coreNode.migrateUser(username, newChain, currentStorageNodeId, current, LocalDateTime.MIN, usage, true).join();
            List<UserPublicKeyLink> updatedChain = user.network.coreNode.getChain(username).join();
            if (!updatedChain.get(updatedChain.size() - 1).claim.storageProviders.contains(newStorageNodeId))
                throw new IllegalStateException("Migration failed. Please try again later");
            if (! user.publishMove().join())
                System.out.println("The routing log doesn't name this server yet; it will once you commit a recovery key here.");
            System.out.println("Migration complete.");
            return true;
        } catch (Exception ex) {
            ex.printStackTrace();
            return false;
        }
    }

    private static final int FALLBACK_PORT = 7007;

    /** Whether our own version of Peergos is serving on this port. A different version is stopped. */
    private static boolean isRunningSameVersion(Args args, int port, Optional<ProxySelector> proxy) {
        try {
            JavaPoster poster = new JavaPoster(new URI("http://localhost:" + port).toURL(), false, Optional.empty(), Optional.empty(), proxy);
            NetworkAccess.buildLocalDht(poster, true, new ScryptJava()).ids().join();
            InstanceAdmin.VersionInfo running = new HttpInstanceAdmin(poster).getVersionInfo().join();
            InstanceAdmin.VersionInfo ourVersion = new InstanceAdmin.VersionInfo(UserService.CURRENT_VERSION, Admin.getSourceVersion());
            if (running.equals(ourVersion))
                return true;
            STOP.main(args);
        } catch (Exception e) {}
        return false;
    }

    public static final Command<Void> MAIN = new Command<>("Main",
            "Run a Peergos command",
            args -> {
                if (args.hasArg("version")) {
                    VERSION.main(args);
                } else
                    System.out.println("Run with -help to show options, \n" +
                            "or to see options for a sub command run with $command -help");

                try {
                    if (args.hasArg(ARG_SERVER_URL.name))
                        args = args.with("peergos-url", getAppServerUrl(args));
                    // By default we run a proxy instance and open it in the browser
                    int port = args.getInt("port", 7777);
                    Optional<ProxySelector> proxy = ProxyChooser.build(args);
                    // A server that had to fall back is still ours, so look on both ports before starting another
                    List<Integer> candidates = port == FALLBACK_PORT ? List.of(port) : List.of(port, FALLBACK_PORT);
                    Optional<Integer> running = Optional.empty();
                    for (int candidate : candidates) {
                        if (isRunningSameVersion(args.with("port", candidate + ""), candidate, proxy)) {
                            running = Optional.of(candidate);
                            break;
                        }
                    }

                    if (running.isPresent()) {
                        port = running.get();
                        args = args.with("port", port + "");
                    } else {
                        try {
                            PROXY.main(args);
                        } catch (IllegalStateException e) {
                            if (! (e.getCause() instanceof BindException) || port == FALLBACK_PORT)
                                throw e;
                            int taken = port;
                            port = FALLBACK_PORT;
                            args = args.with("port", port + "");
                            try {
                                PROXY.main(args);
                            } catch (IllegalStateException f) {
                                if (f.getCause() instanceof BindException)
                                    throw new IllegalStateException("Ports " + taken + " and " + FALLBACK_PORT +
                                            " are both in use by other programs. Close one of them, or start Peergos with -port $PORT", f);
                                throw f;
                            }
                        }
                    }
                    DesktopApp.launch(args, port, new URI("http://localhost:" + port));
                    return null;
                } catch (URISyntaxException | IOException e) {
                    throw new RuntimeException(e);
                }
            },
            Arrays.asList(
                    ARG_SERVER_URL,
                    new Command.Arg("port", "Localhost server port for app/proxy mode", false, "7777"),
                    new Command.Arg("minimised", "Start in the tray with no window (used by the login item)", false, "false")
            ),
            Arrays.asList(
                    PEERGOS,
                    SHELL,
                    SYNC,
                    FUSE,
                    WEBDAV,
                    QuotaCLI.QUOTA,
                    UsageCLI.USAGE,
                    ServerMessages.SERVER_MESSAGES,
                    ServerIdentity.SERVER_IDENTITY,
                    GATEWAY,
                    Mirror.MIRROR,
                    Releases.RELEASE,
                    MIGRATE,
                    VERSION,
                    HOME,
                    IDENTITY,
                    PROXY,
                    ServerAdmin.SERVER_ADMIN,
                    STOP,
                    GcCLI.GC,
                    PKI,
                    PKI_INIT,
                    PKI_ROTATE,
                    IPFS
            )
    );

    public static MultiAddress getLocalMultiAddress(int port) {
        return new MultiAddress("/ip4/127.0.0.1/tcp/" + port);
    }

    public static MultiAddress getLocalBootstrapAddress(int port, Multihash nodeId) {
        return new MultiAddress("/ip4/127.0.0.1/tcp/" + port + "/ipfs/"+ nodeId);
    }

    public static void main(String[] args) {
        if (ThumbnailerWorker.isWorker()) {
            // a packaged app can ship a runtime with no java command, leaving our own launcher as
            // the only way to start the process that ffmpeg is allowed to abort
            try {
                ThumbnailerWorker.main(args);
            } catch (Exception e) {
                e.printStackTrace();
            }
            return;
        }
        // Netty uses thread count twice the number of CPUs, this undoes that
        System.getProperties().setProperty("io.netty.eventLoopThreads", "2");
        BlockedCertificates.install();
        try {
            Args a = Args.parse(args);
            if (PkiNodeIdMigration.migrateConfig(a.getConfigFile()))
                a = Args.parse(args);
            Builder.setClientConfig(a.getConfigFile());
            MAIN.main(a);
        } catch (Throwable e) {
            e.printStackTrace();
            Logging.LOG().log(Level.SEVERE, e, () -> e.getMessage());
            System.exit(-1);
        }
    }
}
