package peergos.server.tests;

import peergos.server.storage.*;
import peergos.shared.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/** Reading a file as the page of the desktop or Android app does: through the local app's own server (LocalAppStorage), at
 *  most 6 requests at once as in a browser, which fetches from a distant server where each block takes a round trip plus
 *  its transfer. Then the same without any network, which leaves the cost of the hashing. */
public class RvReadSpeed extends RvSupport {
    /** MiB/s of one connection to the distant server */
    private static final double RATE = Double.parseDouble(System.getProperty("rate", "10"));

    /** How many chunks a download keeps ready: the web client asks for 10 */
    private static final int BUFFERED_CHUNKS = Integer.getInteger("buffered", 10);

    private static final ScheduledExecutorService timer = Executors.newScheduledThreadPool(8, r -> {
        Thread t = new Thread(r, "rv-delay");
        t.setDaemon(true);
        return t;
    });

    /** The distant server: latency, then a rate on each connection */
    private static class Distant extends DelegatingStorage {
        final ContentAddressedStorage target;
        final int latencyMillis;

        Distant(ContentAddressedStorage target, int latencyMillis) {
            super(target);
            this.target = target;
            this.latencyMillis = latencyMillis;
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }

        @Override
        public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid h, Optional<BatWithId> bat) {
            CompletableFuture<Optional<byte[]>> res = new CompletableFuture<>();
            target.getRaw(owner, h, bat).thenAccept(b -> timer.schedule(() -> ForkJoinPool.commonPool().execute(() -> res.complete(b)),
                    latencyMillis + b.map(x -> (long) (x.length / (1_048.576 * RATE))).orElse(0L), TimeUnit.MILLISECONDS));
            return res;
        }

        @Override
        public CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash owner, List<Cid> hashes, List<BatWithId> bats,
                                                                           Hasher h, ProgressConsumer<Long> monitor, double f) {
            return NetworkAccess.downloadFragments(owner, hashes, bats, this, h, monitor, f);
        }
    }

    /** A browser's 6 connections to one host */
    private static class SixAtOnce extends DelegatingStorage {
        final ContentAddressedStorage target;
        final AsyncSemaphore connections = new AsyncSemaphore(6);
        final AtomicInteger requests = new AtomicInteger();

        SixAtOnce(ContentAddressedStorage target) {
            super(target);
            this.target = target;
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }

        private <T> CompletableFuture<T> send(Supplier<CompletableFuture<T>> request) {
            requests.incrementAndGet();
            return connections.acquire().thenCompose(x -> request.get()).whenComplete((r, t) -> connections.release());
        }

        @Override
        public CompletableFuture<Optional<byte[]>> getRaw(PublicKeyHash owner, Cid h, Optional<BatWithId> bat) {
            return send(() -> target.getRaw(owner, h, bat));
        }

        @Override
        public CompletableFuture<ChunkBlocks> readChunkBlocks(PublicKeyHash owner, List<BlockMirrorCap> caps) {
            return send(() -> target.readChunkBlocks(owner, caps));
        }

        @Override
        public CompletableFuture<List<byte[]>> getChampLookup(PublicKeyHash owner, Cid root, List<ChunkMirrorCap> caps, Optional<Cid> committedRoot) {
            return send(() -> target.getChampLookup(owner, root, caps, committedRoot));
        }

        @Override
        public CompletableFuture<List<FragmentWithHash>> downloadFragments(PublicKeyHash owner, List<Cid> hashes, List<BatWithId> bats,
                                                                           Hasher h, ProgressConsumer<Long> monitor, double f) {
            return NetworkAccess.downloadFragments(owner, hashes, bats, this, h, monitor, f);
        }
    }

    private static NetworkAccess over(ContentAddressedStorage server) {
        List<Cid> ids = service.storage.ids().join();
        ContentAddressedStorage page = new CachingVerifyingStorage(new RetryStorage(server, 7), 100 * 1024, 1_000, ids, crypto.hasher);
        return NetworkAccess.buildBuffered(page, service.bats, service.coreNode, service.account, service.mutable, 7_000, service.social,
                service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    private static double readAll(NetworkAccess network, String user, Path file, long size) {
        UserContext c = PeergosNetworkUtils.ensureSignedUp(user, "password", network, crypto);
        FileWrapper f = c.getByPath(file).join().get();
        long t0 = System.nanoTime();
        AsyncReader in = f.getInputStream(network, crypto, size, BUFFERED_CHUNKS, x -> {}).join();
        byte[] buf = new byte[5 * 1024 * 1024];
        long done = 0;
        while (done < size)
            done += in.readIntoArray(buf, 0, (int) Math.min(buf.length, size - done)).join();
        return size / 1048576.0 / ((System.nanoTime() - t0) / 1e9);
    }

    public static void main(String[] a) throws Exception {
        int mib = a.length > 0 ? Integer.parseInt(a[0]) : 200;
        init();
        String user = "speed" + Math.abs(random.nextInt() % 1_000_000);
        UserContext c = signIn(user);
        byte[] data = new byte[mib * 1024 * 1024];
        random.nextBytes(data);
        upload(c, PathUtil.get(user), "big.bin", data);
        Path file = PathUtil.get(user, "big.bin");

        int[] latencies = a.length > 1 ? Arrays.stream(a[1].split(",")).mapToInt(Integer::parseInt).toArray() : new int[]{20, 100};
        for (int i = 0; i < (a.length > 1 ? 0 : 4); i++)
            System.out.printf("%nRV no network, %d MiB: %.0f MiB/s%n", mib, readAll(over(service.storage), user, file, data.length));
        for (int latency : latencies)
            for (int i = 0; i < 3; i++) {
                SixAtOnce page = new SixAtOnce(new LocalAppStorage(new Distant(service.storage, latency), crypto.hasher));
                double speed = readAll(over(new ChunkReadStorage(page)), user, file, data.length);
                System.out.printf("%nRV app mode, " + BUFFERED_CHUNKS + " chunks ahead, remote %d ms away and %.0f MiB/s on each connection, %d MiB: %.0f MiB/s, requests from the page %d%n",
                        latency, RATE, mib, speed, page.requests.get());
            }
        System.exit(0);
    }
}
