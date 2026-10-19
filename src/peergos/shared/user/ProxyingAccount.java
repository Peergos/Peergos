package peergos.shared.user;

import peergos.shared.corenode.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.login.*;
import peergos.shared.login.mfa.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

public class ProxyingAccount implements Account {

    private final List<Cid> serverIds;
    private final CoreNode core;
    private final Account local;
    private final AccountProxy p2p;
    private final Function<PublicKeyHash, Boolean> weMirror;

    public ProxyingAccount(List<Cid> serverIds,
                           CoreNode core,
                           Account local,
                           AccountProxy p2p,
                           Function<PublicKeyHash, Boolean> weMirror) {
        this.serverIds = serverIds;
        this.core = core;
        this.local = local;
        this.p2p = p2p;
        this.weMirror = weMirror;
    }

    @Override
    public CompletableFuture<Boolean> setLoginData(LoginData login, byte[] auth, boolean forceLocal) {
        return core.getPublicKeyHash(login.username).thenCompose(idOpt -> forceLocal ?
                local.setLoginData(login, auth, true) :
                Proxy.redirectCall(core,
                        serverIds,
                        idOpt.get(),
                        () -> local.setLoginData(login, auth, false),
                        target -> p2p.setLoginData(target, login, auth)));
    }

    @Override
    public CompletableFuture<LoginResponse> getLoginData(String username,
                                                         PublicSigningKey authorisedReader,
                                                         byte[] auth,
                                                         Optional<MultiFactorAuthResponse> mfa,
                                                         Optional<String> deviceToken,
                                                         boolean cacheMfaLoginData,
                                                         boolean forceProxy,
                                                         boolean forceNoCache) {
        LoginName name = LoginName.parse(username);
        if (name.server.isPresent())
            return toNamedServer(name,
                    () -> local.getLoginData(name.username, authorisedReader, auth, mfa, deviceToken, false, forceProxy, forceNoCache),
                    target -> p2p.getLoginData(target, name.username, authorisedReader, auth, mfa, deviceToken));
        // a mirror of the login data is only used when the home server can't be reached, and only holds
        // an entry at all for a user without 2FA, whose login data we were able to mirror
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCallWithMirrorFallback(core,
                serverIds,
                idOpt.get(),
                // a device token is only any use from the home server, so don't let a mirror replace it
                () -> local.getLoginData(username, authorisedReader, auth, mfa, deviceToken, false, forceProxy, forceNoCache)
                        .thenCompose(res -> Proxy.isHomeServer(core, serverIds, idOpt.get())
                                .thenApply(home -> home ? res : res.withoutDeviceToken())),
                target -> p2p.getLoginData(target, username, authorisedReader, auth, mfa, deviceToken),
                weMirror));
    }

    /** A username@peerid names the server the username belongs to, so it is asked directly, following the server's
     *  rotations, rather than found through the PKI (remove-pki §12.1).
     */
    private <V> CompletableFuture<V> toNamedServer(LoginName name,
                                                   Supplier<CompletableFuture<V>> direct,
                                                   Function<Multihash, CompletableFuture<V>> proxied) {
        Multihash target = name.server.get();
        if (serverIds.stream().anyMatch(id -> id.bareMultihash().equals(target.bareMultihash())))
            return direct.get();
        return Futures.asyncExceptionally(() -> proxied.apply(target),
                t -> core.getNextServerId(target).thenCompose(next -> next.isPresent() ?
                        proxied.apply(new Cid(1, Cid.Codec.LibP2pKey, next.get().type, next.get().getHash())) :
                        Futures.errored(t)));
    }

    @Override
    public CompletableFuture<TotpKey> addTotpFactor(String username, byte[] auth) {
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCall(core,
                serverIds,
                idOpt.get(),
                () -> local.addTotpFactor(username, auth),
                target -> p2p.addTotpFactor(target, username, auth)));
    }

    @Override
    public CompletableFuture<TotpKey> addMountFactor(String username, String name, byte[] auth) {
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCall(core,
                serverIds,
                idOpt.get(),
                () -> local.addMountFactor(username, name, auth),
                target -> p2p.addMountFactor(target, username, name, auth)));
    }

    @Override
    public CompletableFuture<Boolean> enableMountFactor(String username, byte[] credentialId, String code, byte[] auth) {
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCall(core,
                serverIds,
                idOpt.get(),
                () -> local.enableMountFactor(username, credentialId, code, auth),
                target -> p2p.enableMountFactor(target, username, credentialId, code, auth)));
    }

    @Override
    public CompletableFuture<BackupCodes> generateBackupCodes(String username, byte[] auth) {
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCall(core,
                serverIds,
                idOpt.get(),
                () -> local.generateBackupCodes(username, auth),
                target -> p2p.generateBackupCodes(target, username, auth)));
    }

    @Override
    public CompletableFuture<byte[]> registerSecurityKeyStart(String username, byte[] auth) {
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCall(core,
                serverIds,
                idOpt.get(),
                () -> local.registerSecurityKeyStart(username, auth),
                target -> p2p.registerSecurityKeyStart(target, username, auth)));
    }



    @Override
    public CompletableFuture<Boolean> registerSecurityKeyComplete(String username, String keyName, MultiFactorAuthResponse resp, byte[] auth) {
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCall(core,
                serverIds,
                idOpt.get(),
                () -> local.registerSecurityKeyComplete(username, keyName, resp, auth),
                target -> p2p.registerSecurityKeyComplete(target, username, keyName, resp, auth)));
    }

    @Override
    public CompletableFuture<List<MultiFactorAuthMethod>> getSecondAuthMethods(String username, byte[] auth) {
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCall(core,
                serverIds,
                idOpt.get(),
                () -> local.getSecondAuthMethods(username, auth),
                target -> p2p.getSecondAuthMethods(target, username, auth)));
    }

    @Override
    public CompletableFuture<Boolean> enableTotpFactor(String username, byte[] credentialId, String code, byte[] auth) {
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCall(core,
                serverIds,
                idOpt.get(),
                () -> local.enableTotpFactor(username, credentialId, code, auth),
                target -> p2p.enableTotpFactor(target, username, credentialId, code, auth)));
    }

    @Override
    public CompletableFuture<Boolean> deleteSecondFactor(String username, byte[] credentialId, byte[] auth) {
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCall(core,
                serverIds,
                idOpt.get(),
                () -> local.deleteSecondFactor(username, credentialId, auth),
                target -> p2p.deleteSecondFactor(username, credentialId, auth)));
    }

    @Override
    public CompletableFuture<Boolean> registerAuthKey(String username, byte[] signedRegistration) {
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCall(core,
                serverIds,
                idOpt.get(),
                () -> local.registerAuthKey(username, signedRegistration),
                target -> p2p.registerAuthKey(target, username, signedRegistration)));
    }

    @Override
    public CompletableFuture<Boolean> revokeAuthKey(String username, byte[] keyId, byte[] auth) {
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCall(core,
                serverIds,
                idOpt.get(),
                () -> local.revokeAuthKey(username, keyId, auth),
                target -> p2p.revokeAuthKey(target, username, keyId, auth)));
    }

    @Override
    public CompletableFuture<Boolean> revokeAuthKeys(String username, byte[] signedRequest) {
        return core.getPublicKeyHash(username).thenCompose(idOpt -> Proxy.redirectCall(core,
                serverIds,
                idOpt.get(),
                () -> local.revokeAuthKeys(username, signedRequest),
                target -> p2p.revokeAuthKeys(target, username, signedRequest)));
    }
}
