package peergos.server.tests.linux;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.server.tests.util.*;
import peergos.server.util.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.time.*;
import java.util.*;

public class S3HostStylesTests {
    private static final Hasher hasher = JavaCrypto.init().hasher;

    @Test
    public void bothStylesNameTheSameFolder() {
        S3Config one = new S3Config("", "bucket", "us-east-005", "a", "s", "s3.us-east-005.backblazeb2.com", Optional.empty(), false);
        Assert.assertEquals(List.of("bucket.s3.us-east-005.backblazeb2.com"), one.signingHosts());

        S3Config both = new S3Config("", "bucket", "us-east-005", "a", "s", "s3.us-east-005.backblazeb2.com", Optional.empty(), true);
        Assert.assertEquals(List.of("bucket.s3.us-east-005.backblazeb2.com", "s3.us-east-005.backblazeb2.com"), both.signingHosts());
        Assert.assertEquals(List.of("", "bucket/"), both.signingFolders());

        S3Config withPath = new S3Config("blocks", "bucket", "us-east-005", "a", "s", "s3.us-east-005.backblazeb2.com", Optional.empty(), true);
        Assert.assertEquals(List.of("blocks/", "bucket/blocks/"), withPath.signingFolders());
    }

    @Test
    public void theSharedHostIsInTheContentSecurityPolicyOnlyForThisBucket() {
        String[] base = {"-s3.bucket", "bucket", "-s3.region", "r", "-s3.region.endpoint", "s3.r.example.com"};
        Assert.assertEquals(List.of("bucket.s3.r.example.com"), S3Config.getBlockstoreDomains(Args.parse(base)));

        Args both = Args.parse(base).with("s3.both-host-styles", "true");
        Assert.assertEquals(List.of("bucket.s3.r.example.com", "s3.r.example.com/bucket/"), S3Config.getBlockstoreDomains(both));

        Args withPath = both.with("s3.path", "blocks");
        Assert.assertEquals(List.of("bucket.s3.r.example.com", "s3.r.example.com/bucket/blocks/"), S3Config.getBlockstoreDomains(withPath));
    }

    @Test
    public void onByDefaultOnlyForBackblaze() {
        String[] backblaze = {"-s3.bucket", "bucket", "-s3.region", "us-east-005", "-s3.region.endpoint", "s3.us-east-005.backblazeb2.com"};
        Assert.assertTrue(S3Config.build(Args.parse(backblaze), Optional.empty()).bothHostStyles);
        Assert.assertFalse(S3Config.build(Args.parse(backblaze).with("s3.both-host-styles", "false"), Optional.empty()).bothHostStyles);

        String[] other = {"-s3.bucket", "bucket", "-s3.region", "r", "-s3.region.endpoint", "s3.r.amazonaws.com"};
        Assert.assertFalse(S3Config.build(Args.parse(other), Optional.empty()).bothHostStyles);
        Assert.assertTrue(S3Config.build(Args.parse(other).with("s3.both-host-styles", "true"), Optional.empty()).bothHostStyles);

        String[] lookalike = {"-s3.bucket", "bucket", "-s3.region", "r", "-s3.region.endpoint", "s3.notbackblazeb2.com"};
        Assert.assertFalse(S3Config.build(Args.parse(lookalike), Optional.empty()).bothHostStyles);
    }

    @Test
    public void aBlockWrittenThroughOneHostReadsThroughTheOther() throws Exception {
        int port = TestPorts.getPort();
        LocalS3Server server = new LocalS3Server(Files.createTempDirectory("s3-host-styles"), "testbucket", "key", "secret", port);
        server.start();
        try {
            S3Config base = LocalS3Server.getConfig("testbucket", "key", "secret", port);
            S3Config config = new S3Config(base.path, base.bucket, base.region, base.accessKey, base.secretKey, base.regionEndpoint, Optional.empty(), true);
            List<String> hosts = config.signingHosts(), folders = config.signingFolders();
            Assert.assertEquals(2, hosts.size());
            byte[] data = "a block".getBytes();
            String sha = ArrayOps.bytesToHex(Hash.sha256(data));
            for (int w = 0; w < 2; w++) {
                String key = "B" + w;
                PresignedUrl put = S3Request.preSignPut(folders.get(w) + key, data.length, sha, Optional.empty(), false,
                        S3AdminRequests.asAwsDate(ZonedDateTime.now()), hosts.get(w), new HashMap<>(), config.region,
                        config.accessKey, config.secretKey, false, hasher).join();
                HttpUtil.putWithVersion(put, data);
                int r = 1 - w;
                PresignedUrl get = S3Request.preSignGet(folders.get(r) + key, Optional.of(600), Optional.empty(),
                        S3AdminRequests.asAwsDate(ZonedDateTime.now()), hosts.get(r), config.region, Optional.empty(),
                        config.accessKey, config.secretKey, false, hasher).join();
                Assert.assertArrayEquals(data, HttpUtil.get(get));
            }
        } finally {
            server.stop();
        }
    }
}
