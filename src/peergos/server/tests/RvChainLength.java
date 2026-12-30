package peergos.server.tests;

import peergos.shared.*;
import peergos.shared.crypto.symmetric.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.user.fs.cryptree.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/** How many chunks a folder may have, none of them looping, before each thing its owner does with it overflows the stack.
 *  Args are the lengths to try. */
public class RvChainLength extends RvSupport {

    /** Put this many empty chunks behind the first one, as the folder's writer can, or as a very big folder has */
    static void lengthen(UserContext w, Path b, int length) {
        FileWrapper dir = w.getByPath(b).join().get();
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
                CryptreeNode.DirAndChildren made = CryptreeNode.createDir(peergos.shared.MaybeMultihash.empty(), first.rBaseKey, null, Optional.empty(),
                        FileProperties.EMPTY, Optional.empty(), parentKey, at.get(i + 1), CryptreeNode.ChildrenLinks.empty(), cap.bat,
                        dir.getPointer().fileAccess.mirrorBatId(), crypto.random, crypto.hasher).join();
                Snapshot before = now;
                now = IpfsTransaction.call(first.owner, tid -> made.commit(before, c, cap, dir.signingPair(), n, tid), n.dhtClient).join();
            }
            return Futures.of(now);
        }).join();
        FileWrapper changed = w.getByPath(b).join().get();
        RetrievedCapability start = changed.getPointer();
        rewrite(w, changed, start, true, links(w, changed, start), at.get(0));
    }

    public static void main(String[] a) {
        init();
        Map<String, BiFunction<UserContext, Path, Object>> ops = new LinkedHashMap<>();
        ops.put("list it", (o, b) -> names(o, b).size());
        ops.put("revoke write access", (o, b) -> o.unShareWriteAccessWith(b, o.sharedWith(b).join().writeAccess).join());
        ops.put("move it, revoking access", (o, b) -> {
            mkdir(o, b.getParent(), "t");
            return o.getByPath(b).join().get().moveTo(o.getByPath(b.resolveSibling("t")).join().get(), o.getByPath(b.getParent()).join().get(),
                    b, o, () -> Futures.of(false)).join();
        });
        ops.put("delete it", (o, b) -> o.getByPath(b).join().get().remove(o.getByPath(b.getParent()).join().get(), b, o).join());
        Set<String> failed = new HashSet<>();
        for (String l : a) {
            int length = Integer.parseInt(l);
            for (Map.Entry<String, BiFunction<UserContext, Path, Object>> op : ops.entrySet()) {
                if (failed.contains(op.getKey()))
                    continue;
                Pair<UserContext, UserContext> users = sharedFolder("c");
                Path b = PathUtil.get(users.left.username, "a", "b");
                lengthen(users.right, b, length);
                UserContext owner = signIn(users.left.username);
                String res = outcome(60, () -> op.getValue().apply(owner, b));
                System.out.println("\nRV " + op.getKey() + ", " + length + " more chunks: " + (res.startsWith("FAILED") || res.startsWith("HUNG") ? res : "ok"));
                if (res.startsWith("FAILED") || res.startsWith("HUNG"))
                    failed.add(op.getKey());
            }
        }
        System.exit(0);
    }
}
