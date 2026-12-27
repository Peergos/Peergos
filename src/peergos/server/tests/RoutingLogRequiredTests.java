package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.routing.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.routing.*;

import static peergos.server.tests.UserTests.deleteFiles;

public class RoutingLogRequiredTests {
    private static final peergos.shared.Crypto crypto = Main.initCrypto();

    private static void stop(ServerProcesses s) {
        try { s.localApi.stop(); } catch (Exception e) {}
        try { s.p2pApi.stop(); } catch (Exception e) {}
        try { if (s.ipfs != null) s.ipfs.stop(); } catch (Exception e) {}
    }

    @Test
    public void aServerThatRanTheLogWontStartWithoutIt() throws Exception {
        Args args = UserTests.buildArgs()
                .with("useIPFS", "true")
                .with("async-bootstrap", "true")
                .with(RoutingService.ARG_ROUTING_LOG.name, "true")
                .with(RoutingService.ARG_ROUTING_WORK_BITS.name, "16")
                .removeArg(IpfsWrapper.IPFS_BOOTSTRAP_NODES);
        try {
            Assert.assertFalse(RoutingService.hasRun(args));
            ServerProcesses first = Main.PKI_INIT.main(args);
            int port = args.getInt("port");
            peergos.shared.user.UserContext user = peergos.shared.user.UserContext.signUp("ranlog", "password", "",
                    Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
            stop(first);
            Assert.assertTrue(RoutingService.hasRun(args));

            Throwable refused = null;
            try {
                stop(Main.PEERGOS.main(args.with(RoutingService.ARG_ROUTING_LOG.name, "false")));
            } catch (Throwable t) {
                refused = t;
            }
            Assert.assertNotNull("a server whose log has run doesn't start without it", refused);
            boolean explained = false;
            for (Throwable c = refused; c != null; c = c.getCause())
                explained |= c.getMessage() != null && c.getMessage().contains("must run");
            Assert.assertTrue(refused.toString(), explained);

            // restarted as a normal server it is no longer the pki node, so the network's first node only by saying so
            ServerProcesses again = Main.PEERGOS.main(args.with(RoutingService.ARG_ROUTING_SEED.name, "true"));
            try {
                Assert.assertNotSame("with the log started, identities verify again",
                        IdentityKeys.NOT_READY, again.localApi.storage.identityKeys());
                long until = System.currentTimeMillis() + 180_000;
                while (true) {
                    try {
                        Assert.assertEquals(java.util.Optional.empty(), again.localApi.storage.identityKeys().rotated(user.signer.publicKeyHash).join());
                        break;
                    } catch (java.util.concurrent.CompletionException notSyncedYet) {
                        if (System.currentTimeMillis() > until)
                            throw notSyncedYet;
                        Thread.sleep(500);
                    }
                }
            } finally {
                stop(again);
            }
        } finally {
            deleteFiles(args.fromPeergosDir("", "").toFile());
        }
    }
}
