package peergos.server.tests;

import peergos.server.Builder;
import peergos.server.Main;
import peergos.server.util.Args;
import peergos.shared.Crypto;
import peergos.shared.NetworkAccess;
import peergos.shared.user.UserContext;
import peergos.shared.user.fs.AsyncReader;
import peergos.shared.user.fs.FileWrapper;
import peergos.shared.user.fs.cryptree.DirTree;
import peergos.shared.util.Futures;
import peergos.shared.util.PathUtil;

import java.net.URL;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Times single operations on one large directory, with every request to the Peergos server delayed to stand in for a
 * real network. Each operation runs in a fresh sign in, so nothing is cached from the one before.
 *
 * <pre>
 *   java -cp Peergos.jar peergos.server.tests.DirBench [files] [delayMillis] [tree|chunks]
 * </pre>
 * With -Dbench.deletes=n, it then times n single deletes of random files, for the spread of their times.
 */
public class DirBench {

    private static final int SEED_BATCH = Integer.getInteger("bench.seedBatch", 5_000);

    public static void main(String[] a) throws Exception {
        // the server's threads would otherwise keep the JVM running after a failure
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            e.printStackTrace();
            System.exit(1);
        });
        int files = a.length > 0 ? Integer.parseInt(a[0]) : 10_000;
        int delay = a.length > 1 ? Integer.parseInt(a[1]) : 50;
        boolean tree = a.length > 2 && a[2].equals("tree");

        Crypto crypto = Main.initCrypto();
        Args args = UserTests.buildArgs().with("useIPFS", "false").with("log-to-console", "false").with("enable-gc", "false").with("default-quota", Long.toString(1L << 40));
        peergos.server.UserService service = Main.PKI_INIT.main(args).localApi;
        int port = args.getInt("port");
        CalDavBench.DelayProxy proxy = new CalDavBench.DelayProxy(port, delay, 0);
        URL slowUrl = new URL("http://localhost:" + proxy.port + "/");

        // seeding in process, with a big buffer, is much faster than over http
        peergos.shared.user.ServerMessager.HTTP messager = new peergos.shared.user.ServerMessager.HTTP(
                new peergos.server.util.JavaPoster(new URL("http://localhost:" + port), false));
        NetworkAccess direct = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, messager, crypto.hasher,
                List.of("peergos"), false);
        String username = "bench" + (System.currentTimeMillis() % 100000);
        String password = "bench-password";
        UserContext writer = PeergosNetworkUtils.ensureSignedUp(username, password, direct, crypto);

        List<String> names = new ArrayList<>();
        for (int i = 0; i < files; i++)
            names.add(String.format("IMG_%07d.jpg", i));
        Collections.shuffle(names, new Random(42));

        long t0 = System.currentTimeMillis();
        DirTree.setNewDirsAreTrees(tree);
        writer.getUserRoot().join().mkdir("big", direct, false, writer.mirrorBatId(), crypto).join();
        for (int start = 0; start < files; start += SEED_BATCH) {
            List<FileWrapper.FileUploadProperties> batch = names.subList(start, Math.min(files, start + SEED_BATCH)).stream()
                    .map(n -> new FileWrapper.FileUploadProperties(n, () -> AsyncReader.build(new byte[0]), 0, 0,
                            Optional.empty(), Optional.empty(), false, false, x -> {}))
                    .collect(Collectors.toList());
            writer.getUserRoot().join().uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(List.of("big"), batch)),
                    writer.mirrorBatId(), direct, crypto, writer.getTransactionService(),
                    f -> Futures.of(true), f -> Futures.of(true), () -> true).join();
            System.out.println("Seeded " + Math.min(files, start + SEED_BATCH) + " files after "
                    + (System.currentTimeMillis() - t0) + " ms");
        }

        Path dir = PathUtil.get(username, "big");
        String present = names.get(files / 2);
        String toRename = names.get(files / 3);
        String toDelete = names.get(files / 4);
        Results results = new Results(proxy, files, delay, tree ? "tree" : "chunks");
        Session session = new Session(username, password, slowUrl, crypto, dir);

        results.time("list all names", session, d -> d.getChildrenCapabilities(crypto.hasher, d.ctx().network)
                .thenApply(caps -> {
                    if (caps.size() != files)
                        throw new IllegalStateException("Listed " + caps.size() + " of " + files);
                    return true;
                }).join());
        results.time("get child (present)", session, d -> d.getChild(present).join().orElseThrow());
        results.time("get child (absent)", session, d -> d.getChild("not-here.jpg").join().isEmpty() ? d : null);
        results.time("upload a small file", session, d -> d.dir().uploadOrReplaceFile("new.jpg",
                AsyncReader.build(new byte[1024]), 0, 1024, d.ctx().network, crypto, x -> {}).join());
        results.time("rename a file", session, d -> {
            FileWrapper f = d.getChild(toRename).join().orElseThrow();
            return f.rename("renamed.jpg", d.dir(), dir.resolve(toRename), d.ctx()).join();
        });
        results.time("delete a file", session, d -> {
            FileWrapper f = d.getChild(toDelete).join().orElseThrow();
            return f.remove(d.dir(), dir.resolve(toDelete), d.ctx()).join();
        });
        results.print();
        int deletes = Integer.getInteger("bench.deletes", 0);
        if (deletes > 0)
            deletes(names.subList(files / 2 + 1, files / 2 + 1 + deletes), dir, session, results, files);
        System.exit(0);
    }

    static void deletes(List<String> toDelete, Path dir, Session session, Results results, int files) {
        List<Long> times = new ArrayList<>();
        long worst = 0;
        String worstLine = "";
        for (String name : toDelete) {
            Dir d = session.open();
            long requests = results.proxy.requests.get();
            long start = System.nanoTime();
            FileWrapper f = d.getChild(name).join().orElseThrow();
            f.remove(d.dir(), dir.resolve(name), d.ctx()).join();
            long ms = (System.nanoTime() - start) / 1_000_000;
            String line = String.format("delete %s %9d ms %7d requests", name, ms, results.proxy.requests.get() - requests);
            System.out.println(line);
            times.add(ms);
            if (ms > worst) {
                worst = ms;
                worstLine = line;
            }
        }
        List<Long> sorted = new ArrayList<>(times);
        Collections.sort(sorted);
        Map<Long, Integer> buckets = new TreeMap<>();
        for (long t : times)
            buckets.merge(t / 10 * 10, 1, Integer::sum);
        long mode = buckets.entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey();
        System.out.println("\n=== " + results.format + ", " + files + " files, " + times.size() + " single deletes ===");
        System.out.println("median " + sorted.get(sorted.size() / 2) + " ms, mode " + mode + "-" + (mode + 9) + " ms, worst " + worst + " ms");
        System.out.println("worst: " + worstLine);
    }

    record Dir(UserContext ctx, FileWrapper dir) {
        java.util.concurrent.CompletableFuture<Optional<FileWrapper>> getChild(String name) {
            return dir.getChild(name, ctx.crypto.hasher, ctx.network);
        }

        java.util.concurrent.CompletableFuture<Set<peergos.shared.user.fs.NamedAbsoluteCapability>> getChildrenCapabilities(
                peergos.shared.crypto.hash.Hasher hasher, NetworkAccess network) {
            return dir.getChildrenCapabilities(hasher, network);
        }
    }

    record Session(String username, String password, URL url, Crypto crypto, Path dir) {
        Dir open() {
            try {
                DirTree.clearNodeCache();
                NetworkAccess slow = Builder.buildJavaNetworkAccess(url, false, Optional.empty(), Optional.empty()).get();
                UserContext ctx = UserContext.signIn(username, password, UserTests::noMfa, slow, crypto).join();
                return new Dir(ctx, ctx.getByPath(dir).join().orElseThrow());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    static final class Results {
        final CalDavBench.DelayProxy proxy;
        final int files, delay;
        final String format;
        final List<String> lines = new ArrayList<>();

        Results(CalDavBench.DelayProxy proxy, int files, int delay, String format) {
            this.proxy = proxy;
            this.files = files;
            this.delay = delay;
            this.format = format;
        }

        void time(String name, Session session, Function<Dir, Object> task) {
            Dir d = session.open();
            long requests = proxy.requests.get();
            long start = System.nanoTime();
            proxy.log = Boolean.getBoolean("bench.log");
            if (proxy.log)
                System.out.println("--- " + name);
            task.apply(d);
            proxy.log = false;
            long ms = (System.nanoTime() - start) / 1_000_000;
            String line = String.format("%-28s %9d ms %7d requests", name, ms, proxy.requests.get() - requests);
            System.out.println(line);
            lines.add(line);
        }

        void print() {
            System.out.println("\n=== " + format + ", " + files + " files, " + delay + " ms per request ===");
            lines.forEach(System.out::println);
        }
    }
}
