package peergos.server.net;

import com.sun.net.httpserver.*;
import peergos.server.util.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.routing.*;
import peergos.shared.util.*;

import java.io.*;
import java.util.*;
import java.util.logging.*;
import java.util.stream.*;

/** The http endpoint for IdentityRouting calls from clients hosted here. */
public class IdentityRoutingHandler implements HttpHandler {
    private static final Logger LOG = Logging.LOG();
    // a record or request signed by an SLH-DSA identity carries a 17 KB signature, beside a recovery copy
    private static final int MAX_BODY = 256 * 1024;

    /** Record requests from one address: anyone can make them, and one for an identity hosted elsewhere may make
     *  this server ask that identity's providers.
     */
    public static final peergos.server.routing.RateLimits.Rate RECORDS_PER_ADDRESS = new peergos.server.routing.RateLimits.Rate(120, 500);

    /** Requests from one address that check a signature or store something. Rare for a user, so a client behind a
     *  proxy that sends no forwarded address, which all look local, is not limited.
     */
    public static final peergos.server.routing.RateLimits.Rate WRITES_PER_ADDRESS = new peergos.server.routing.RateLimits.Rate(30, 2_000);
    private static final Set<String> WRITES = Set.of("commit", "copy", "recovery-data", "recover", "add-hint", "move", "approve-rotation");

    private final IdentityRouting routing;
    private final boolean isPublicServer;
    private final peergos.server.routing.RateLimits.TokenBuckets<String> writeRequests =
            new peergos.server.routing.RateLimits.TokenBuckets<>(WRITES_PER_ADDRESS, System::currentTimeMillis);
    private final peergos.server.routing.RateLimits.TokenBuckets<String> recordRequests =
            new peergos.server.routing.RateLimits.TokenBuckets<>(RECORDS_PER_ADDRESS, System::currentTimeMillis);

    public IdentityRoutingHandler(IdentityRouting routing, boolean isPublicServer) {
        this.routing = routing;
        this.isPublicServer = isPublicServer;
    }

    /** The address a request came from. Behind a reverse proxy on this machine that is the last address the proxy
     *  added to X-Forwarded-For, as any before it were sent by the client and can be anything.
     */
    private static String client(HttpExchange exchange) {
        return client(exchange.getRemoteAddress().getAddress(), exchange.getRequestHeaders().get("X-Forwarded-For"));
    }

    public static String client(java.net.InetAddress addr, List<String> forwarded) {
        if (addr == null)
            return "local";
        if (addr.isLoopbackAddress()) {
            if (forwarded == null || forwarded.isEmpty())
                return "local";
            String all = forwarded.get(forwarded.size() - 1);
            String last = all.substring(all.lastIndexOf(',') + 1).trim();
            try {
                return key(java.net.InetAddress.ofLiteral(last));
            } catch (IllegalArgumentException e) {
                return "local";
            }
        }
        return key(addr);
    }

    private static String key(java.net.InetAddress addr) {
        byte[] raw = addr.getAddress();
        // one IPv6 customer holds a /64 at least
        return ArrayOps.bytesToHex(raw.length == 16 ? Arrays.copyOf(raw, 8) : raw);
    }

