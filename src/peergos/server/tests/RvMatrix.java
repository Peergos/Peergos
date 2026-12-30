package peergos.server.tests;

import peergos.shared.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.inode.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.crypto.SymmetricLink;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

/** Every way a folder shared for writing can be broken by its writer, against everything its owner may do with it.
 *  Prints a line per cell. Usage: RvMatrix [kinds, comma separated numbers] [seconds per cell] */
public class RvMatrix extends RvSupport {

    interface Break {
        void apply(UserContext writer, Path b);
    }

    private static final int FILES = 8; // in chunks of 3
    static final Map<String, Break> KINDS = new LinkedHashMap<>();
    static final Map<String, BiFunction<UserContext, Path, Object>> OPS = new LinkedHashMap<>();

    private static FileWrapper get(UserContext c, Path p) {
        return c.getByPath(p).join().get();
    }

    /** chunk number i points on to chunk number j */
    private static Break loop(int i, int j) {
        return (w, b) -> {
            FileWrapper dir = get(w, b);
            List<RetrievedCapability> chunks = chunks(w, dir, 100);
            rewrite(w, dir, chunks.get(i), i == 0, links(w, dir, chunks.get(i)), pointerTo(chunks.get(j)));
        };
    }

    private static Break chunk(int i, Function<CryptreeNode, byte[]> replacement) {
        return (w, b) -> {
            FileWrapper dir = get(w, b);
            RetrievedCapability chunk = chunks(w, dir, 100).get(i);
            replaceNode(w, dir, chunk.capability, chunk.fileAccess.committedHash(), replacement.apply(chunk.fileAccess));
        };
    }

    private static Break child(String name, Function<CryptreeNode, byte[]> replacement) {
        return (w, b) -> {
            FileWrapper dir = get(w, b);
            RetrievedCapability child = get(w, b.resolve(name)).getPointer();
            replaceNode(w, dir, child.capability, child.fileAccess.committedHash(), replacement.apply(child.fileAccess));
        };
    }

    /** A valid node, but encrypted with keys nobody has */
    private static byte[] undecryptable(CryptreeNode node) {
        RelativeCapability next = RelativeCapability.buildSubsequentChunk(crypto.random.randomBytes(32), Optional.empty(), SymmetricKey.random());
        return CryptreeNode.createDir(MaybeMultihash.empty(), SymmetricKey.random(), null, Optional.empty(), FileProperties.EMPTY,
                Optional.empty(), SymmetricKey.random(), next, CryptreeNode.ChildrenLinks.empty(), Optional.empty(), Optional.empty(),
                crypto.random, crypto.hasher).join().dir.toCbor().serialize();
    }

    private static NamedRelativeCapability link(String name, RelativeCapability to, boolean isDir) {
        return new NamedRelativeCapability(new PathElement(name), to, Optional.of(isDir), Optional.of(""), Optional.empty());
    }

    private static void addLink(UserContext w, Path dirPath, String name, WritableAbsoluteCapability to) {
        FileWrapper dir = get(w, dirPath);
        List<RetrievedCapability> chunks = chunks(w, dir, 100);
        RetrievedCapability first = chunks.get(0);
        List<NamedRelativeCapability> links = new ArrayList<>(links(w, dir, first));
        links.add(link(name, dir.writableFilePointer().relativise(to), true));
        RelativeCapability next = chunks.size() > 1 ?
                pointerTo(chunks.get(1)) :
                RelativeCapability.buildSubsequentChunk(crypto.random.randomBytes(32), Optional.of(Bat.random(crypto.random)), first.capability.rBaseKey);
        rewrite(w, dir, first, true, links, next);
    }

    private static void addRawLink(UserContext w, Path dirPath, String name, Function<WritableAbsoluteCapability, RelativeCapability> to) {
        FileWrapper dir = get(w, dirPath);
        List<RetrievedCapability> chunks = chunks(w, dir, 100);
        RetrievedCapability first = chunks.get(0);
        List<NamedRelativeCapability> links = new ArrayList<>(links(w, dir, first));
        links.add(link(name, to.apply(dir.writableFilePointer()), true));
        RelativeCapability next = chunks.size() > 1 ?
                pointerTo(chunks.get(1)) :
                RelativeCapability.buildSubsequentChunk(crypto.random.randomBytes(32), Optional.of(Bat.random(crypto.random)), first.capability.rBaseKey);
        rewrite(w, dir, first, true, links, next);
    }

