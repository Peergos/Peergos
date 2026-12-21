package peergos.server.tests;

import org.junit.*;
import peergos.server.util.*;

import java.io.*;
import java.net.*;
import java.nio.charset.*;
import java.util.*;
import java.util.concurrent.atomic.*;

/** A server like Backblaze, which closes an idle kept-alive connection when the next request on it arrives */
public class JavaPosterClosedConnectionTests {

    private static void readRequest(InputStream in) throws IOException {
        StringBuilder head = new StringBuilder();
        while (! head.toString().endsWith("\r\n\r\n")) {
            int b = in.read();
            if (b < 0)
                throw new EOFException();
            head.append((char) b);
        }
        int length = Arrays.stream(head.toString().split("\r\n"))
                .filter(l -> l.toLowerCase().startsWith("content-length:"))
                .mapToInt(l -> Integer.parseInt(l.substring(15).trim()))
                .findFirst().orElse(0);
        in.readNBytes(length);
    }

    @Test
    public void aPutOnAConnectionTheServerClosedIsSentAgain() throws Exception {
        AtomicInteger answered = new AtomicInteger();
        try (ServerSocket server = new ServerSocket(0)) {
            Thread acceptor = new Thread(() -> {
                while (true) {
                    try {
                        Socket s = server.accept();
                        new Thread(() -> {
                            try (s) {
                                readRequest(s.getInputStream());
                                s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".getBytes(StandardCharsets.US_ASCII));
                                s.getOutputStream().flush();
                                answered.incrementAndGet();
                                readRequest(s.getInputStream());
                            } catch (IOException e) {}
                        }).start();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            String url = "http://localhost:" + server.getLocalPort() + "/block";
            JavaPoster poster = new JavaPoster(new URI(url).toURL(), true);
            for (int i = 0; i < 2; i++)
                Assert.assertEquals("ok", new String(poster.put(url, new byte[1024], Collections.emptyMap(), 10_000).join()));
            Assert.assertEquals(2, answered.get());
        }
    }
}
