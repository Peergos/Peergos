package peergos.server.tests;

import com.sun.net.httpserver.HttpServer;
import org.eclipse.jetty.server.Server;
import org.junit.*;
import peergos.server.*;
import peergos.server.net.*;
import peergos.server.storage.*;
import peergos.server.tests.util.*;
import peergos.server.webdav.*;
import peergos.shared.*;
import peergos.shared.util.*;

import java.io.*;
import java.net.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;

/** localhost is both 127.0.0.1 and [::1], so the servers we open there have to answer on both */
public class LocalhostTests {
    private final Crypto crypto = Main.initCrypto();
    private final int port = TestPorts.getPort();

    @Before
    public void needsIpv6() {
        try {
            assertFree("::1");
        } catch (IOException e) {
            Assume.assumeNoException(e);
        }
    }

    private UserService startPage() throws IOException {
        UserService service = new UserService(new RAMStorage(crypto.hasher), null, crypto, null, null, null, null, null,
                null, null, null, Optional.empty(), Optional.empty(), Optional.empty());
        service.initAndStart(new InetSocketAddress("localhost", port), List.of(), Optional.empty(), Optional.empty(),
                List.of(), List.of(), List.of(), true, Optional.empty(), Optional.empty(), Optional.empty(), false, false, 10, 10);
        return service;
    }

    private Server startDrive() {
        return WebdavServer.startNonBlocking(port, "user", "password", (WebdavFileSystem) null, "basic", false, false);
    }

    private String statusLine(String address) throws IOException {
        try (Socket socket = new Socket(address, port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: localhost:" + port + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            return new BufferedReader(new InputStreamReader(socket.getInputStream())).readLine();
        }
    }

    private void assertFree(String address) throws IOException {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(address, port));
        }
    }

    @Test
    public void pageAnswersOnBoth() throws Exception {
        UserService service = startPage();
        Assert.assertNotNull(statusLine("127.0.0.1"));
        Assert.assertEquals(statusLine("127.0.0.1"), statusLine("::1"));
        service.stop();
        assertFree("127.0.0.1");
        assertFree("::1");
    }

    @Test
    public void driveAnswersOnBoth() throws Exception {
        Server server = startDrive();
        Assert.assertEquals("HTTP/1.1 401 Unauthorized", statusLine("127.0.0.1"));
        Assert.assertEquals("HTTP/1.1 401 Unauthorized", statusLine("::1"));
        server.stop();
        assertFree("127.0.0.1");
        assertFree("::1");
    }

    @Test
    public void neitherStartsIfOneIsTaken() throws Exception {
        try (ServerSocket other = new ServerSocket()) {
            other.bind(new InetSocketAddress("::1", port));
            try {
                startPage();
                Assert.fail("The page was served beside another program's");
            } catch (BindException expected) {}
            assertFree("127.0.0.1");
            Server server = null;
            try {
                server = startDrive();
            } catch (RuntimeException expected) {}
            Assert.assertNull("The drive was served beside another program's", server);
            assertFree("127.0.0.1");
        }
    }

    private boolean isOurs(LocalApiAuth auth, int portItRunsOn, Path peergosDir) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", port), 0);
        server.createContext("/" + Constants.LOCAL_AUTH, new LocalAuthHandler(auth, portItRunsOn));
        server.start();
        try {
            return LocalApiAuth.isOurs(port, peergosDir);
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void onlyOurOwnServerCanProveItIsOurs() throws Exception {
        Path peergosDir = Files.createTempDirectory("peergos-localhost");
        LocalApiAuth ours = new LocalApiAuth();
        ours.writeTokenFile(peergosDir);
        Assert.assertTrue(isOurs(ours, port, peergosDir));
        Assert.assertFalse(isOurs(new LocalApiAuth(), port, peergosDir));
        Assert.assertFalse("An answer passed on from ours, on another port, was accepted", isOurs(ours, port + 1, peergosDir));
        Assert.assertFalse("Nothing is running", LocalApiAuth.isOurs(port, peergosDir));
    }
}