    static {
        KINDS.put("healthy", (w, b) -> {});
        KINDS.put("chunk 1 -> itself", loop(0, 0));
        KINDS.put("chunk 3 -> chunk 1", loop(2, 0));
        KINDS.put("chunk 3 -> chunk 2", loop(2, 1));
        KINDS.put("chunk 2 malformed", chunk(1, n -> malformed()));
        KINDS.put("chunk 2 of a newer version", chunk(1, n -> ofNewerVersion(n)));
        KINDS.put("chunk 2 undecryptable", chunk(1, n -> undecryptable(n)));
        KINDS.put("chunk 2 gone", (w, b) -> {
            FileWrapper dir = get(w, b);
            deleteChunk(w, dir, chunks(w, dir, 100).get(1));
        });
        KINDS.put("chunk 1 malformed", chunk(0, n -> malformed()));
        KINDS.put("chunk 1 of a newer version", chunk(0, n -> ofNewerVersion(n)));
        KINDS.put("chunk 1 undecryptable", chunk(0, n -> undecryptable(n)));
        KINDS.put("chunk 1 gone", (w, b) -> {
            FileWrapper dir = get(w, b);
            deleteChunk(w, dir, dir.getPointer());
        });
        KINDS.put("child f1 malformed", child("f1", n -> malformed()));
        KINDS.put("child f1 of a newer version", child("f1", n -> ofNewerVersion(n)));
        KINDS.put("child f1 undecryptable", child("f1", n -> undecryptable(n)));
        KINDS.put("child b/loop -> b", (w, b) -> addLink(w, b, "loop", get(w, b).writableFilePointer()));
        KINDS.put("child b/x/loop -> b", (w, b) -> {
            mkdir(w, b, "x");
            addLink(w, b.resolve("x"), "loop", get(w, b).writableFilePointer());
        });
        KINDS.put("two names for one folder", (w, b) -> {
            mkdir(w, b, "x");
            upload(w, b.resolve("x"), "inside");
            addLink(w, b, "again", get(w, b.resolve("x")).writableFilePointer());
        });
        KINDS.put("a link node that links to itself", (w, b) -> {
            mkdir(w, b, "x");
            FileWrapper x = get(w, b.resolve("x"));
            WritableAbsoluteCapability cap = x.writableFilePointer();
            FileProperties p = x.getFileProperties();
            FileProperties props = new FileProperties("x", true, true, "", 0, p.modified, p.created, false, Optional.empty(), Optional.empty(), Optional.empty());
            SymmetricKey parentKey = x.getPointer().fileAccess.getParentKey(cap.rBaseKey);
            RelativeCapability next = RelativeCapability.buildSubsequentChunk(crypto.random.randomBytes(32), Optional.of(Bat.random(crypto.random)), cap.rBaseKey);
            CryptreeNode.DirAndChildren made = CryptreeNode.createDir(x.getPointer().fileAccess.committedHash(), cap.rBaseKey, cap.wBaseKey.get(),
                    Optional.empty(), props, x.getPointer().fileAccess.getParentCapability(cap.rBaseKey), parentKey, next,
                    new CryptreeNode.ChildrenLinks(List.of(link("x", cap.relativise(cap), true))), cap.bat, x.getPointer().fileAccess.mirrorBatId(),
                    crypto.random, crypto.hasher).join();
            NetworkAccess n = w.network;
            n.synchronizer.applyComplexUpdate(cap.owner, x.signingPair(), (v, c) -> IpfsTransaction.call(cap.owner,
                    tid -> made.commit(v, c, cap, x.signingPair(), n, tid), n.dhtClient)).join();
        });

        KINDS.put("child link without write access", (w, b) -> {
            mkdir(w, b, "x");
            upload(w, b.resolve("x"), "inside");
            addRawLink(w, b, "ro", cap -> {
                WritableAbsoluteCapability x = get(w, b.resolve("x")).writableFilePointer();
                return new RelativeCapability(Optional.empty(), x.getMapKey(), x.bat, x.rBaseKey, Optional.empty());
            });
        });
        KINDS.put("child b/loop -> b, with a write link", (w, b) -> addRawLink(w, b, "loop", cap ->
                new RelativeCapability(Optional.empty(), cap.getMapKey(), cap.bat, cap.rBaseKey,
                        Optional.of(SymmetricLink.fromPair(cap.wBaseKey.get(), cap.wBaseKey.get())))));
        KINDS.put("child links to the owner's /c, which the writer can only read", (w, b) -> addRawLink(w, b, "c", cap -> {
            AbsoluteCapability c = get(w, PathUtil.get(b.getName(0).toString(), "c")).getPointer().capability;
            return new RelativeCapability(Optional.of(c.writer), c.getMapKey(), c.bat, c.rBaseKey,
                    Optional.of(SymmetricLink.fromPair(cap.wBaseKey.get(), SymmetricKey.random())));
        }));
        KINDS.put("file f1 of the old kind, whose next chunk is itself", (w, b) -> {
            FileWrapper dir = get(w, b);
            RetrievedCapability f = get(w, b.resolve("f1")).getPointer();
            AbsoluteCapability cap = f.capability;
            FileProperties p = f.getProperties();
            FileProperties props = new FileProperties("f1", false, false, p.mimeType, 12 * 1024 * 1024, p.modified, p.created, false,
                    Optional.empty(), Optional.empty(), Optional.empty());
            CryptreeNode looped = CryptreeNode.createFile(f.fileAccess.committedHash(), Optional.empty(), cap.rBaseKey, f.fileAccess.getDataKey(cap.rBaseKey), props,
                    peergos.shared.crypto.FragmentedPaddedCipherText.fromCbor(((peergos.shared.cbor.CborObject.CborMap) f.fileAccess.toCbor()).get("d")),
                    f.fileAccess.getParentCapability(cap.rBaseKey).get(), pointerTo(f), cap.bat, f.fileAccess.mirrorBatId(), crypto.random);
            replaceNode(w, dir, cap, f.fileAccess.committedHash(), looped.toCbor().serialize());
        });
        for (int length : List.of(300, 1500))
            KINDS.put(length + " empty chunks", (w, b) -> {
                FileWrapper dir = get(w, b);
                WritableAbsoluteCapability first = dir.writableFilePointer();
                SymmetricKey parentKey = dir.getPointer().fileAccess.getParentKey(first.rBaseKey);
                List<RelativeCapability> at = new ArrayList<>();
                for (int i = 0; i <= length; i++)
                    at.add(RelativeCapability.buildSubsequentChunk(crypto.random.randomBytes(32), Optional.of(Bat.random(crypto.random)), first.rBaseKey));
                NetworkAccess n = w.network;
                n.synchronizer.applyComplexUpdate(first.owner, dir.signingPair(), (v, c) -> {
                    Snapshot now = v;
                    for (int i = 0; i < length; i++) {
                        WritableAbsoluteCapability cap = first.withMapKey(at.get(i).getMapKey(), at.get(i).bat);
                        CryptreeNode.DirAndChildren made = CryptreeNode.createDir(MaybeMultihash.empty(), first.rBaseKey, null, Optional.empty(), FileProperties.EMPTY,
                                Optional.empty(), parentKey, at.get(i + 1), CryptreeNode.ChildrenLinks.empty(), cap.bat, dir.getPointer().fileAccess.mirrorBatId(),
                                crypto.random, crypto.hasher).join();
                        Snapshot before = now;
                        now = IpfsTransaction.call(first.owner, tid -> made.commit(before, c, cap, dir.signingPair(), n, tid), n.dhtClient).join();
                    }
                    return Futures.of(now);
                }).join();
                FileWrapper changed = get(w, b);
                RetrievedCapability start = changed.getPointer();
                rewrite(w, changed, start, true, links(w, changed, start), at.get(0));
            });
        KINDS.put("30 levels of two links to the same folder", (w, b) -> {
            Path at = b;
            for (int i = 0; i < 30; i++) {
                mkdir(w, at, "l");
                Path next = at.resolve("l");
                if (i > 0) // the first chunk of b is full
                    addRawLink(w, at, "r", cap -> {
                        WritableAbsoluteCapability to = get(w, next).writableFilePointer();
                        return cap.relativise(to);
                    });
                at = next;
            }
        });

        OPS.put("list its parent", (o, b) -> names(o, b.getParent()));
        OPS.put("list it", (o, b) -> names(o, b).size() + " names");
        OPS.put("open f7", (o, b) -> o.getByPath(b.resolve("f7")).join().isPresent() ? "there" : "not there");
        OPS.put("open a name not in it", (o, b) -> o.getByPath(b.resolve("absent")).join().isPresent() ? "there" : "not there");
        OPS.put("upload into it", (o, b) -> {
            upload(o, b, "new");
            return "uploaded" + after(o, b);
        });
        OPS.put("mkdir in it", (o, b) -> {
            mkdir(o, b, "newdir");
            return "made" + after(o, b);
        });
        OPS.put("rename f0", (o, b) -> {
            get(o, b.resolve("f0")).rename("g0", get(o, b), b.resolve("f0"), o).join();
            return "renamed" + after(o, b);
        });
        OPS.put("delete f0", (o, b) -> {
            get(o, b.resolve("f0")).remove(get(o, b), b.resolve("f0"), o).join();
            return "deleted" + after(o, b);
        });
        OPS.put("rename f1", (o, b) -> {
            get(o, b.resolve("f1")).rename("g1", get(o, b), b.resolve("f1"), o).join();
            return "renamed" + after(o, b);
        });
        OPS.put("delete f1", (o, b) -> {
            get(o, b.resolve("f1")).remove(get(o, b), b.resolve("f1"), o).join();
            return "deleted" + after(o, b);
        });
        OPS.put("revoke write", (o, b) -> {
            PublicKeyHash old = get(o, b).writer();
            o.unShareWriteAccessWith(b, o.sharedWith(b).join().writeAccess).join();
            return "revoked, new writer " + ! get(signIn(o.username), b).writer().equals(old) + after(o, b);
        });
        OPS.put("rename it", (o, b) -> {
            get(o, b).rename("c", get(o, b.getParent()), b, o).join();
            return "renamed" + after(o, b.getParent().resolve("c"));
        });
        OPS.put("move it, keeping access", (o, b) -> move(o, b, true));
        OPS.put("move it, revoking access", (o, b) -> move(o, b, false));
        OPS.put("copy it", (o, b) -> {
            Path t = target(o, b);
            get(o, b).copyTo(get(o, t), o).join();
            return "copied" + after(o, t.resolve("b"));
        });
        OPS.put("delete it", (o, b) -> {
            get(o, b).remove(get(o, b.getParent()), b, o).join();
            return "deleted, its parent lists " + names(signIn(o.username), b.getParent());
        });
        OPS.put("RemoveUnreachableChild", (o, b) -> peergos.server.util.RemoveUnreachableChild.removeUnreachableChild(o, b.getParent(), "b", true) ?
                "would detach it" : "no");
    }

