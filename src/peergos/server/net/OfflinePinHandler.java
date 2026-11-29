package peergos.server.net;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import peergos.server.storage.OfflinePinner;
import peergos.server.util.HttpUtil;
import peergos.server.util.Logging;
import peergos.shared.crypto.hash.PublicKeyHash;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.io.ipfs.api.JSONParser;
import peergos.shared.io.ipfs.bases.Multibase;
import peergos.shared.storage.ChunkMirrorCap;
import peergos.shared.util.Constants;
import peergos.shared.util.Serialize;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/** Local only api for choosing which files and folders are kept available offline.
 *
 *  A root is the chosen file or folder's own {"writer": pkh, "mapKey": multibase}.
 *  add:       {"root": root, "groups": [{"owner": pkh, "writer": pkh, "caps": [ChunkMirrorCap.encodeToString()]}]}
 *  login:     {"owner": identity pkh, "groups": [...], "fragments": [cid]} what signing in read, replacing the last
 *             sign in's. Of the fragments its groups list, only those it read are kept.
 *  remove:    {"root": root}
 *  is-pinned: {"root": root}
 *  status:    {}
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
                    Map<String, Object> root = (Map<String, Object>) json.get("root");
                    pinner.add(rootWriter(root), rootMapKey(root), groups(json));
                    reply(exchange, Map.of("ok", true));
                    break;
                }
                case "login": {
                    Set<Cid> read = ((List<String>) json.getOrDefault("fragments", Collections.emptyList())).stream()
                            .map(Cid::decode)
                            .collect(Collectors.toSet());
                    pinner.setLogin(PublicKeyHash.fromString((String) json.get("owner")), groups(json), read);
                    reply(exchange, Map.of("ok", true));
                    break;
                }
                case "remove": {
                    Map<String, Object> root = (Map<String, Object>) json.get("root");
                    reply(exchange, Map.of("ok", pinner.remove(rootWriter(root), rootMapKey(root))));
                    break;
                }
                case "is-pinned": {
                    Map<String, Object> root = (Map<String, Object>) json.get("root");
                    reply(exchange, Map.of("pinned", pinner.isPinned(rootWriter(root), rootMapKey(root))));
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

    private static List<OfflinePinner.Group> groups(Map<String, Object> json) {
        return ((List<Map<String, Object>>) json.get("groups")).stream()
                .map(g -> new OfflinePinner.Group(PublicKeyHash.fromString((String) g.get("owner")),
                        PublicKeyHash.fromString((String) g.get("writer")),
                        ((List<String>) g.get("caps")).stream()
                                .map(ChunkMirrorCap::fromString)
                                .collect(Collectors.toList())))
                .collect(Collectors.toList());
    }

    private static PublicKeyHash rootWriter(Map<String, Object> root) {
        return PublicKeyHash.fromString((String) root.get("writer"));
    }

    private static byte[] rootMapKey(Map<String, Object> root) {
        return Multibase.decode((String) root.get("mapKey"));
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
