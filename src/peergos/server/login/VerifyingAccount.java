package peergos.server.login;

import peergos.server.util.*;
import peergos.shared.cbor.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.login.*;
import peergos.shared.login.mfa.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

public class VerifyingAccount implements Account {

    private final Account target;
    private final CoreNode core;
    private final ContentAddressedStorage storage;
    private final List<Cid> serverIds;
    private final Optional<AuthKeyStore> authKeys;
    private final TimeLimitedAuth auth;

    public VerifyingAccount(Account target,
                            CoreNode core,
                            ContentAddressedStorage storage,
                            List<Cid> serverIds,
                            Optional<AuthKeyStore> authKeys,
                            TimeLimitedAuth auth) {
        this.target = target;
        this.core = core;
        this.storage = storage;
        this.serverIds = serverIds;
        this.authKeys = authKeys;
        this.auth = auth;
    }

    private PublicKeyHash identity(String username) {
        return core.getPublicKeyHash(username).join()
                .orElseThrow(() -> new IllegalStateException("Unknown user " + username));
    }

    private boolean isHome(PublicKeyHash identity) {
        return Proxy.isHomeServer(core, serverIds, identity).join();
    }

    @Override
    public CompletableFuture<Boolean> setLoginData(LoginData login, byte[] auth, boolean forceLocal) {
        return setLoginData(login.username, login, auth, forceLocal);
    }

    @Override
    public CompletableFuture<Boolean> setLoginData(String username, LoginData login, byte[] auth, boolean forceLocal) {
        if (! LoginName.parse(username).username.equals(login.username))
            throw new IllegalStateException("Login data for " + login.username + " sent as " + username);
        PublicKeyHash identityHash = core.getPublicKeyHash(username).join().get();
        PublicSigningKey identity = storage.getSigningKey(identityHash, identityHash).join().get();
        identity.unsignMessage(ArrayOps.concat(auth, login.serialize()), SigningDomain.LOGIN).join(); // throws if auth isn't a valid signature
        return target.setLoginData(username, login, auth, forceLocal);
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
        // before anything else, so that every guess the throttle records cost the guesser a key derivation
        TimeLimited.isAllowedTime(auth, 24*3600, authorisedReader);
        return target.getLoginData(username, authorisedReader, auth, mfa, deviceToken, cacheMfaLoginData, forceProxy, forceNoCache);
    }

    @Override
    public CompletableFuture<List<MultiFactorAuthMethod>> getSecondAuthMethods(String username, byte[] auth) {
        PublicKeyHash identityHash = identity(username);
        // only the home server can check an auth key
        if (AuthKey.RequestAuth.parse(auth).isEmpty() || isHome(identityHash))
            this.auth.isAllowed(Constants.LOGIN_URL + "listMfa", auth, 24*3600, storage, identityHash);
        return target.getSecondAuthMethods(username, auth);
    }

    @Override
    public CompletableFuture<TotpKey> addTotpFactor(String username, byte[] auth) {
        PublicKeyHash identityHash = core.getPublicKeyHash(username).join().get();
        TimeLimited.isAllowed(Constants.LOGIN_URL + "addTotp", auth, 24*3600, storage, identityHash);
        return target.addTotpFactor(username, auth);
    }

    @Override
    public CompletableFuture<Boolean> enableTotpFactor(String username, byte[] credentialId, String code, byte[] auth) {
        PublicKeyHash identityHash = core.getPublicKeyHash(username).join().get();
        TimeLimited.isAllowed(Constants.LOGIN_URL + "enableTotp", Account.enableTotpParams(credentialId, code), auth, 24*3600, storage, identityHash);
        return target.enableTotpFactor(username, credentialId, code, auth);
    }

    @Override
    public CompletableFuture<TotpKey> addMountFactor(String username, String name, byte[] auth) {
        PublicKeyHash identityHash = core.getPublicKeyHash(username).join().get();
        TimeLimited.isAllowed(Constants.LOGIN_URL + "addMount", Account.addMountParams(name), auth, 24*3600, storage, identityHash);
        return target.addMountFactor(username, name, auth);
    }

    @Override
    public CompletableFuture<Boolean> enableMountFactor(String username, byte[] credentialId, String code, byte[] auth) {
        PublicKeyHash identityHash = core.getPublicKeyHash(username).join().get();
        TimeLimited.isAllowed(Constants.LOGIN_URL + "enableMount", Account.enableMountParams(credentialId, code), auth, 24*3600, storage, identityHash);
        return target.enableMountFactor(username, credentialId, code, auth);
    }

