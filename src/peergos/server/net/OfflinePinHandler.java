package peergos.server.net;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import peergos.server.storage.OfflinePinner;
import peergos.server.util.HttpUtil;
import peergos.server.util.Logging;
import peergos.shared.crypto.hash.PublicKeyHash;
import peergos.shared.io.ipfs.api.JSONParser;
import peergos.shared.storage.ChunkMirrorCap;
import peergos.shared.util.Constants;
import peergos.shared.util.Serialize;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/** Local only api for choosing which champ mappings are kept available offline.
 *
 *  add:    {"owner": pkh, "writer": pkh, "caps": [ChunkMirrorCap.encodeToString()]}
 *  remove: {"writer": pkh, "caps": [...]}, only the map keys are used
 *  status: {}
 */
public class OfflinePinHandler implements HttpHandler {
    private static final Logger LOG = Logging.LOG();

    private final OfflinePinner pinner;

    public OfflinePinHandler(OfflinePinner pinner) {
        this.pinner = pinner;
    }

    @Override
    public void handle(HttpExchange exchange) {
        try {
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/"))
                path = path.substring(1);
            String action = path.substring(Constants.OFFLINE.length());
            byte[] body = Serialize.readFully(exchange.getRequestBody());
            Map<String, Object> json = body.length == 0 ?
                    Collections.emptyMap() :
                    (Map<String, Object>) JSONParser.parse(new String(body, StandardCharsets.UTF_8));

            switch (action) {
                case "add": {
                    pinner.add(PublicKeyHash.fromString((String) json.get("owner")),
                            PublicKeyHash.fromString((String) json.get("writer")),
                            caps(json));
                    reply(exchange, Map.of("ok", true));
                    break;
                }
                case "remove": {
                    boolean removed = pinner.remove(PublicKeyHash.fromString((String) json.get("writer")),
                            caps(json).stream().map(c -> c.mapKey).collect(Collectors.toList()));
                    reply(exchange, Map.of("ok", removed));
                    break;
                }
                case "status":
                    reply(exchange, pinner.status());
                    break;
                default:
                    exchange.sendResponseHeaders(404, 0);
            }
        } catch (Exception e) {
            LOG.log(Level.WARNING, e.getMessage(), e);
            HttpUtil.replyError(exchange, e);
        } finally {
            exchange.close();
        }
    }

    private static List<ChunkMirrorCap> caps(Map<String, Object> json) {
        return ((List<String>) json.get("caps")).stream()
                .map(ChunkMirrorCap::fromString)
                .collect(Collectors.toList());
    }

    private static void reply(HttpExchange exchange, Object payload) throws java.io.IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        byte[] res = JSONParser.toString(payload).getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, res.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(res);
        }
    }
}
