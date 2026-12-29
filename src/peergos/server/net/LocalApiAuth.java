package peergos.server.net;

import com.sun.net.httpserver.*;
import peergos.shared.util.*;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.*;
import javax.crypto.spec.*;

/** The per launch secret every local only api requires.
 *
 *  Loopback is shared by every process on the machine, and on android by every app, none of
 *  which send the headers a browser does. So only our own ui is given this, by opening it at
 *  a url with a single use launch code that the page swaps for the secret. A code that ends
 *  up on a command line is then worthless once the page has used it.
 */
public class LocalApiAuth {
    public static final String HEADER = "X-Peergos-Local-Token";
    public static final String LAUNCH_PARAM = "local-auth";
    public static final String TOKEN_FILENAME = "local-api.token";

    private static final SecureRandom rnd = new SecureRandom();

    /** Starts the token of every version that can prove it is ours, so one in use is never sent to a program that can't */
    private static final String PROVABLE = "p-";

    private final byte[] secret = (PROVABLE + randomHex()).getBytes(StandardCharsets.UTF_8);
    private final Set<String> launchCodes = ConcurrentHashMap.newKeySet();

    public String newLaunchCode() {
        String code = randomHex();
        launchCodes.add(code);
        return code;
    }

    public String launchUrl(int port) {
        return "http://localhost:" + port + "/?" + LAUNCH_PARAM + "=" + newLaunchCode();
    }

    public Optional<String> redeem(String code) {
        if (code == null || ! launchCodes.remove(code))
            return Optional.empty();
        return Optional.of(new String(secret, StandardCharsets.UTF_8));
    }

    public boolean isAuthorised(HttpExchange exchange) {
        List<String> supplied = exchange.getRequestHeaders().get(HEADER);
        return supplied != null && supplied.size() == 1 &&
                MessageDigest.isEqual(secret, supplied.get(0).getBytes(StandardCharsets.UTF_8));
    }

    /** For the cli, which can't be handed a launch code: it can call us if it can read this. */
    public void writeTokenFile(Path peergosDir) throws IOException {
        writeOwnerOnly(peergosDir.resolve(TOKEN_FILENAME), new String(secret, StandardCharsets.UTF_8));
    }

    public static Optional<String> readTokenFile(Path peergosDir) {
        try {
            return Optional.of(Files.readString(peergosDir.resolve(TOKEN_FILENAME)).trim());
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /** Any program can answer on a port and say it is Peergos, so before it is sent anything it has to show that it
     *  holds the secret in our token file. The port is part of the proof, or it could be fetched from the real one. */
    public static boolean isOurs(int port, Path peergosDir) {
        try {
            String nonce = randomHex(), answer = post(port, Optional.empty(), Constants.LOCAL_AUTH + "prove?nonce=" + nonce);
            return MessageDigest.isEqual(proof(readTokenFile(peergosDir).orElseThrow(), nonce, port).getBytes(StandardCharsets.UTF_8),
                    answer.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    /** Whether the server that wrote our token file, if any, is from before servers could prove they are ours */
    public static boolean isFromOlderVersion(Path peergosDir) {
        return readTokenFile(peergosDir).map(t -> ! t.startsWith(PROVABLE)).orElse(true);
    }

    public String proof(String nonce, int port) {
        return proof(new String(secret, StandardCharsets.UTF_8), nonce, port);
    }

    private static String proof(String secret, String nonce, int port) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return ArrayOps.bytesToHex(mac.doFinal((port + ":" + nonce).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** POST to a local only api of the server on this machine, as the cli */
    public static String post(int port, Path peergosDir, String apiPath) throws IOException, InterruptedException {
        return post(port, readTokenFile(peergosDir), apiPath);
    }

    private static String post(int port, Optional<String> token, String apiPath) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/" + apiPath))
                .POST(HttpRequest.BodyPublishers.noBody());
        token.ifPresent(t -> req.header(HEADER, t));
        HttpResponse<String> res;
        try { // a timeout set on the request would end with the headers
            res = client.sendAsync(req.build(), HttpResponse.BodyHandlers.ofString()).get(10, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException(e);
        }
        if (res.statusCode() != 200)
            throw new IOException("Local api " + apiPath + " returned " + res.statusCode()
                    + res.headers().firstValue("Trailer").map(t -> ": " + URLDecoder.decode(t, StandardCharsets.UTF_8)).orElse(""));
        return res.body();
    }

    static void writeOwnerOnly(Path file, String contents) throws IOException {
        Files.deleteIfExists(file);
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            Files.createFile(file);
        }
        Files.writeString(file, contents);
    }

    private static String randomHex() {
        byte[] raw = new byte[32];
        rnd.nextBytes(raw);
        return ArrayOps.bytesToHex(raw);
    }
}
