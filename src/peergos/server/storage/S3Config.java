package peergos.server.storage;

import peergos.server.util.*;

import java.util.*;

public class S3Config {
    public final String path, bucket, region, accessKey, secretKey, regionEndpoint;
    public final Optional<String> storageClass;
    /** Sign urls for both the bucket's own host and the path style one, so a browser can make twice the connections */
    public final boolean bothHostStyles;

    /**
     *
     * @param path The root path to store blocks within the bucket
     * @param bucket The bucket name
     * @param region The S3 region e.g. eu-east-1
     * @param accessKey The S3 access key
     * @param secretKey The S3 secret key
     * @param regionEndpoint The location of the S3 endpoint e.g. us-east-1.linodeobjects.com
     */
    public S3Config(String path, String bucket, String region, String accessKey, String secretKey, String regionEndpoint, Optional<String> storageClass) {
        this(path, bucket, region, accessKey, secretKey, regionEndpoint, storageClass, false);
    }

    public S3Config(String path, String bucket, String region, String accessKey, String secretKey, String regionEndpoint,
                    Optional<String> storageClass, boolean bothHostStyles) {
        this.path = path;
        this.bucket = bucket;
        this.region = region;
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.regionEndpoint = regionEndpoint;
        this.storageClass = storageClass;
        this.bothHostStyles = bothHostStyles;
    }

    /** The host that names the bucket in the path instead */
    public String pathStyleHost() {
        return regionEndpoint;
    }

    public String pathStyleFolder() {
        return useHttps() ? bucket + "/" + folder() : folder();
    }

    /** The hosts urls are signed for, each with the folder blocks are under there */
    public List<String> signingHosts() {
        return bothHostStyles ? List.of(getHost(), pathStyleHost()) : List.of(getHost());
    }

    public List<String> signingFolders() {
        return bothHostStyles ? List.of(folder(), pathStyleFolder()) : List.of(folder());
    }

    public String getHost() {
        return bucket + "." + regionEndpoint;
    }

    public boolean useHttps() {
        String host = getHost();
        return ! host.endsWith("localhost") && ! host.contains("localhost:");
    }

    /** Where blocks go in the bucket, with the bucket itself first where its host doesn't name it */
    public String folder() {
        return (useHttps() ? "" : bucket + "/") + (path.isEmpty() || path.endsWith("/") ? path : path + "/");
    }

    public String s3UploaderUrl() {
        return (useHttps() ? "https" : "http") + "://" + getHost() + "/" + folder() + S3Uploader.KEY;
    }

    /** The page browsers can frame to write blocks without a CORS preflight each, where they write to S3 directly */
    public static Optional<String> getS3UploaderUrl(Args a) {
        if (! useS3(a) || ! a.getBoolean("direct-s3-writes", false))
            return Optional.empty();
        return Optional.of(build(a, Optional.empty()).s3UploaderUrl());
    }

    static boolean isBackblaze(String regionEndpoint) {
        return regionEndpoint.equals("backblazeb2.com") || regionEndpoint.endsWith(".backblazeb2.com");
    }

    public static boolean useS3(Args a) {
        return a.hasArg("s3.bucket");
    }

    public static boolean useS3(Args a, String prefix) {
        return a.hasArg(prefix + "s3.bucket");
    }

    public static S3Config build(Args a, Optional<String> prefix) {
        String path = a.getArg(prefix.orElse("") + "s3.path", "");
        String bucket = a.getArg(prefix.orElse("") + "s3.bucket");
        String region = a.getArg(prefix.orElse("") + "s3.region");
        String accessKey = a.getArg(prefix.orElse("") + "s3.accessKey", "");
        String secretKey = a.getArg(prefix.orElse("") + "s3.secretKey", "");
        String regionEndpoint = a.getArg(prefix.orElse("") + "s3.region.endpoint", bucket + ".amazonaws.com");
        boolean glacier = a.getBoolean(prefix.orElse("") + "use-glacier", false);
        Optional<String> storageClass = glacier ? Optional.of("GLACIER") : Optional.empty();
        // on by default only where we know path style requests work
        String bothArg = prefix.orElse("") + "s3.both-host-styles";
        boolean bothHostStyles = a.hasArg(bothArg) ? a.getBoolean(bothArg) : isBackblaze(regionEndpoint);
        return new S3Config(path, bucket, region, accessKey, secretKey, regionEndpoint, storageClass, bothHostStyles);
    }

    public static Optional<String> getPublicReadUrl(Args a) {
        return Optional.ofNullable(a.getArg("blockstore-url", null));
    }

    public static List<String> getBlockstoreDomains(Args a) {
        if (! useS3(a))
            return Collections.emptyList();
        Optional<String> publicReads = getPublicReadUrl(a);
        S3Config config = S3Config.build(a,  Optional.empty());
        List<String> res = new ArrayList<>();
        res.add(config.getHost());
        // the path style host is shared by every bucket there, so only this one's path, or the page could write to any of them
        if (config.bothHostStyles)
            res.add(config.pathStyleHost() + "/" + config.pathStyleFolder());
        publicReads.ifPresent(url -> res.add(url.replaceFirst("^https?://", "")));
        return res;
    }
}
