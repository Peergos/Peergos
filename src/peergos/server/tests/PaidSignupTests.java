package peergos.server.tests;

import com.sun.net.httpserver.*;
import org.junit.*;
import peergos.server.*;
import peergos.server.corenode.*;
import peergos.server.storage.*;
import peergos.server.storage.admin.*;
import peergos.server.tests.util.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.storage.controller.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** Paid signups, with SLH-DSA and Ed25519 identities, against a stand in for the payment server. A paid instance needs
 *  a pki elsewhere, as the pki signs its users up without payment.
 */
public class PaidSignupTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Random random = new Random(97);
    private static final long PLAN = 200L * 1024 * 1024 * 1024;
    private static PaymentServer payments;
    private static NetworkAccess paid;
    private static SignUpFilter signups;
    private static boolean before;

    /** Answers HttpQuotaAdmin's calls as the payment server's QuotaHandler does, checking each signature against the
     *  key the peergos server serves, but holding its state in memory and taking a card instead of a Stripe payment.
     */
    static class PaymentServer implements AutoCloseable {
        static final int MAX_SIGNATURE_BODY = 64 * 1024;

        final HttpServer server;
        volatile ContentAddressedStorage dht;
        final Map<String, Long> quotas = new ConcurrentHashMap<>();
        final Map<String, Long> desired = new ConcurrentHashMap<>();
        final Map<String, String> signupOwners = new ConcurrentHashMap<>();
        final Set<String> cards = ConcurrentHashMap.newKeySet();
        // the calls that carried a signature, and whether it came in the body
        final List<String> signed = Collections.synchronizedList(new ArrayList<>());

        PaymentServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/" + HttpQuotaAdmin.QUOTA_URL, this::handle);
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        PaymentProperties properties(String username) {
            return new PaymentProperties("http://localhost:7000", Optional.of("client-secret"), 0,
                    desired.getOrDefault(username, 0L), false, Optional.empty(), 0);
        }

        long quota(String username) {
            Long quota = quotas.get(username);
            if (quota == null)
                throw new IllegalStateException("No such user " + username);
            return quota;
        }

        byte[] signature(HttpExchange ex, Map<String, String> params, String name) throws IOException {
            String hex = params.get(name);
            if (hex != null) {
                signed.add(ex.getRequestURI().getPath() + " url");
                return ArrayOps.hexToBytes(hex);
            }
            byte[] body = ex.getRequestBody().readNBytes(MAX_SIGNATURE_BODY + 1);
            if (body.length > MAX_SIGNATURE_BODY)
                throw new IllegalArgumentException("Signature too big");
            if (body.length == 0)
                throw new IllegalArgumentException("Missing parameter " + name);
            signed.add(ex.getRequestURI().getPath() + " body");
            return body;
        }

        private void handle(HttpExchange ex) throws IOException {
            String method = ex.getRequestURI().getPath().substring(("/" + HttpQuotaAdmin.QUOTA_URL).length());
            try {
                Map<String, String> params = parseRawQuery(ex.getRequestURI().getRawQuery());
                java.util.function.Function<String, String> param = k -> Optional.ofNullable(params.get(k))
                        .orElseThrow(() -> new IllegalArgumentException("Missing parameter " + k));
                Cborable result = switch (method) {
                    case HttpQuotaAdmin.SIGNUPS -> new AllowedSignups(false, true);
                    case HttpQuotaAdmin.ALLOWED -> new CborObject.CborBoolean(quotas.containsKey(param.apply("username")));
                    case HttpQuotaAdmin.CREATE_PAID -> {
                        String username = param.apply("username");
                        quotas.putIfAbsent(username, 0L);
                        if (params.containsKey("owner"))
                            signupOwners.put(username, PublicKeyHash.fromString(param.apply("owner")).toString());
                        yield properties(username);
                    }
                    case HttpQuotaAdmin.REMOVE_DESIRED -> {
                        desired.remove(param.apply("username"));
                        yield new CborObject.CborBoolean(true);
                    }
                    case HttpQuotaAdmin.QUOTA_PRIVATE -> new CborObject.CborLong(quota(param.apply("username")));
                    case HttpQuotaAdmin.QUOTA_PRIVATE_TIME -> new CborObject.CborBoolean(quotas.getOrDefault(param.apply("username"), 0L) > 0);
                    case HttpQuotaAdmin.USERNAMES -> new CborObject.CborList(quotas.keySet().stream()
                            .map(CborObject.CborString::new).collect(Collectors.toList()));
                    case HttpQuotaAdmin.PAYMENT_PROPERTIES -> {
                        PublicKeyHash owner = PublicKeyHash.fromString(param.apply("owner"));
                        TimeLimited.isAllowedTime(signature(ex, params, "auth"), 120, dht, owner);
                        yield properties(param.apply("username"));
                    }
                    case HttpQuotaAdmin.PAYMENT_PROPERTIES_PRIVATE -> properties(param.apply("username"));
                    case HttpQuotaAdmin.QUOTA_PUBLIC -> {
                        PublicKeyHash owner = PublicKeyHash.fromString(param.apply("owner"));
                        TimeLimited.isAllowedTime(signature(ex, params, "auth"), 120, dht, owner);
                        yield new CborObject.CborLong(quota(param.apply("username")));
                    }
                    case HttpQuotaAdmin.REQUEST_QUOTA -> {
                        PublicKeyHash owner = PublicKeyHash.fromString(param.apply("owner"));
                        String username = param.apply("username");
                        SpaceUsage.SpaceRequest req = QuotaAdmin.parseQuotaRequest(owner, signature(ex, params, "req"), dht);
                        if (! req.username.equals(username))
                            throw new IllegalStateException("Space request for " + req.username + " signed by " + username);
                        if ("true".equals(params.get("signup")) && ! owner.toString().equals(signupOwners.get(username)))
                            throw new IllegalStateException("Signup by an identity other than the one that started it");
                        desired.put(username, req.getSizeInBytes());
                        // a saved card is charged at once
                        if (cards.contains(username))
                            quotas.put(username, req.getSizeInBytes());
                        yield properties(username);
                    }
                    default -> throw new IllegalStateException("Unknown method " + method);
                };
                byte[] body = result.serialize();
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
            } catch (Exception e) {
                ex.getResponseHeaders().set("Trailer", URLEncoder.encode(String.valueOf(e.getMessage()), "UTF-8"));
                ex.sendResponseHeaders(400, -1);
            } finally {
                ex.close();
            }
        }

        static Map<String, String> parseRawQuery(String raw) {
            Map<String, String> res = new HashMap<>();
            if (raw == null || raw.isEmpty())
                return res;
            for (String part : raw.split("&")) {
                int sep = part.indexOf("=");
                String key = URLDecoder.decode(sep < 0 ? part : part.substring(0, sep), java.nio.charset.StandardCharsets.UTF_8);
                String value = sep < 0 ? "" : URLDecoder.decode(part.substring(sep + 1), java.nio.charset.StandardCharsets.UTF_8);
                if (res.put(key, value) != null)
                    throw new IllegalArgumentException("Repeated parameter " + key);
            }
            return res;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    @BeforeClass
    public static void init() throws Exception {
        before = SigningKeyPair.SLHDSA_IDENTITIES;
        payments = new PaymentServer();
        Args pkiArgs = UserTests.buildArgs()
                .with("useIPFS", "true")
                .with("async-bootstrap", "true")
                .removeArg(IpfsWrapper.IPFS_BOOTSTRAP_NODES);
        UserService pki = Main.PKI_INIT.main(pkiArgs).localApi;
        PublicKeyHash peergosId = pki.coreNode.getPublicKeyHash("peergos").join().get();
        Multihash pkiNodeId = pki.storage.id().join();
        String bootstrapList = Main.getLocalBootstrapAddress(pkiArgs.getInt("ipfs-swarm-port"), pkiNodeId).toString();

        Args paidArgs = UserTests.buildArgs()
                .with(Main.PEERGOS_PATH, Files.createTempDirectory("peergos-paid-" + System.nanoTime()).toString())
                .with("useIPFS", "true")
                .with("async-bootstrap", "false")
                .with("port", "" + TestPorts.getPort())
                .with("pki-node-id", pkiNodeId.toString())
                .with("peergos.identity.hash", peergosId.toString())
                .with("quota-admin-address", "/ip4/127.0.0.1/tcp/" + payments.port())
                .with("max-daily-paid-signups", "1000")
                .with("ipfs-gateway-address", "/ip4/127.0.0.1/tcp/" + TestPorts.getPort())
                .with("ipfs-swarm-port", "" + TestPorts.getTcpAndUdpPort())
                .with(IpfsWrapper.IPFS_BOOTSTRAP_NODES, bootstrapList)
                .with("proxy-target", Main.getLocalMultiAddress(TestPorts.getPort()).toString())
                .with("ipfs-api-address", Main.getLocalMultiAddress(TestPorts.getPort()).toString());
        ServerProcesses paidServer = Main.PEERGOS.main(paidArgs);
        signups = find(paidServer.localApi.coreNode, SignUpFilter.class, Collections.newSetFromMap(new IdentityHashMap<>()));
        paid = Builder.buildNonCachingJavaNetworkAccess(new URL("http://localhost:" + paidArgs.getInt("port")),
                false, 0, Optional.empty(), Optional.empty(), Optional.empty()).get();
        // as the payment server reads keys from its peergos server
        payments.dht = paid.dhtClient;
    }

    /** A burst of paid signups makes each one's proof of work harder, a third within a minute too hard for a test */
    @Before
    public void resetRateLimit() throws Exception {
        java.lang.reflect.Field f = SignUpFilter.class.getDeclaredField("startPaidRateLimiter");
        f.setAccessible(true);
        f.set(signups, new DifficultyGenerator(System.currentTimeMillis(), 1000));
    }

    private static <T> T find(Object from, Class<T> type, Set<Object> seen) throws Exception {
        if (type.isInstance(from))
            return type.cast(from);
        if (from == null || ! from.getClass().getName().startsWith("peergos") || ! seen.add(from))
            return null;
        for (Class<?> c = from.getClass(); c != null; c = c.getSuperclass())
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive())
                    continue;
                f.setAccessible(true);
                T found = find(f.get(from), type, seen);
                if (found != null)
                    return found;
            }
        return null;
    }

    @AfterClass
    public static void reset() {
        SigningKeyPair.SLHDSA_IDENTITIES = before;
        payments.close();
    }

    private static UserContext signUpPaid(String username, String password) {
        return UserContext.signUp(username, password, "", Optional.empty(), id -> {},
                Optional.of(props -> {
                    // the user adds a card on the payment server's page, then picks a plan
                    payments.cards.add(username);
                    return Futures.of(new Plan(PLAN, false));
                }), paid.clear(), crypto, x -> {}).join();
    }

    private static void paidSignup(boolean slh, PublicSigningKey.Type type) {
        SigningKeyPair.SLHDSA_IDENTITIES = slh;
        String username = generateUsername(random), password = generatePassword();
        payments.signed.clear();
        UserContext user = signUpPaid(username, password);
        Assert.assertEquals(type, paid.dhtClient.getSigningKey(user.signer.publicKeyHash, user.signer.publicKeyHash)
                .join().get().type());
        Assert.assertEquals(PLAN, (long) payments.quotas.get(username));

        // what the account page asks for, twice, as the second goes by what the first learnt
        for (int i = 0; i < 2; i++) {
            Assert.assertEquals(PLAN, (long) user.getQuota().join());
            PaymentProperties props = user.getPaymentProperties(false).join();
            Assert.assertEquals(PLAN, props.desiredQuota);
        }
        // a change of plan
        user.requestSpace(2 * PLAN, false).join();
        Assert.assertEquals(2 * PLAN, (long) payments.quotas.get(username));
        Assert.assertEquals(2 * PLAN, (long) user.getQuota().join());

        UserContext again = UserContext.signIn(username, password, UserTests::noMfa, paid.clear(), crypto).join();
        Assert.assertEquals(user.signer.publicKeyHash, again.signer.publicKeyHash);
        Assert.assertEquals(2 * PLAN, (long) again.getQuota().join());

        // quota and payment properties take an auth key, so cost no identity signature
        PublicKeyHash owner = user.signer.publicKeyHash;
        AuthKey key = AuthKey.random(crypto.random, System.currentTimeMillis() + 3600_000L);
        byte[] registration = key.register(owner, paid.coreNode.getHomeServer(username).join().get(), user.signer.secret).join();
        Assert.assertTrue(paid.account.registerAuthKey(username, registration).join());
        byte[] keyed = key.sign(owner, SpaceUsage.QUOTA_PATH, crypto.hasher).join();
        Assert.assertEquals(2 * PLAN, (long) paid.spaceUsage.getQuota(owner, keyed).join());
        byte[] keyedProps = key.sign(owner, SpaceUsage.PAYMENT_PROPERTIES_PATH, crypto.hasher).join();
        Assert.assertEquals(2 * PLAN, paid.spaceUsage.getPaymentProperties(owner, true, keyedProps).join().desiredQuota);
        AuthKey unregistered = AuthKey.random(crypto.random, System.currentTimeMillis() + 3600_000L);
        byte[] unknown = unregistered.sign(owner, SpaceUsage.QUOTA_PATH, crypto.hasher).join();
        try {
            paid.spaceUsage.getQuota(owner, unknown).join();
            Assert.fail("Took an unregistered auth key");
        } catch (CompletionException expected) {}
        byte[] unknownProps = unregistered.sign(owner, SpaceUsage.PAYMENT_PROPERTIES_PATH, crypto.hasher).join();
        try {
            paid.spaceUsage.getPaymentProperties(owner, true, unknownProps).join();
            Assert.fail("Took an unregistered auth key");
        } catch (CompletionException expected) {}

        String transport = slh ? " body" : " url";
        List<String> calls = new ArrayList<>(payments.signed);
        Assert.assertFalse(calls.isEmpty());
        Assert.assertTrue(calls.toString(), calls.stream()
                .allMatch(c -> c.equals("/" + HttpQuotaAdmin.QUOTA_URL + HttpQuotaAdmin.REQUEST_QUOTA + transport)));
    }

    @Test
    public void anSlhdsaIdentitySignsUpAndPays() {
        paidSignup(true, PublicSigningKey.Type.SlhdsaSha2_128f);
    }

    @Test
    public void anEd25519IdentitySignsUpAndPays() {
        paidSignup(false, PublicSigningKey.Type.Ed25519);
    }

    /** The app carries on when its window gets focus back, which can be before the card is saved */
    @Test
    public void aCardAddedAfterTheServerStopsWaitingStillSignsUp() {
        SigningKeyPair.SLHDSA_IDENTITIES = true;
        String username = generateUsername(random);
        ScheduledExecutorService later = Executors.newSingleThreadScheduledExecutor();
        try {
            UserContext user = UserContext.signUp(username, generatePassword(), "", Optional.empty(), id -> {},
                    Optional.of(props -> {
                        later.schedule(() -> payments.cards.add(username), 12, TimeUnit.SECONDS);
                        return Futures.of(new Plan(PLAN, false));
                    }), paid.clear(), crypto, x -> {}).join();
            Assert.assertEquals(PLAN, (long) user.getQuota().join());
        } finally {
            later.shutdownNow();
        }
    }

    @Test
    public void noCardNoAccount() {
        SigningKeyPair.SLHDSA_IDENTITIES = true;
        String username = generateUsername(random);
        try {
            UserContext.signUp(username, generatePassword(), "", Optional.empty(), id -> {},
                    Optional.of(props -> Futures.of(new Plan(PLAN, false))), paid.clear(), crypto, x -> {}).join();
            Assert.fail("Signed up without paying");
        } catch (CompletionException expected) {}
        Assert.assertTrue(paid.coreNode.getChain(username).join().isEmpty());
        Assert.assertEquals(0L, (long) payments.quotas.get(username));
    }
}
