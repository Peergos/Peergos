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
                .with(RoutingService.ARG_ROUTING_RECOVERY.name, "true")
                .with(RoutingService.ARG_ROUTING_WORK_BITS.name, "16")
                .removeArg(IpfsWrapper.IPFS_BOOTSTRAP_NODES);
        try {
            Assert.assertFalse(RoutingService.hasRun(args));
            ServerProcesses first = Main.PKI_INIT.main(args);
            int port = args.getInt("port");
            peergos.shared.user.UserContext user = peergos.shared.user.UserContext.signUp("ranlog", "password", "",
                    Builder.buildLocalJavaNetworkAccess(port).join(), crypto).join();
            String recoveryKey = "abandon-ability-able-about-above-absent-absorb-abstract-absurd-abuse-access-accident";
            Assert.assertTrue(user.commitRecoveryKey(recoveryKey).join());
            // a backup of the routing log's store from before a recovery
            java.nio.file.Path sql = args.fromPeergosDir(RoutingService.ARG_ROUTING_SQL_FILE.name,
                    RoutingService.ARG_ROUTING_SQL_FILE.defaultValue.get());
            java.nio.file.Path backup = sql.resolveSibling("routing.sql.backup");
            java.nio.file.Files.copy(sql, backup);
            peergos.shared.user.UserContext.recoverAccount("ranlog", recoveryKey, "new-password",
                    "zoo-zone-zero-youth-young-you-yellow-year-yard-wrong-write-wrist", false,
                    Builder.buildLocalJavaNetworkAccess(port).join(), crypto, x -> {}).join();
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
                        Assert.assertTrue("the recovery's rotation", again.localApi.storage.identityKeys().rotated(user.signer.publicKeyHash).join().isPresent());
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

            // restored from the backup older than the recovery: until it has synced again it can't say even a hosted
            // identity's key is the one it holds
            java.nio.file.Files.copy(backup, sql, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            ServerProcesses restored = Main.PEERGOS.main(args.with(RoutingService.ARG_ROUTING_PEERS.name,
                    "12D3KooWFeNXWhKkHecwJZGZEanQbniMs57XhJMvMhbXZkN4hPmF"));
            try {
                long until = System.currentTimeMillis() + 20_000;
                while (System.currentTimeMillis() < until) {
                    try {
                        restored.localApi.storage.identityKeys().rotated(user.signer.publicKeyHash).join();
                        Assert.fail("answered from a store older than what the server held");
                    } catch (java.util.concurrent.CompletionException expected) {
                        Assert.assertTrue(expected.getMessage().contains("not synced"));
                    }
                    Thread.sleep(1_000);
                }
            } finally {
                stop(restored);
            }
        } finally {
            deleteFiles(args.fromPeergosDir("", "").toFile());
        }
    }
}
