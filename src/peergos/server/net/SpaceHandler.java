package peergos.server.net;

import com.sun.net.httpserver.*;
import peergos.server.util.*;
import peergos.server.util.Logging;
import peergos.shared.crypto.asymmetric.PublicSigningKey;
import peergos.shared.cbor.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.storage.*;
import peergos.shared.util.*;

import java.io.*;
import java.util.*;
import java.util.function.*;
import java.util.logging.*;

/** This is the http endpoint for SpaceUsage calls
 *
 */
public class SpaceHandler implements HttpHandler {
    private static final Logger LOG = Logging.LOG();

    private final SpaceUsage spaceUsage;
    private final boolean isPublicServer;

    public SpaceHandler(SpaceUsage spaceUsage, boolean isPublicServer) {
        this.spaceUsage = spaceUsage;
        this.isPublicServer = isPublicServer;
    }

    public void handle(HttpExchange exchange)
    {
        long t1 = System.currentTimeMillis();
        String path = exchange.getRequestURI().getPath();
        if (path.startsWith("/"))
            path = path.substring(1);
        String[] subComponents = path.substring(Constants.SPACE_USAGE_URL.length()).split("/");
        String method = subComponents[0];

        Map<String, List<String>> params = HttpUtil.parseQuery(exchange.getRequestURI().getQuery());
        Function<String, String> last = key -> params.get(key).get(params.get(key).size() - 1);
        PublicKeyHash owner = PublicKeyHash.fromString(params.get("owner").get(0));

        Cborable result;
        try {
            if (! HttpUtil.allowedQuery(exchange, isPublicServer)) {
                exchange.sendResponseHeaders(405, 0);
                return;
            }

            switch (method) {
                case "payment-properties": {
                    byte[] signedTime = ArrayOps.hexToBytes(last.apply("auth"));
                    boolean newClientSecret = Boolean.parseBoolean(last.apply("new-client-secret"));
                    result = spaceUsage.getPaymentProperties(owner, newClientSecret, signedTime).join().toCbor();
                    break;
                }
                case "usage": {
                    byte[] signedTime = ArrayOps.hexToBytes(last.apply("auth"));
                    boolean localUsage = params.containsKey("local") ?
                            Boolean.parseBoolean(last.apply("local")) :
                            false;
                    long usage = spaceUsage.getUsage(owner, signedTime, localUsage).join();
                    result = new CborObject.CborLong(usage);
                    break;
                }
                case "quota": {
                    byte[] signedTime = ArrayOps.hexToBytes(last.apply("auth"));
                    long quota = spaceUsage.getQuota(owner, signedTime).join();
                    result = new CborObject.CborLong(quota);
                    break;
                }
                case "request": {
                    byte[] signedReq = ArrayOps.hexToBytes(last.apply("req"));
                    result = spaceUsage.requestQuota(owner, signedReq,  0).join();
                    break;
                }
                case "set-writer-quota": {
                    byte[] signedReq = ArrayOps.hexToBytes(last.apply("req"));
                    result = new CborObject.CborBoolean(spaceUsage.setWriterQuota(owner, signedReq).join());
                    break;
                }
                case "writer-quotas": {
                    byte[] signedRequest = ArrayOps.hexToBytes(last.apply("auth"));
                    result = new CborObject.CborList(spaceUsage.getWriterQuotas(owner, signedRequest).join());
                    break;
                }
                case "writer-usage": {
                    byte[] signedRequest = params.containsKey("auth") ?
                            ArrayOps.hexToBytes(last.apply("auth")) :
                            Serialize.readFully(exchange.getRequestBody(), 16 * 1024 + PublicSigningKey.MAX_SIGNATURE_BYTES);
                    PublicKeyHash writer = PublicKeyHash.fromString(last.apply("writer"));
                    result = spaceUsage.getWriterUsage(owner, writer, signedRequest).join();
                    break;
                }
                default:
                    throw new IOException("Unknown method in StorageHandler!");
            }

            byte[] b = result.serialize();
            exchange.sendResponseHeaders(200, b.length);
            exchange.getResponseBody().write(b);
        } catch (Exception e) {
            HttpUtil.replyError(exchange, e);
        } finally {
            exchange.close();
            long t2 = System.currentTimeMillis();
            LOG.info("SpaceUsage handled " + method + " request in: " + (t2 - t1) + " mS");
        }
    }
}
