package peergos.server.tests;

import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.*;

/** Time and requests of what walks a big folder: args are the number of files and how many links go in a chunk. */
public class RvBigFolder extends RvSupport {

    private static Link link;

    private static UserContext fresh(String user) {
        link = new Link();
        return signIn(user, link);
    }

    private static void timed(String what, String user, int times, BiConsumer<UserContext, FileWrapper> op, Path dir) {
        List<Long> millis = new ArrayList<>();
        String requests = "";
        for (int i = 0; i < times; i++) {
            UserContext c = fresh(user);
            FileWrapper f = c.getByPath(dir).join().get();
            int champ = link.champLookups.get(), blocks = link.blockReads.get(), pointers = link.pointerReads.get();
            long t0 = System.nanoTime();
            try {
                op.accept(c, f);
            } catch (Throwable t) {
                System.out.println("\nRV " + what + ": FAILED: " + peergos.shared.util.Exceptions.getRootCause(t).getClass().getSimpleName());
                return;
            }
            millis.add((System.nanoTime() - t0) / 1_000_000);
            requests = (link.champLookups.get() - champ) + " champ lookups, " + (link.blockReads.get() - blocks) + " blocks, "
                    + (link.pointerReads.get() - pointers) + " pointers";
        }
        Collections.sort(millis);
        System.out.println("\nRV " + what + ": " + millis.get(millis.size() / 2) + " ms (" + millis + "), " + requests);
    }

    /** Many revocations, with the processor time each took, which other work on the machine disturbs less */
    private static void rounds(String user, Path dir, String friend, int n) {
        com.sun.management.OperatingSystemMXBean os = (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        List<Long> wall = new ArrayList<>(), cpu = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            fresh(user).shareWriteAccessWith(dir, Set.of(friend)).join();
            UserContext u = fresh(user);
            u.getByPath(dir).join().get();
            long t0 = System.nanoTime(), c0 = os.getProcessCpuTime();
            u.unShareWriteAccessWith(dir, Set.of(friend)).join();
            if (i >= n / 3) { // the first are warm up
                wall.add((System.nanoTime() - t0) / 1_000_000);
                cpu.add((os.getProcessCpuTime() - c0) / 1_000_000);
            }
        }
        Collections.sort(wall);
        Collections.sort(cpu);
        System.out.println("\nRV revoke write access, " + wall.size() + " times: median " + wall.get(wall.size() / 2) + " ms, processor "
                + cpu.get(cpu.size() / 2) + " ms; wall " + wall + ", processor " + cpu);
    }

    private static void fill(UserContext c, Path parent, String name, int files) {
        FileWrapper home = c.getByPath(parent).join().get();
        List<FileWrapper.FileUploadProperties> all = IntStream.range(0, files).mapToObj(i -> {
            byte[] data = ("file " + i).getBytes();
            return new FileWrapper.FileUploadProperties("f" + i, () -> AsyncReader.build(data), 0, data.length,
                    Optional.empty(), Optional.empty(), false, false, x -> {});
        }).collect(Collectors.toList());
        home.uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(List.of(name), all)), home.mirrorBatId(), c.network, crypto,
                c.getTransactionService(), x -> Futures.of(false), x -> Futures.of(false), () -> true).join();
    }

    public static void main(String[] a) {
        int files = Integer.parseInt(a[0]), perChunk = Integer.parseInt(a[1]);
        CryptreeNode.setMaxChildLinkPerBlob(perChunk);
        init();
        String user = "big" + Math.abs(random.nextInt() % 1_000_000);
        UserContext c = fresh(user);
        Path home = PathUtil.get(user), dir = home.resolve("big");
        long t0 = System.nanoTime();
        fill(c, home, "big", files);
        mkdir(c, home, "target");
        System.out.println("\nRV made " + files + " files, " + perChunk + " to a chunk, in " + (System.nanoTime() - t0) / 1_000_000_000 + " s");
        timed("list its names", user, 5, (u, f) -> f.getChildrenCapabilities(crypto.hasher, u.network).join(), dir);
        timed("list its files", user, 5, (u, f) -> {
            int n = f.getChildren(crypto.hasher, u.network).join().size();
            if (n != files)
                throw new IllegalStateException("Listed " + n);
        }, dir);
        timed("open the last file", user, 5, (u, f) -> u.getByPath(dir.resolve("f" + (files - 1))).join().get(), dir);
        if (a.length > 2 && a[2].equals("rename")) {
            String[] name = {"f7"};
            timed("rename a file", user, 7, (u, f) -> {
                Path at = dir.resolve(name[0]);
                name[0] = name[0].equals("f7") ? "g7" : "f7";
                u.getByPath(at).join().get().rename(name[0], f, at, u).join();
            }, dir);
            System.exit(0);
        }
        UserContext friend = signIn(user + "f");
        PeergosNetworkUtils.friendBetweenGroups(List.of(fresh(user)), List.of(friend));
        if (a.length > 2) {
            rounds(user, dir, friend.username, Integer.parseInt(a[2]));
            System.exit(0);
        }
        for (int i = 0; i < 2; i++) {
            timed("grant write access", user, 1, (u, f) -> u.shareWriteAccessWith(dir, Set.of(friend.username)).join(), dir);
            timed("revoke write access", user, 1, (u, f) -> u.unShareWriteAccessWith(dir, Set.of(friend.username)).join(), dir);
        }
        timed("list its files after that", user, 1, (u, f) -> {
            int n = f.getChildren(crypto.hasher, u.network).join().size();
            if (n != files)
                throw new IllegalStateException("Listed " + n);
        }, dir);
        timed("copy it", user, 1, (u, f) -> f.copyTo(u.getByPath(home.resolve("target")).join().get(), u).join(), dir);
        timed("delete it", user, 1, (u, f) -> f.remove(u.getByPath(home).join().get(), dir, u).join(), dir);
        timed("delete the copy", user, 1, (u, f) -> f.remove(u.getByPath(home.resolve("target")).join().get(), home.resolve("target").resolve("big"), u).join(),
                home.resolve("target").resolve("big"));
        System.out.println("\nRV left: " + names(fresh(user), home));
        System.exit(0);
    }
}