    @Override
    public CompletableFuture<BackupCodes> generateBackupCodes(String username, byte[] auth) {
        PublicKeyHash identityHash = core.getPublicKeyHash(username).join().get();
        TimeLimited.isAllowed(Constants.LOGIN_URL + "genBackupCodes", auth, 24*3600, storage, identityHash);
        return target.generateBackupCodes(username, auth);
    }

    @Override
    public CompletableFuture<byte[]> registerSecurityKeyStart(String username, byte[] auth) {
        PublicKeyHash identityHash = core.getPublicKeyHash(username).join().get();
        TimeLimited.isAllowed(Constants.LOGIN_URL + "registerWebauthnStart", auth, 24*3600, storage, identityHash);
        return target.registerSecurityKeyStart(username, auth);
    }

    @Override
    public CompletableFuture<Boolean> registerSecurityKeyComplete(String username, String keyName, MultiFactorAuthResponse resp, byte[] auth) {
        PublicKeyHash identityHash = core.getPublicKeyHash(username).join().get();
        TimeLimited.isAllowed(Constants.LOGIN_URL + "registerWebauthnComplete", Account.registerSecurityKeyParams(keyName), auth, 24*3600, storage, identityHash);
        return target.registerSecurityKeyComplete(username, keyName, resp, auth);
    }

    @Override
    public CompletableFuture<Boolean> deleteSecondFactor(String username, byte[] credentialId, byte[] auth) {
        PublicKeyHash identityHash = core.getPublicKeyHash(username).join().get();
        TimeLimited.isAllowed(Constants.LOGIN_URL + "deleteMfa", Account.deleteMfaParams(credentialId), auth, 24*3600, storage, identityHash);
        return target.deleteSecondFactor(username, credentialId, auth);
    }

    @Override
    public CompletableFuture<Boolean> registerAuthKey(String username, byte[] signedRegistration) {
        PublicKeyHash identityHash = identity(username);
        PublicSigningKey identity = storage.getSigningKey(identityHash, identityHash).join()
                .orElseThrow(() -> new IllegalStateException("Couldn't retrieve identity key!"));
        AuthKey.Registration reg = AuthKey.Registration.fromCbor(CborObject.fromByteArray(
                identity.unsignMessage(signedRegistration, SigningDomain.AUTH_KEY).join()));
        if (! reg.owner.equals(identityHash))
            throw new IllegalStateException("Auth key registered for another identity");
        if (! isHome(identityHash))
            return target.registerAuthKey(username, signedRegistration);
        if (authKeys.isEmpty())
            throw new IllegalStateException("Auth keys aren't supported here");
        if (serverIds.stream().noneMatch(id -> id.bareMultihash().equals(reg.server.bareMultihash())))
            throw new IllegalStateException("Auth key registered with another server");
        long now = System.currentTimeMillis();
        if (Math.abs(now - reg.createdMillis) > 300_000)
            throw new IllegalStateException("Stale auth key registration, is your clock accurate?");
        if (reg.expiryMillis <= now || reg.expiryMillis - reg.createdMillis > AuthKey.MAX_LIFETIME_MILLIS)
            throw new IllegalStateException("Invalid auth key expiry");
        if (reg.id.length != AuthKey.ID_BYTES || reg.secret.length != AuthKey.SECRET_BYTES)
            throw new IllegalStateException("Invalid auth key");
        authKeys.get().register(identityHash, reg.id, reg.secret, reg.createdMillis, reg.expiryMillis);
        return Futures.of(true);
    }

    @Override
    public CompletableFuture<Boolean> revokeAuthKey(String username, byte[] keyId, byte[] signedRequest) {
        PublicKeyHash identityHash = identity(username);
        if (! isHome(identityHash))
            return target.revokeAuthKey(username, keyId, signedRequest);
        auth.isAllowed(REVOKE_AUTH_KEY_PATH, Account.revokeAuthKeyParams(keyId), signedRequest, 300, storage, identityHash);
        authKeys.ifPresent(keys -> keys.revoke(identityHash, keyId));
        return Futures.of(true);
    }

    @Override
    public CompletableFuture<Boolean> revokeAuthKeys(String username, byte[] signedRequest) {
        PublicKeyHash identityHash = identity(username);
        // the identity, not one of the keys this revokes
        TimeLimited.isAllowed(REVOKE_AUTH_KEYS_PATH, signedRequest, 300, storage, identityHash);
        if (! isHome(identityHash))
            return target.revokeAuthKeys(username, signedRequest);
        authKeys.ifPresent(keys -> keys.revokeAll(identityHash));
        return Futures.of(true);
    }
}
