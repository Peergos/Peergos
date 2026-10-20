package peergos.shared.login;

import peergos.shared.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.login.mfa.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

public class OfflineAccountStore implements Account {

    private final Account target;
    private final LoginCache local;
    private final OnlineState online;

    public OfflineAccountStore(Account target, LoginCache local, OnlineState online) {
        this.target = target;
        this.local = local;
        this.online = online;
    }

    @Override
    public CompletableFuture<Boolean> setLoginData(LoginData login, byte[] auth, boolean forceLocal) {
        return setLoginData(login.username, login, auth, forceLocal);
    }

    @Override
    public CompletableFuture<Boolean> setLoginData(String username, LoginData login, byte[] auth, boolean forceLocal) {
        return target.setLoginData(username, login, auth, forceLocal).thenCompose(r -> {
            if (r) // under the name logins look it up by
                return local.setLoginData(new LoginData(username, login.entryPoints, login.authorisedReader, Optional.empty()));
            return Futures.of(r);
        });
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
        return Futures.asyncExceptionally(() -> {
                    if (online.isOnline())
                        return target.getLoginData(username, authorisedReader, auth, mfa, deviceToken, cacheMfaLoginData, forceProxy, forceNoCache)
                                .thenApply(login -> {
                                    if (login.resp.isA() && (mfa.isEmpty() || cacheMfaLoginData))
                                        local.setLoginData(new LoginData(username, login.resp.a(), authorisedReader, Optional.empty()));
                                    else // disable offline login if MFA is enabled
                                        local.removeLoginData(username);
                                    return login;
                                });
                    online.updateAsync();
                    return local.getEntryData(username, authorisedReader).thenApply(e -> new LoginResponse(Either.a(e)));
                },
                t -> {
                    if (t.getMessage().contains("Incorrect+password"))
                        return Futures.errored(new IllegalStateException("Incorrect password!"));
                    if (online.isOfflineException(t))
                        return local.getEntryData(username, authorisedReader).thenApply(e -> new LoginResponse(Either.a(e)));
                    return Futures.errored(t);
                });
    }

    @Override
    public CompletableFuture<List<MultiFactorAuthMethod>> getSecondAuthMethods(String username, byte[] auth) {
        return target.getSecondAuthMethods(username, auth);
    }

    @Override
    public CompletableFuture<Boolean> enableTotpFactor(String username, byte[] credentialId, String code, byte[] auth) {
        return target.enableTotpFactor(username, credentialId, code, auth)
                .thenCompose(enabled -> disableOfflineLogin(username, enabled));
    }

    private CompletableFuture<Boolean> disableOfflineLogin(String username, boolean enabled) {
        if (! enabled)
            return Futures.of(false);
        return local.removeLoginData(username).thenApply(x -> true);
    }

    @Override
    public CompletableFuture<byte[]> registerSecurityKeyStart(String username, byte[] auth) {
        return target.registerSecurityKeyStart(username, auth);
    }

    @Override
    public CompletableFuture<Boolean> registerSecurityKeyComplete(String username, String keyName, MultiFactorAuthResponse resp, byte[] auth) {
        return target.registerSecurityKeyComplete(username, keyName, resp, auth)
                .thenCompose(registered -> disableOfflineLogin(username, registered));
    }

    @Override
    public CompletableFuture<Boolean> deleteSecondFactor(String username, byte[] credentialId, byte[] auth) {
        return target.deleteSecondFactor(username, credentialId, auth);
    }

    @Override
    public CompletableFuture<TotpKey> addTotpFactor(String username, byte[] auth) {
        return target.addTotpFactor(username, auth);
    }

    @Override
    public CompletableFuture<TotpKey> addMountFactor(String username, String name, byte[] auth) {
        return target.addMountFactor(username, name, auth);
    }

    /** Unlike a totp, this doesn't disable offline login: a mount factor never gates a person's
     *  login, so a cached login isn't a way around it.
     */
    @Override
    public CompletableFuture<Boolean> enableMountFactor(String username, byte[] credentialId, String code, byte[] auth) {
        return target.enableMountFactor(username, credentialId, code, auth);
    }

    @Override
    public CompletableFuture<BackupCodes> generateBackupCodes(String username, byte[] auth) {
        return target.generateBackupCodes(username, auth);
    }

    @Override
    public CompletableFuture<Boolean> registerAuthKey(String username, byte[] signedRegistration) {
        return target.registerAuthKey(username, signedRegistration);
    }

    @Override
    public CompletableFuture<Boolean> revokeAuthKey(String username, byte[] keyId, byte[] auth) {
        return target.revokeAuthKey(username, keyId, auth);
    }

    @Override
    public CompletableFuture<Boolean> revokeAuthKeys(String username, byte[] signedRequest) {
        return target.revokeAuthKeys(username, signedRequest);
    }
}