    private static Path target(UserContext o, Path b) {
        Path home = PathUtil.get(o.username);
        String name = "t-" + b.getParent().getFileName();
        mkdir(o, home, name);
        return home.resolve(name);
    }

    private static Object move(UserContext o, Path b, boolean keepAccess) {
        Path t = target(o, b);
        get(o, b).moveTo(get(o, t), get(o, b.getParent()), b, o, () -> Futures.of(keepAccess)).join();
        return "moved" + after(o, t.resolve("b"));
    }

    /** What a fresh sign in finds: how many of the files are listed and can be read */
    private static String after(UserContext o, Path b) {
        UserContext fresh = signIn(o.username);
        Optional<FileWrapper> dir = fresh.getByPath(b).join();
        if (dir.isEmpty())
            return "; IT IS GONE";
        Set<FileWrapper> kids = dir.get().getChildren(crypto.hasher, fresh.network).join();
        long read = kids.stream().filter(f -> ! f.isDirectory())
                .filter(f -> outcome(() -> {
                    Serialize.readFully(f.getInputStream(fresh.network, crypto, x -> {}).join(), f.getSize()).join();
                    return "ok";
                }).equals("ok")).count();
        return "; then lists " + kids.size() + ", can read " + read;
    }

    public static void main(String[] a) throws Exception {
        init();
        CryptreeNode.setMaxChildLinkPerBlob(3);
        List<String> kinds = new ArrayList<>(KINDS.keySet());
        List<Integer> chosen = a.length > 0 && ! a[0].equals("all") ?
                Arrays.stream(a[0].split(",")).map(Integer::parseInt).collect(Collectors.toList()) :
                IntStream.range(0, kinds.size()).boxed().collect(Collectors.toList());
        int seconds = a.length > 1 ? Integer.parseInt(a[1]) : 20;
        int parallel = a.length > 2 ? Integer.parseInt(a[2]) : 4;
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        Map<String, List<String>> results = new ConcurrentHashMap<>();
        List<Future<?>> running = new ArrayList<>();
        for (int k : chosen) {
            String kind = kinds.get(k);
            running.add(pool.submit(() -> {
                List<String> lines = Collections.synchronizedList(new ArrayList<>());
                results.put(kind, lines);
                try {
                    String suffix = "" + Math.abs(random.nextInt() % 1_000_000);
                    UserContext owner, writer;
                    synchronized (KINDS) {
                        owner = signIn("mo" + suffix);
                        writer = signIn("mw" + suffix);
                        PeergosNetworkUtils.friendBetweenGroups(List.of(owner), List.of(writer));
                    }
                    Path c = PathUtil.get(owner.username, "c");
                    mkdir(owner, PathUtil.get(owner.username), "c");
                    upload(owner, c, "keep1");
                    upload(owner, c, "keep2");
                    owner.shareReadAccessWith(c, Set.of(writer.username)).join();
                    int n = 0;
                    for (Map.Entry<String, BiFunction<UserContext, Path, Object>> op : OPS.entrySet()) {
                        if (System.getProperty("ops") != null && ! Arrays.asList(System.getProperty("ops").split(",")).contains(op.getKey().replace(" ", "_").replace(",", "")))
                            continue;
                        String res;
                        try {
                            UserContext o = signIn(owner.username);
                            Path home = PathUtil.get(owner.username), parent = home.resolve("a" + n++), b = parent.resolve("b");
                            mkdir(o, home, parent.getFileName().toString());
                            mkdir(o, parent, "b");
                            mkdir(o, parent, "sibling");
                            for (int i = 0; i < FILES; i++)
                                upload(o, b, "f" + i);
                            o.shareWriteAccessWith(b, Set.of(writer.username)).join();
                            KINDS.get(kind).apply(signIn(writer.username), b);
                            UserContext fresh = signIn(owner.username);
                            long t0 = System.currentTimeMillis();
                            res = outcome(seconds, () -> op.getValue().apply(fresh, b));
                            long took = System.currentTimeMillis() - t0;
                            if (took > 5_000)
                                res += " (" + took / 1000 + " s)";
                            String others = outcome(() -> {
                                UserContext now = signIn(owner.username);
                                return read(now, c.resolve("keep1")) + read(now, c.resolve("keep2"));
                            });
                            if (! others.equals("contents of keep1contents of keep2"))
                                res += "; /c IS DAMAGED: " + others;
                        } catch (Throwable t) {
                            res = "SETUP " + outcome(() -> {
                                throw new RuntimeException(t);
                            });
                        }
                        String line = "RV " + kind + " | " + op.getKey() + " | " + (res.length() > 230 ? res.substring(0, 230) + "..." : res);
                        lines.add(line);
                        System.out.println("\nLIVE " + line);
                    }
                } catch (Throwable t) {
                    lines.add("RV " + kind + " | SETUP FAILED " + t);
                    t.printStackTrace();
                }
                return null;
            }));
        }
        for (Future<?> f : running)
            f.get();
        System.out.println("\nTABLE");
        for (int k : chosen)
            results.get(kinds.get(k)).forEach(System.out::println);
        System.exit(0);
    }
}
