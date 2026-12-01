package peergos.server.tests.slow;

import org.junit.Assert;
import org.junit.Test;
import peergos.server.Main;
import peergos.server.storage.FileBlockCache;
import peergos.shared.Crypto;
import peergos.shared.io.ipfs.Cid;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.lang.ref.Reference;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class FileBlockCacheTests {

    @Test
    public void limitSize() throws IOException {
        Crypto crypto = Main.initCrypto();
        Path tmpDir = Files.createTempDirectory("peergos-test");
        int limit = 10_000_000;
        FileBlockCache cache = new FileBlockCache(tmpDir, limit);
        byte[] data = new byte[1_000];
        Random rnd = new Random(42);
        for (int i=0; i < limit/1_000; i++) {
            rnd.nextBytes(data);
            Cid hash = crypto.hasher.hash(data, false).join();
            cache.put(hash, data).join();
        }
        long fullsize = getSize(tmpDir);
        Assert.assertTrue(fullsize == limit);

        cache.ensureWithinSizeLimit(limit);
        for (int i=0; i < 100; i++) {
            rnd.nextBytes(data);
            Cid hash = crypto.hasher.hash(data, false).join();
            cache.put(hash, data).join();
        }
        cache.ensureWithinSizeLimit(limit);
        long finalsize = getSize(tmpDir);
        Assert.assertTrue(finalsize <= limit);
    }

    @Test
    public void cleanEmptyDirs() throws IOException {
        Crypto crypto = Main.initCrypto();
        Path tmpDir = Files.createTempDirectory("peergos-test");
        try {
            int limit = 10_000_000;
            FileBlockCache cache = new FileBlockCache(tmpDir, limit);
            byte[] data = new byte[1_000];
            Random rnd = new Random(42);
            for (int i = 0; i < limit / 1_000; i++) {
                rnd.nextBytes(data);
                Cid hash = crypto.hasher.hash(data, false).join();
                cache.put(hash, data).join();
            }

            cache.ensureWithinSizeLimit(0);
            long finalsize = getSize(tmpDir);
            Assert.assertTrue(finalsize == 0);
            long dirCount = getDirs(tmpDir);
            Assert.assertTrue(dirCount == 0);
        } finally {
            try (Stream<Path> paths = Files.walk(tmpDir)) {
                paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
    }

    @Test
    public void aCacheNothingHoldsEndsItsSizeThread() throws Exception {
        Path tmpDir = Files.createTempDirectory("peergos-test");
        try {
            Set<Thread> before = sizeThreads();
            FileBlockCache kept = new FileBlockCache(tmpDir.resolve("kept"), 1_000_000);
            Set<Thread> keptThreads = sizeThreads();
            keptThreads.removeAll(before);
            // as a sync pass makes one, uses it and lets it go
            Crypto crypto = Main.initCrypto();
            for (int i = 0; i < 3; i++)
                putOneBlock(tmpDir.resolve("pass" + i), crypto);
            Set<Thread> passThreads = sizeThreads();
            passThreads.removeAll(before);
            passThreads.removeAll(keptThreads);
            Assert.assertEquals(1, keptThreads.size());
            Assert.assertEquals(3, passThreads.size());
            long deadline = System.currentTimeMillis() + 90_000;
            while (passThreads.stream().anyMatch(Thread::isAlive) && System.currentTimeMillis() < deadline) {
                System.gc();
                Thread.sleep(1_000);
            }
            Assert.assertTrue("the size threads of caches nothing holds end", passThreads.stream().noneMatch(Thread::isAlive));
            for (int i = 0; i < 3; i++)
                Assert.assertEquals("a cache's last size write counts its block", 1_000, readSize(tmpDir.resolve("pass" + i)));
            Assert.assertTrue("a cache still held keeps its size thread", keptThreads.iterator().next().isAlive());
            Reference.reachabilityFence(kept);
        } finally {
            try (Stream<Path> paths = Files.walk(tmpDir)) {
                paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
    }

    /** In a method of its own, so that no slot of the test's frame keeps the cache reachable. */
    private static void putOneBlock(Path dir, Crypto crypto) {
        byte[] data = new byte[1_000];
        new Random(dir.hashCode()).nextBytes(data);
        new FileBlockCache(dir, 1_000_000).put(crypto.hasher.hash(data, false).join(), data).join();
    }

    private static long readSize(Path dir) throws IOException {
        try (DataInputStream din = new DataInputStream(Files.newInputStream(dir.resolve("size.bin")))) {
            return din.readLong();
        }
    }

    private static Set<Thread> sizeThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("FileBlockCache size") && t.isAlive())
                .collect(Collectors.toSet());
    }

    private static long getSize(Path dir) throws IOException {
        AtomicLong size = new AtomicLong(0);
        Files.walkFileTree(dir, new FileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes basicFileAttributes) throws IOException {
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes basicFileAttributes) throws IOException {
                size.addAndGet(basicFileAttributes.size());
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path path, IOException e) throws IOException {
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path path, IOException e) throws IOException {
                return FileVisitResult.CONTINUE;
            }
        });
        return size.get();
    }

    private static long getDirs(Path dir) throws IOException {
        AtomicLong dirs = new AtomicLong(-1);
        Files.walkFileTree(dir, new FileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes basicFileAttributes) throws IOException {
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes basicFileAttributes) throws IOException {
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path path, IOException e) throws IOException {
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path path, IOException e) throws IOException {
                dirs.incrementAndGet();
                return FileVisitResult.CONTINUE;
            }
        });
        return dirs.get();
    }
}
