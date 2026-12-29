package peergos.server.util;

import com.sun.net.httpserver.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.storage.*;
import peergos.shared.util.*;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.*;
import java.util.stream.*;

public class HttpUtil {

    /** A ceiling for request bodies that carry control messages rather than block data - signatures,
     *  pointer updates, capabilities. The cbor reader's limit is per byte string, not for the whole
     *  body, so the read itself has to be bounded or a body of any size will be parsed into memory. */
    public static final int MAX_CONTROL_BODY_SIZE = 1024 * 1024;

    /** The other address of localhost: browsers and file managers try it before 127.0.0.1, so a local server has to
     *  answer there too, or another program can. Empty without ipv6, and on Android, where the app holds it itself. */
    public static Optional<InetAddress> ipv6Localhost() {
        try {
            InetAddress address = InetAddress.getByName("::1");
            boolean isAndroid = "The Android Project".equals(System.getProperty("java.vm.vendor"));
            return isAndroid || NetworkInterface.getByInetAddress(address) == null ? Optional.empty() : Optional.of(address);
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public static boolean allowedQuery(HttpExchange exchange, boolean isPublicServer) {
        // only allow http POST requests unless we are a public server (not localhost)
        if (! exchange.getRequestMethod().equals("POST") && ! isPublicServer) {
            return false;
        }
        return true;
    }

    /** For replies whose bytes someone else chose: a browser opening one must only ever save it, never render it */
    public static void setDownloadOnlyHeaders(HttpExchange exchange) {
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "application/octet-stream");
        headers.set("Content-Disposition", "attachment");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Content-Security-Policy", "sandbox; default-src 'none'");
    }

    /** A request's signature: in the url, or in the body if it was too big for that (see AuthTransport) */
    public static byte[] signature(HttpExchange exchange, Map<String, List<String>> params, String param) throws IOException {
        return signature(exchange, params, param, 1);
    }

    /** @param signatures how many are nested in it, e.g. an admin's over a request its user has signed */
    public static byte[] signature(HttpExchange exchange, Map<String, List<String>> params, String param, int signatures) throws IOException {
        List<String> inUrl = params.get(param);
        if (inUrl != null)
            return ArrayOps.hexToBytes(inUrl.get(inUrl.size() - 1));
        return Serialize.readFully(exchange.getRequestBody(), 4096 + signatures * PublicSigningKey.MAX_SIGNATURE_BYTES);
    }

    /** Parse a url query string ignoring encoding
     *
     * @param query
     * @return
     */
    public static Map<String, List<String>> parseQuery(String query) {
        if (query == null)
            return Collections.emptyMap();
        if (query.startsWith("?"))
            query = query.substring(1);
        String[] parts = query.split("&");
        Map<String, List<String>> res = new HashMap<>();
        for (String part : parts) {
            int sep = part.indexOf("=");
            String key = part.substring(0, sep);
            String value = part.substring(sep + 1);
            res.putIfAbsent(key, new ArrayList<>());
            res.get(key).add(value);
        }
        return res;
    }

    public static void replyError(HttpExchange exchange, Throwable t) {
        try {
            Logging.LOG().log(Level.WARNING, t.getMessage(), t);
            Throwable reported = t.getCause() != null ? t.getCause() : t;
            // some exceptions carry no message, a bad signature among them: encoding null would throw
            // before any reply was sent, and the client would see only a dropped connection
            String message = reported.getMessage() != null ? reported.getMessage() : reported.getClass().getSimpleName();
            exchange.getResponseHeaders().set("Trailer", URLEncoder.encode(message, "UTF-8"));

            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(400, 0);
        } catch (IOException e) {
            Logging.LOG().log(Level.WARNING, e.getMessage(), e);
        }
    }

    public static void replyErrorWithCode(HttpExchange exchange, int httpErrorCode, String message) {
        try {
            exchange.getResponseHeaders().set("Trailer", URLEncoder.encode(message, "UTF-8"));
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(httpErrorCode, 0);
        } catch (IOException e) {
            Logging.LOG().log(Level.WARNING, e.getMessage(), e);
        }
    }

    public static byte[] get(PresignedUrl url) throws IOException {
        return getWithVersion(url).left;
    }

    public static Pair<byte[], String> getWithVersion(PresignedUrl url) throws IOException {
        try {
            if (url.base.startsWith("https://"))
                return getWithVersionHttps(url);
            HttpURLConnection conn = (HttpURLConnection) new URI(url.base).toURL().openConnection();
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(60_000);
            conn.setRequestMethod("GET");
            for (Map.Entry<String, String> e : url.fields.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }

            try {
                int respCode = conn.getResponseCode();
                if (respCode == 502 || respCode == 503)
                    throw new RateLimitException();
                if (respCode == 404)
                    throw new FileNotFoundException();
                try (InputStream in = conn.getInputStream()) {
                    Map<String, String> headers = conn.getHeaderFields().entrySet()
                            .stream()
                            .filter(e -> e.getKey() != null)
                            .collect(Collectors.toMap(e -> e.getKey().toLowerCase(), e -> e.getValue().get(0)));
                    String version = headers.getOrDefault("x-amz-version-id", null);
                    return new Pair<>(Serialize.readFully(in), version);
                }
            } catch (IOException e) {
                try (InputStream err = conn.getErrorStream()){
                    if (err == null)
                        throw e;
                    byte[] errBody = Serialize.readFully(err);
                    throw new IOException(new String(errBody), e);
                }
            }
        } catch (URISyntaxException e) {
            throw new RuntimeException(e);
        }
    }

    public static Pair<byte[], String> getWithVersionHttps(PresignedUrl url) throws IOException {
        URI original;
        try {
            original = new URI(url.base);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
        try {
            return NettyPinnedHttps.get(original, url.fields);
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException)
                throw (IOException) cause;
            if (cause instanceof RuntimeException)
                throw (RuntimeException) cause;
            throw e;
        } catch (IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static Map<String, List<String>> head(PresignedUrl head) throws IOException {
        if (head.base.startsWith("https://")) {
            URI original;
            try {
                original = new URI(head.base);
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException(e);
            }
            try {
                return NettyPinnedHttps.head(original, head.fields);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        try {
            HttpURLConnection conn = (HttpURLConnection) new URI(head.base).toURL().openConnection();
            conn.setRequestMethod("HEAD");
            for (Map.Entry<String, String> e : head.fields.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }

            try {
                int respCode = conn.getResponseCode();
                if (respCode == 200)
                    return conn.getHeaderFields();
                if (respCode == 502 || respCode == 503)
                    throw new RateLimitException();
                if (respCode == 404)
                    throw new FileNotFoundException();
                throw new IllegalStateException("HTTP " + respCode);
            } catch (IOException e) {
                try (InputStream err = conn.getErrorStream()) {
                    if (err == null)
                        throw e;
                    byte[] errBody = Serialize.readFully(err);
                    throw new IOException(new String(errBody));
                }
            }
        } catch (URISyntaxException e) {
            throw new RuntimeException(e);
        }
    }

    public static Pair<byte[], String> putWithVersion(PresignedUrl target, byte[] body) throws IOException {
        return putOrPostWithVersion("PUT", target, body);
    }

    public static byte[] post(PresignedUrl target, byte[] body) throws IOException {
        return putOrPostWithVersion("POST", target, body).left;
    }

    private static Pair<byte[], String> putOrPostWithVersion(String method, PresignedUrl target, byte[] body) throws IOException {
        if (target.base.startsWith("https://")) {
            URI original;
            try {
                original = new URI(target.base);
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException(e);
            }

            try {
                return NettyPinnedHttps.putOrPost(method, original, target.fields, body);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URI(target.base).toURL().openConnection();
            conn.setRequestMethod(method);
            for (Map.Entry<String, String> e : target.fields.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            conn.setDoOutput(true);
            OutputStream out = conn.getOutputStream();
            out.write(body);
            out.flush();
            out.close();

            int httpCode = conn.getResponseCode();
            if (httpCode == 502 || httpCode == 503)
                throw new RateLimitException();
            try (InputStream in = conn.getInputStream()) {
                Map<String, String> headers = conn.getHeaderFields().entrySet()
                        .stream()
                        .filter(e -> e.getKey() != null)
                        .collect(Collectors.toMap(e -> e.getKey().toLowerCase(), e -> e.getValue().get(0)));
                String version = headers.getOrDefault("x-amz-version-id", null);
                return new Pair(Serialize.readFully(in), version);
            }
        } catch (ConnectException e) {
            throw new RateLimitException();
        } catch (IOException e) {
            if (conn != null) {
                try (InputStream err = conn.getErrorStream()) {
                    if (err != null) {
                        byte[] errBody = Serialize.readFully(err);
                        throw new IOException(new String(errBody));
                    }
                }
            }
            throw new RuntimeException(e);
        } catch (URISyntaxException e) {
            throw new RuntimeException(e);
        }
    }

    public static void delete(PresignedUrl target) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URI(target.base).toURL().openConnection();
        conn.setRequestMethod("DELETE");
        for (Map.Entry<String, String> e : target.fields.entrySet()) {
            conn.setRequestProperty(e.getKey(), e.getValue());
        }

        try {
            int code = conn.getResponseCode();
            if (code == 204)
                return;
            if (code == 502 || code == 503)
                throw new RateLimitException();
            try (InputStream in = conn.getInputStream()) {
                byte[] body = Serialize.readFully(in);
                throw new IllegalStateException("HTTP " + code + "-" + body);
            }
        } catch (IOException e) {
            try (InputStream err = conn.getErrorStream()) {
                byte[] errBody = Serialize.readFully(err);
                throw new IllegalStateException(new String(errBody), e);
            }
        }
    }

    public static URL toURL(String url) {
        try {
            return new URI(url).toURL();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
