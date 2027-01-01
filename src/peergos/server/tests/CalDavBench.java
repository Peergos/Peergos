package peergos.server.tests;

import org.eclipse.jetty.server.Server;
import peergos.server.Builder;
import peergos.server.Main;
import peergos.server.util.Args;
import peergos.server.webdav.MountConfig;
import peergos.server.webdav.WebdavServer;
import peergos.server.webdav.caldav.AppDataStore;
import peergos.server.webdav.caldav.CalendarStore;
import peergos.shared.Crypto;
import peergos.shared.NetworkAccess;
import peergos.shared.user.App;
import peergos.shared.user.UserContext;
import peergos.shared.user.fs.AsyncReader;
import peergos.shared.util.PathUtil;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Times the CalDAV bridge and an Android style sync pass against a calendar of a few thousand
 * events, with every request to the Peergos server delayed to stand in for a real network.
 *
 * <pre>
 *   java -cp dist/Peergos.jar peergos.server.tests.CalDavBench [events] [delayMillis]
 * </pre>
 */
public class CalDavBench {

    private static final String DAV_USER = "bench";
    private static final String DAV_PASSWORD = "bench-pw";

    public static void main(String[] a) throws Exception {
        if (a.length > 0 && a[0].equals("serve")) {
            serve(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
            return;
        }
        int events = a.length > 0 ? Integer.parseInt(a[0]) : 2000;
        int delay = a.length > 1 ? Integer.parseInt(a[1]) : 100;
        int davPort = 8093;

        Crypto crypto = Main.initCrypto();
        Args args = UserTests.buildArgs().with("useIPFS", "false");
        Main.PKI_INIT.main(args);
        Path scratch = args.fromPeergosDir("", "");
        int port = args.getInt("port");
        DelayProxy proxy = new DelayProxy(port, delay, 0);
        String slowUrl = "http://localhost:" + proxy.port + "/";

        NetworkAccess direct = Builder.buildLocalJavaNetworkAccess(port).get();
        String username = "bench" + (System.currentTimeMillis() % 100000);
        String password = "bench-password";
        UserContext writer = PeergosNetworkUtils.ensureSignedUp(username, password, direct, crypto);
        long t0 = System.currentTimeMillis();
        seed(writer, events);
        System.out.println("Seeded " + events + " events in " + (System.currentTimeMillis() - t0) + " ms");

        Server server = WebdavServer.startNonBlocking(davPort, DAV_USER, DAV_PASSWORD, username, password,
                slowUrl, "basic", MountConfig.disabled());
        Dav dav = new Dav("http://localhost:" + davPort + "/dav/calendars/" + username + "/default/");

        System.out.println("\n=== CalDAV bridge, " + delay + " ms per request ===");
        // the bridge logs in lazily; take that out of the first timing
        dav.send("PROPFIND", "", "0", propfind("getctag"));
        Results results = new Results(proxy);
        results.time("PROPFIND depth 1, cold", () -> dav.send("PROPFIND", "", "1", propfind("getetag")));
        results.time("PROPFIND depth 1, warm", () -> dav.send("PROPFIND", "", "1", propfind("getetag")));
        results.time("calendar-query month (data), first", () -> dav.send("REPORT", "", "1", monthQuery()));
        results.time("calendar-query month (data), warm", () -> dav.send("REPORT", "", "1", monthQuery()));

        foreignWrite(writer, 0);
        results.time("foreign write -> getctag", () -> dav.send("PROPFIND", "", "0", propfind("getctag")));
        results.time("  then PROPFIND depth 1", () -> dav.send("PROPFIND", "", "1", propfind("getetag")));
        foreignWrite(writer, 1);
        results.time("foreign write -> calendar-query month", () -> dav.send("REPORT", "", "1", monthQuery()));
        foreignWrite(writer, 2);
        results.time("foreign write -> calendar-query VEVENT etags", () -> dav.send("REPORT", "", "1", allEventsQuery()));
        foreignWrite(writer, 3);
        results.time("foreign write -> multiget 50", () -> dav.send("REPORT", "", "1", multiget(username, 50)));
        results.time("PUT new event", () -> dav.send("PUT", "bench-new.ics", null,
                event("bench-new", LocalDate.now(), "New")));
        results.time("PUT move event to another month", () -> dav.send("PUT", "bench-new.ics", null,
                event("bench-new", LocalDate.now().minusMonths(3), "Moved")));
        results.time("DELETE event", () -> dav.send("DELETE", "bench-new.ics", null, null));
        server.stop();

        System.out.println("\n=== Android style sync passes, " + delay + " ms per request ===");
        NetworkAccess slow = Builder.buildJavaNetworkAccess(new URL(slowUrl), false, Optional.empty(), Optional.empty()).get();
        UserContext phone = UserContext.signIn(username, password, UserTests::noMfa, slow, crypto).join();
        Map<String, String> onDevice = new HashMap<>();
        Mirror mirror = new Mirror(phone, onDevice);
        results.time("first pass (downloads everything)", mirror::pass);
        results.time("pass, nothing changed", mirror::pass);
        foreignWrite(writer, 4);
        results.time("pass after a write elsewhere", mirror::pass);
        writeEvent(writer, "remote-edit", LocalDate.now());
        results.time("pass after a remote event edit", mirror::pass);
        results.time("pass uploading a local edit", () -> mirror.upload("e-10.ics", LocalDate.now().minusDays(2)));

        results.print();
        System.exit(0);
    }

    /**
     * A seeded account behind the delaying proxy on a fixed port, for a device to sync against
     * over adb reverse, kept up until killed.
     */
    private static void serve(int events, int delay, int proxyPort) throws Exception {
        Crypto crypto = Main.initCrypto();
        Args args = UserTests.buildArgs().with("useIPFS", "false");
        Main.PKI_INIT.main(args);
        int port = args.getInt("port");
        NetworkAccess direct = Builder.buildLocalJavaNetworkAccess(port).get();
        String username = "bench" + (System.currentTimeMillis() % 100000);
        String password = "bench-password";
        UserContext writer = PeergosNetworkUtils.ensureSignedUp(username, password, direct, crypto);
        seed(writer, events);
        DelayProxy proxy = new DelayProxy(port, delay, proxyPort);
        System.out.println("BENCH READY user=" + username + " password=" + password + " proxy=" + proxy.port
                + " direct=" + port);
        Thread.sleep(Long.MAX_VALUE);
    }

    /** What CalendarMirror does against the store, minus the platform provider. */
    static final class Mirror {
        final UserContext context;
        final Map<String, String> onDevice;
        private CalendarStore store;

        Mirror(UserContext context, Map<String, String> onDevice) {
            this.context = context;
            this.onDevice = onDevice;
        }

        CalendarStore store() {
            if (store == null || Boolean.getBoolean("bench.freshStore"))
                store = new CalendarStore(context);
            return store;
        }

        void pass() {
            context.network.mutable.clearCache();
            CalendarStore s = store();
            for (AppDataStore.CollectionInfo info : s.listCollections()) {
                for (AppDataStore.ObjectRef object : s.listObjects(info.directory)) {
                    if (object.etag().equals(onDevice.get(object.name)))
                        continue;
                    s.read(object);
                    onDevice.put(object.name, object.etag());
                }
            }
        }

        void upload(String name, LocalDate day) {
            context.network.mutable.clearCache();
            CalendarStore s = store();
            Optional<AppDataStore.ObjectRef> existing = s.getObject("default", name);
            AppDataStore.ObjectRef written = s.putObject("default", name,
                    event(name.replace(".ics", ""), day, "Edited on phone").getBytes(StandardCharsets.UTF_8),
                    s.getObject("default", name));
            onDevice.put(name, written.etag());
            existing.orElseThrow();
            for (AppDataStore.ObjectRef object : s.listObjects("default")) {
                if (! object.etag().equals(onDevice.get(object.name))) {
                    s.read(object);
                    onDevice.put(object.name, object.etag());
                }
            }
        }
    }

    static final class Results {
        final DelayProxy proxy;
        final List<String> lines = new ArrayList<>();

        Results(DelayProxy proxy) {
            this.proxy = proxy;
        }

        void time(String name, Runnable task) {
            long requests = proxy.requests.get();
            long start = System.nanoTime();
            task.run();
            long ms = (System.nanoTime() - start) / 1_000_000;
            String line = String.format("%-48s %8d ms %6d requests", name, ms, proxy.requests.get() - requests);
            System.out.println(line);
            lines.add(line);
        }

        void print() {
            System.out.println("\n=== Summary ===");
            lines.forEach(System.out::println);
        }
    }

    static final class Dav {
        final String base;
        final HttpClient client = HttpClient.newHttpClient();
        final String auth = "Basic " + Base64.getEncoder()
                .encodeToString((DAV_USER + ":" + DAV_PASSWORD).getBytes(StandardCharsets.UTF_8));

        Dav(String base) {
            this.base = base;
        }

        void send(String method, String path, String depth, String body) {
            try {
                HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(base + path))
                        .header("Authorization", auth)
                        .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofString(body));
                if (depth != null)
                    req.header("Depth", depth);
                if (body != null)
                    req.header("Content-Type", method.equals("PUT") ? "text/calendar" : "application/xml");
                HttpResponse<String> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 400)
                    throw new IllegalStateException(method + " " + path + " -> " + resp.statusCode());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    private static String propfind(String prop) {
        String ns = prop.equals("getctag") ? "xmlns:x=\"http://calendarserver.org/ns/\"" : "";
        String p = prop.equals("getctag") ? "<x:getctag/>" : "<d:" + prop + "/>";
        return "<?xml version=\"1.0\"?><d:propfind xmlns:d=\"DAV:\" " + ns + "><d:prop>" + p + "</d:prop></d:propfind>";
    }

    private static String monthQuery() {
        LocalDate first = LocalDate.now().withDayOfMonth(1);
        String start = first.format(DateTimeFormatter.BASIC_ISO_DATE) + "T000000Z";
        String end = first.plusMonths(1).format(DateTimeFormatter.BASIC_ISO_DATE) + "T000000Z";
        return "<?xml version=\"1.0\"?><c:calendar-query xmlns:d=\"DAV:\" xmlns:c=\"urn:ietf:params:xml:ns:caldav\">"
                + "<d:prop><d:getetag/><c:calendar-data/></d:prop><c:filter><c:comp-filter name=\"VCALENDAR\">"
                + "<c:comp-filter name=\"VEVENT\"><c:time-range start=\"" + start + "\" end=\"" + end + "\"/>"
                + "</c:comp-filter></c:comp-filter></c:filter></c:calendar-query>";
    }

    private static String allEventsQuery() {
        return "<?xml version=\"1.0\"?><c:calendar-query xmlns:d=\"DAV:\" xmlns:c=\"urn:ietf:params:xml:ns:caldav\">"
                + "<d:prop><d:getetag/></d:prop><c:filter><c:comp-filter name=\"VCALENDAR\">"
                + "<c:comp-filter name=\"VEVENT\"/></c:comp-filter></c:filter></c:calendar-query>";
    }

    private static String multiget(String username, int count) {
        StringBuilder hrefs = new StringBuilder();
        for (int i = 0; i < count; i++)
            hrefs.append("<d:href>/dav/calendars/").append(username).append("/default/e-").append(i * 7).append(".ics</d:href>");
        return "<?xml version=\"1.0\"?><c:calendar-multiget xmlns:d=\"DAV:\" xmlns:c=\"urn:ietf:params:xml:ns:caldav\">"
                + "<d:prop><d:getetag/><c:calendar-data/></d:prop>" + hrefs + "</c:calendar-multiget>";
    }

    /** A write to the account outside the calendar, from another device, then long enough for the bridge's pointer cache to expire. */
    private static void foreignWrite(UserContext writer, int n) {
        byte[] data = ("change " + n).getBytes(StandardCharsets.UTF_8);
        writer.getUserRoot().join().uploadOrReplaceFile("elsewhere-" + n + ".txt", AsyncReader.build(data), data.length,
                writer.network, writer.crypto, () -> false, x -> {}).join();
        try {
            Thread.sleep(7_500);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    private static void writeEvent(UserContext writer, String uid, LocalDate day) {
        App calendar = App.init(writer, "calendar").join();
        calendar.writeInternal(PathUtil.get("default/" + day.getYear() + "/" + day.getMonthValue() + "/" + uid + ".ics"),
                event(uid, day, "Remote").getBytes(StandardCharsets.UTF_8), null).join();
        try {
            Thread.sleep(7_500);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    private static void seed(UserContext context, int events) {
        App calendar = App.init(context, "calendar").join();
        calendar.writeInternal(PathUtil.get("App.config"),
                "{\"calendars\":[{\"name\":\"My Calendar\",\"directory\":\"default\",\"color\":\"#00a9ff\"}]}"
                        .getBytes(StandardCharsets.UTF_8), null).join();
        LocalDate start = LocalDate.now().minusYears(15).withDayOfMonth(1);
        long days = LocalDate.now().plusMonths(2).toEpochDay() - start.toEpochDay();
        List<AppDataStore.NewObject> objects = new ArrayList<>();
        for (int i = 0; i < events; i++) {
            String ics = event("e-" + i, start.plusDays(i * days / events), "Event " + i);
            if (i % 100 == 0)
                ics = ics.replace("END:VEVENT", "RRULE:FREQ=WEEKLY\r\nEND:VEVENT");
            objects.add(new AppDataStore.NewObject("e-" + i + ".ics", ics.getBytes(StandardCharsets.UTF_8)));
        }
        new CalendarStore(context).putObjects("default", objects);
    }

    private static String event(String uid, LocalDate day, String summary) {
        String date = day.format(DateTimeFormatter.BASIC_ISO_DATE);
        return "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Peergos//bench//EN\r\nBEGIN:VEVENT\r\n"
                + "UID:" + uid + "\r\nSUMMARY:" + summary + "\r\nDESCRIPTION:" + "x".repeat(300) + "\r\n"
                + "DTSTART:" + date + "T090000Z\r\nDTEND:" + date + "T100000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n";
    }

    /** A TCP proxy that holds each request for a while before passing it on. */
    static final class DelayProxy {
        final int port;
        final AtomicLong requests = new AtomicLong();
        volatile boolean log = false;
        private final ServerSocket socket;

        DelayProxy(int target, int delayMillis, int listenPort) throws Exception {
            socket = new ServerSocket(listenPort);
            port = socket.getLocalPort();
            Thread.ofVirtual().start(() -> {
                while (true) {
                    try {
                        Socket client = socket.accept();
                        Socket upstream = new Socket("localhost", target);
                        Thread.ofVirtual().start(() -> pipe(client, upstream, delayMillis, target));
                        Thread.ofVirtual().start(() -> pipe(upstream, client, 0, target));
                    } catch (Exception e) {
                        return;
                    }
                }
            });
        }

        private void pipe(Socket from, Socket to, int delayMillis, int target) {
            byte[] buf = new byte[1 << 16];
            boolean upstream = delayMillis > 0;
            String ours = "Host: localhost:" + port + "\r\n";
            String theirs = "Host: 127.0.0.1:" + target + "\r\n";
            try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    byte[] chunk = Arrays.copyOf(buf, n);
                    if (upstream) {
                        int starts = countRequests(buf, n);
                        if (starts > 0) {
                            requests.addAndGet(starts);
                            if (log)
                                for (String line : new String(chunk, StandardCharsets.ISO_8859_1).split("\r\n"))
                                    if (line.endsWith(" HTTP/1.1"))
                                        System.out.println("REQ " + System.currentTimeMillis() % 100_000 + " " +
                                                line.substring(0, Math.min(line.length(), 120)));
                            Thread.sleep(delayMillis);
                            // the server only answers to its own address
                            String text = new String(chunk, StandardCharsets.ISO_8859_1);
                            if (text.contains(ours))
                                chunk = text.replace(ours, theirs).getBytes(StandardCharsets.ISO_8859_1);
                        }
                    }
                    out.write(chunk);
                    out.flush();
                }
            } catch (Exception e) {
                // connection closed
            } finally {
                try {
                    from.close();
                    to.close();
                } catch (Exception e) {
                }
            }
        }

        private static final byte[] MARKER = " HTTP/1.1\r\n".getBytes(StandardCharsets.US_ASCII);

        private static int countRequests(byte[] buf, int n) {
            int count = 0;
            outer:
            for (int i = 0; i + MARKER.length <= n; i++) {
                for (int j = 0; j < MARKER.length; j++)
                    if (buf[i + j] != MARKER[j])
                        continue outer;
                count++;
            }
            return count;
        }
    }
}
