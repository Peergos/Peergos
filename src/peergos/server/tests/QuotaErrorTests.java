package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.net.*;
import java.util.*;
import java.util.stream.*;

/** Running out of quota part way through a bulk upload must fail as a quota error. */
public class QuotaErrorTests {

    private static final Args args = UserTests.buildArgs()
            .with("useIPFS", "false")
            .with("default-quota", Long.toString(64 * 1024 * 1024));
    private static UserService service;
    private final Crypto crypto = Main.initCrypto();
    private static final Random random = new Random(42);

    @BeforeClass
    public static void init() {
        service = Main.PKI_INIT.main(args).localApi;
    }

    @Test
    public void bulkUploadOverQuotaInProcess() throws Exception {
        ServerMessager.HTTP messager = new ServerMessager.HTTP(new JavaPoster(new URL("http://localhost:" + args.getInt("port")), false));
        NetworkAccess network = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, messager, crypto.hasher,
                List.of("peergos"), false);
        fillUntilRefused(network, 2000);
    }

    @Test
    public void bulkUploadOverQuotaOverHttp() throws Exception {
        NetworkAccess network = Builder.buildJavaNetworkAccess(new URL("http://localhost:" + args.getInt("port")), false,
                Optional.empty(), Optional.empty()).get();
        fillUntilRefused(network, 500);
    }

    private void fillUntilRefused(NetworkAccess network, int batchSize) {
        String username = "quota" + Math.abs(random.nextInt() % 100000);
        UserContext context = PeergosNetworkUtils.ensureSignedUp(username, "password", network, crypto);
        context.getUserRoot().join().mkdir("big", network, false, context.mirrorBatId(), crypto).join();
        for (int batch = 0; batch < 1000; batch++) {
            List<FileWrapper.FileUploadProperties> files = IntStream.range(0, batchSize)
                    .mapToObj(i -> new FileWrapper.FileUploadProperties("f" + UUID.randomUUID(), () -> AsyncReader.build(new byte[0]), 0, 0,
                            Optional.empty(), Optional.empty(), false, false, x -> {}))
                    .collect(Collectors.toList());
            try {
                context.getUserRoot().join().uploadSubtree(Stream.of(new FileWrapper.FolderUploadProperties(List.of("big"), files)),
                        context.mirrorBatId(), network, crypto, context.getTransactionService(),
                        f -> Futures.of(true), f -> Futures.of(true), () -> true).join();
            } catch (Exception e) {
                Throwable root = peergos.shared.util.Exceptions.getRootCause(e);
                if (! (root instanceof StorageQuotaExceededException) && ! isRefusal(root.getMessage())) {
                    e.printStackTrace();
                    Assert.fail("Expected a quota error after " + batch + " batches, got " + root);
                }
                Assert.assertTrue("Refused on the first batch", batch > 0);
                return;
            }
        }
        Assert.fail("Quota wasn't enforced");
    }

    private static boolean isRefusal(String message) {
        return message != null && (message.contains("quota") || message.contains("bandwidth"));
    }
}
