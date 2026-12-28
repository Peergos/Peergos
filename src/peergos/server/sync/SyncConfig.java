package peergos.server.sync;

import org.peergos.config.Jsonable;
import peergos.server.net.SyncConfigHandler;
import peergos.server.util.Args;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class SyncConfig implements Jsonable {
    public final List<String> localDirs, remotePaths, links;
    public final List<Boolean> syncLocalDeletes, syncRemoteDeletes, allowOnMobile;
    public final int maxDownloadParallelism, minFreeSpacePercent;
    public final boolean paused;
    /** When a pause ends by itself, in epoch millis, or 0 for one that lasts until the user resumes. */
    public final long pausedUntil;

    public SyncConfig(List<String> localDirs,
                      List<String> remotePaths,
                      List<String> links,
                      List<Boolean> syncLocalDeletes,
                      List<Boolean> syncRemoteDeletes,
                      List<Boolean> allowOnMobile,
                      int maxDownloadParallelism,
                      int minFreeSpacePercent,
                      boolean paused,
                      long pausedUntil) {
        if (localDirs.size() != remotePaths.size())
            throw new IllegalStateException("Invalid SyncConfig!");
        if (localDirs.size() != links.size())
            throw new IllegalStateException("Invalid SyncConfig!");
        if (localDirs.size() != syncLocalDeletes.size())
            throw new IllegalStateException("Invalid SyncConfig!");
        if (localDirs.size() != syncRemoteDeletes.size())
            throw new IllegalStateException("Invalid SyncConfig!");
        if (localDirs.size() != allowOnMobile.size())
            throw new IllegalStateException("Invalid SyncConfig!");
        this.localDirs = localDirs;
        this.remotePaths = remotePaths;
        this.links = links;
        this.syncLocalDeletes = syncLocalDeletes;
        this.syncRemoteDeletes = syncRemoteDeletes;
        this.allowOnMobile = allowOnMobile;
        this.maxDownloadParallelism = maxDownloadParallelism;
        this.minFreeSpacePercent = minFreeSpacePercent;
        this.paused = paused;
        this.pausedUntil = pausedUntil;
    }

    public Map<String, Object> toJsonWithoutCaps() {
        LinkedHashMap<String, Object> res = new LinkedHashMap<>();
        List<Object> pairs = new ArrayList<>();
        for (int i = 0; i < localDirs.size(); i++) {
            LinkedHashMap<String, Object> pair = new LinkedHashMap<>();
            pair.put("localpath", localDirs.get(i));
            pair.put("remotepath", remotePaths.get(i));
            String link = links.get(i);
            // only return the link champ label, which is not sensitive, but enough for the owner to delete it
            pair.put("label", link.substring(link.lastIndexOf("/", link.indexOf("#")) + 1, link.indexOf("#")));
            pair.put("syncLocalDeletes", syncLocalDeletes.get(i));
            pair.put("syncRemoteDeletes", syncRemoteDeletes.get(i));
            pair.put("allowOnMobile", allowOnMobile.get(i));
            pairs.add(pair);
        }
        res.put("pairs", pairs);
        return res;
    }

    @Override
    public Map<String, Object> toJson() {
        LinkedHashMap<String, Object> res = new LinkedHashMap<>();
        List<Object> pairs = new ArrayList<>();
        for (int i = 0; i < localDirs.size(); i++) {
            LinkedHashMap<String, Object> pair = new LinkedHashMap<>();
            String rawLocalDir = localDirs.get(i);
            String localDir = isWindows() ? rawLocalDir.replaceAll("\\\\\\\\", "\\\\") : rawLocalDir;
            pair.put("localpath", localDir);
            pair.put("remotepath", remotePaths.get(i));
            pair.put("link", links.get(i));
            pair.put("syncLocalDeletes", syncLocalDeletes.get(i));
            pair.put("syncRemoteDeletes", syncRemoteDeletes.get(i));
            pair.put("allowOnMobile", allowOnMobile.get(i));
            pairs.add(pair);
        }
        res.put("pairs", pairs);
        res.put("maxParallelism", maxDownloadParallelism);
        res.put("minPercentFreeSpace", minFreeSpacePercent);
        res.put("paused", paused);
        res.put("pausedUntil", pausedUntil);
        return res;
    }

    public static SyncConfig fromJson(Map<String, Object> json) {
        List<Map<String, Object>> jsonList = (List<Map<String, Object>>) json.get("pairs");
        List<String> localDirs = new ArrayList<>();
        List<String> links = new ArrayList<>();
        List<String> remoteDirs = new ArrayList<>();
        List<Boolean> syncLocalDeletes= new ArrayList<>();
        List<Boolean> syncRemoteDeletes= new ArrayList<>();
        List<Boolean> allowOnMobile = new ArrayList<>();
        for (Map<String, Object> pair : jsonList) {
            localDirs.add((String)pair.get("localpath"));
            links.add((String)pair.get("link"));
            remoteDirs.add((String)pair.get("remotepath"));
            syncLocalDeletes.add((Boolean)pair.get("syncLocalDeletes"));
            syncRemoteDeletes.add((Boolean)pair.get("syncRemoteDeletes"));
            // Older config files predate this flag; treat missing as not allowed.
            Boolean allow = (Boolean) pair.get("allowOnMobile");
            allowOnMobile.add(allow != null && allow);
        }
        // Older config files predate this flag; treat missing as running.
        Boolean paused = (Boolean) json.get("paused");
        Number pausedUntil = (Number) json.get("pausedUntil");
        return new SyncConfig(localDirs, remoteDirs, links, syncLocalDeletes, syncRemoteDeletes, allowOnMobile,
                (Integer)json.get("maxParallelism"), (Integer)json.get("minPercentFreeSpace"), paused != null && paused,
                pausedUntil == null ? 0 : pausedUntil.longValue());
    }

    public static List<String> getLinks(Args updated) {
        if (! updated.hasArg("links"))
            return new ArrayList<>();
        return new ArrayList<>(Arrays.asList(updated.getArg("links").split(",")));
    }

    public static List<String> getLocalDirs(Args updated) {
        if (! updated.hasArg("local-dirs"))
            return new ArrayList<>();
        return new ArrayList<>(Arrays.asList(updated.getArg("local-dirs").split(",")));
    }

    public static List<String> getRemotePaths(Args updated) {
        if (updated.hasArg("remote-paths")) {
            return new ArrayList<>(Arrays.asList(updated.getArg("remote-paths").split("//")));
        }
        return Collections.emptyList();
    }

    public static List<Boolean> getSyncLocalDeletes(Args updated) {
        if (! updated.hasArg("sync-local-deletes"))
            return new ArrayList<>();
        return new ArrayList<>(Stream.of(updated.getArg("sync-local-deletes").split(","))
                .map(Boolean::parseBoolean)
                .collect(Collectors.toList()));
    }

    public static List<Boolean> getSyncRemoteDeletes(Args updated) {
        if (! updated.hasArg("sync-remote-deletes"))
            return new ArrayList<>();
        return new ArrayList<>(Stream.of(updated.getArg("sync-remote-deletes").split(","))
                .map(Boolean::parseBoolean)
                .collect(Collectors.toList()));
    }

    public static List<Boolean> getAllowOnMobile(Args updated, int size) {
        if (! updated.hasArg("allow-on-mobile"))
            return new ArrayList<>(Collections.nCopies(size, false));
        return new ArrayList<>(Stream.of(updated.getArg("allow-on-mobile").split(","))
                .map(Boolean::parseBoolean)
                .collect(Collectors.toList()));
    }

    public static SyncConfig fromArgs(Args a) {
        List<String> localDirs = getLocalDirs(a);
        return new SyncConfig(localDirs,
                getRemotePaths(a),
                getLinks(a),
                getSyncLocalDeletes(a),
                getSyncRemoteDeletes(a),
                getAllowOnMobile(a, localDirs.size()),
                a.getInt("max-parallelism", 32),
                a.getInt("min-free-space-percent", 5),
                false, 0);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase().startsWith("windows");
    }
}