    public void handle(HttpExchange exchange) {
        String path = exchange.getRequestURI().getPath();
        if (path.startsWith("/"))
            path = path.substring(1);
        String method = path.substring(Constants.IDENTITY_ROUTING_URL.length());
        Map<String, List<String>> params = HttpUtil.parseQuery(exchange.getRequestURI().getQuery());
        try {
            if (! HttpUtil.allowedQuery(exchange, isPublicServer)) {
                exchange.sendResponseHeaders(405, 0);
                return;
            }
            if (WRITES.contains(method)) {
                String client = client(exchange);
                if (! client.equals("local") && ! writeRequests.tryTake(client)) {
                    HttpUtil.replyErrorWithCode(exchange, 429, "Too many routing requests");
                    return;
                }
            }
            Cborable result;
            switch (method) {
                case "running":
                    result = new CborObject.CborBoolean(routing.runsLog().join());
                    break;
                case "recovery-open":
                    result = new CborObject.CborBoolean(routing.recoveryOpen().join());
                    break;
                case "status":
                    result = routing.status(identity(params)).join();
                    break;
                case "records":
                    // only an answer that makes this server ask others is limited, so the clients of one address, or
                    // of a proxy that sends no forwarded address, don't slow each other's checks of identity keys
                    if (! answersLocally(identity(params)) && ! recordRequests.tryTake(client(exchange))) {
                        HttpUtil.replyErrorWithCode(exchange, 429, "Too many requests for routing records");
                        return;
                    }
                    boolean rotationsOnly = params.containsKey("rotations");
                    result = new CborObject.CborList((rotationsOnly ?
                            routing.rotations(identity(params)) :
                            routing.records(identity(params))).join().stream()
                            .map(RecordType::tag)
                            .collect(Collectors.toList()));
                    break;
                case "commit": {
                    CborObject.CborMap m = (CborObject.CborMap) body(exchange);
                    result = new CborObject.CborBoolean(routing.commit(IdentityInception.fromCbor(m.get("r")),
                            RecoveryCopy.WrappedKey.fromCbor(m.get("w")), RecoveryCopy.fromCbor(m.get("c"))).join());
                    break;
                }
                case "approve-rotation":
                    result = routing.approveRotation(IdentityRouting.ApprovalRequest.fromCbor(body(exchange))).join();
                    break;
                case "copy":
                    result = new CborObject.CborBoolean(routing.addRecoveryCopy(identity(params),
                            Serialize.readFully(exchange.getRequestBody(), MAX_BODY)).join());
                    break;
                case "recovery-data": {
                    CborObject.CborMap m = (CborObject.CborMap) body(exchange);
                    result = routing.recoveryData(identity(params), PublicSigningKey.fromCbor(m.get("k")), m.getByteArray("s")).join();
                    break;
                }
                case "recover": {
                    CborObject.CborMap m = (CborObject.CborMap) body(exchange);
                    result = new CborObject.CborBoolean(routing.recover(identity(params), IdentityRotation.fromCbor(m.get("r")),
                            RecoveryCopy.WrappedKey.fromCbor(m.get("w")), RecoveryCopy.fromCbor(m.get("c"))).join());
                    break;
                }
                case "lookup": {
                    String username = params.get("username").get(0);
                    if (! username.matches(Usernames.REGEX))
                        throw new IllegalStateException("Invalid username");
                    result = routing.lookup(username, Cid.decodePeerId(params.get("server").get(0))).join()
                            .<Cborable>map(h -> h)
                            .orElse(new CborObject.CborNull());
                    break;
                }
                case "hint":
                    result = routing.hint().join();
                    break;
                case "add-hint": {
                    CborObject.CborMap m = (CborObject.CborMap) body(exchange);
                    result = new CborObject.CborList(routing.addHint(identity(params), m.getByteArray("t"),
                                    ServerHint.fromCbor(m.get("h")), m.getOptional("i", PublicKeyHash::fromCbor)).join().stream()
                            .map(CborObject.CborString::new)
                            .collect(Collectors.toList()));
                    break;
                }
                case "move":
                    result = new CborObject.CborBoolean(routing.move(identity(params),
                            IdentityMove.fromCbor(CborObject.fromByteArray(Serialize.readFully(exchange.getRequestBody(), MAX_BODY)))).join());
                    break;
                default:
                    throw new IOException("Unknown method in IdentityRoutingHandler!");
            }
            byte[] b = result.serialize();
            exchange.sendResponseHeaders(200, b.length);
            exchange.getResponseBody().write(b);
        } catch (Exception e) {
            LOG.log(Level.FINE, "Identity routing " + method + " failed: " + e.getMessage(), e);
            HttpUtil.replyError(exchange, e);
        } finally {
            exchange.close();
        }
    }

    private boolean answersLocally(PublicKeyHash identity) {
        return routing instanceof peergos.server.routing.HostedIdentityRouting &&
                ((peergos.server.routing.HostedIdentityRouting) routing).answersLocally(identity);
    }

    private static PublicKeyHash identity(Map<String, List<String>> params) {
        return PublicKeyHash.fromString(params.get("identity").get(0));
    }

    private static Cborable body(HttpExchange exchange) throws IOException {
        return CborObject.fromByteArray(Serialize.readFully(exchange.getRequestBody(), MAX_BODY));
    }
}
