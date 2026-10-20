package peergos.shared.user;

import jsinterop.annotations.JsMethod;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.login.*;
import peergos.shared.login.mfa.*;
import peergos.shared.util.*;

import java.util.*;
import java.util.concurrent.*;

public interface Account {
    /** Auth signed by identity
     *
     * @param login
     * @param auth
     * @return
     */
    CompletableFuture<Boolean> setLoginData(LoginData login, byte[] auth, boolean forceLocal);

    /** Routed by username, which in a session logged in as username@peerid is that rather than login.username. */
    default CompletableFuture<Boolean> setLoginData(String username, LoginData login, byte[] auth, boolean forceLocal) {
        return setLoginData(login, auth, forceLocal);
    }

    default CompletableFuture<Boolean> setLoginData(LoginData login,
                                                    SigningPrivateKeyAndPublicHash identity,
                                                    boolean forceLocal) {
        return identity.secret.signatureOnly(login.serialize(), SigningDomain.LOGIN)
                .thenCompose(auth -> setLoginData(login, auth, forceLocal));
    }

    /** Auth signed by login keypair
     *
     * @param username
     * @param authorisedReader
     * @param auth
     * @param mfa
     * @param deviceToken from a previous login on this device, which gives it a failure budget of its own
     * @return
     */
    CompletableFuture<LoginResponse> getLoginData(String username,
                                                  PublicSigningKey authorisedReader,
                                                  byte[] auth,
                                                  Optional<MultiFactorAuthResponse>  mfa,
                                                  Optional<String> deviceToken,
                                                  boolean cacheMfaLoginData,
                                                                                   boolean forceProxy,
                                                                                   boolean forceNoCache);

    /** Auth signed by identity
     *
     * @param username
     * @param auth
     * @return
     */
    CompletableFuture<List<MultiFactorAuthMethod>> getSecondAuthMethods(String username, byte[] auth);

    @JsMethod
    default CompletableFuture<List<MultiFactorAuthMethod>> getSecondAuthMethods(String username, SigningPrivateKeyAndPublicHash identity) {
        TimeLimitedClient.SignedRequest req =
                new TimeLimitedClient.SignedRequest(Constants.LOGIN_URL + "listMfa", System.currentTimeMillis());
        return req.sign(identity.secret)
                .thenCompose(auth -> getSecondAuthMethods(username, auth));
    }

    CompletableFuture<Boolean> enableTotpFactor(String username, byte[] credentialId, String code, byte[] auth);

    @JsMethod
    default CompletableFuture<Boolean> enableTotpFactor(String username,
                                                        byte[] credentialId,
                                                        String code,
                                                        SigningPrivateKeyAndPublicHash identity) {
        TimeLimitedClient.SignedRequest req =
                TimeLimitedClient.SignedRequest.now(Constants.LOGIN_URL + "enableTotp", enableTotpParams(credentialId, code));
        return req.sign(identity.secret)
                .thenCompose(auth -> enableTotpFactor(username, credentialId, code, auth));
    }

    CompletableFuture<TotpKey> addTotpFactor(String username, byte[] auth);

    @JsMethod
    default CompletableFuture<TotpKey> addTotpFactor(String username, SigningPrivateKeyAndPublicHash identity) {
        TimeLimitedClient.SignedRequest req =
                new TimeLimitedClient.SignedRequest(Constants.LOGIN_URL + "addTotp", System.currentTimeMillis());
        return req.sign(identity.secret)
                .thenCompose(auth -> addTotpFactor(username, auth));
    }

    CompletableFuture<TotpKey> addMountFactor(String username, String name, byte[] auth);

    @JsMethod
    default CompletableFuture<TotpKey> addMountFactor(String username,
                                                      String name,
                                                      SigningPrivateKeyAndPublicHash identity) {
        TimeLimitedClient.SignedRequest req =
                TimeLimitedClient.SignedRequest.now(Constants.LOGIN_URL + "addMount", addMountParams(name));
        return req.sign(identity.secret)
                .thenCompose(auth -> addMountFactor(username, name, auth));
    }

    CompletableFuture<Boolean> enableMountFactor(String username, byte[] credentialId, String code, byte[] auth);

    @JsMethod
    default CompletableFuture<Boolean> enableMountFactor(String username,
                                                         byte[] credentialId,
                                                         String code,
                                                         SigningPrivateKeyAndPublicHash identity) {
        TimeLimitedClient.SignedRequest req =
                TimeLimitedClient.SignedRequest.now(Constants.LOGIN_URL + "enableMount", enableMountParams(credentialId, code));
        return req.sign(identity.secret)
                .thenCompose(auth -> enableMountFactor(username, credentialId, code, auth));
    }

    CompletableFuture<BackupCodes> generateBackupCodes(String username, byte[] auth);

    @JsMethod
    default CompletableFuture<BackupCodes> generateBackupCodes(String username, SigningPrivateKeyAndPublicHash identity) {
        TimeLimitedClient.SignedRequest req =
                new TimeLimitedClient.SignedRequest(Constants.LOGIN_URL + "genBackupCodes", System.currentTimeMillis());
        return req.sign(identity.secret)
                .thenCompose(auth -> generateBackupCodes(username, auth));
    }

    CompletableFuture<byte[]> registerSecurityKeyStart(String username, byte[] auth);

    @JsMethod
    default CompletableFuture<byte[]> registerSecurityKeyStart(String username, SigningPrivateKeyAndPublicHash identity) {
        TimeLimitedClient.SignedRequest req =
                new TimeLimitedClient.SignedRequest(Constants.LOGIN_URL + "registerWebauthnStart", System.currentTimeMillis());
        return req.sign(identity.secret)
                .thenCompose(auth -> registerSecurityKeyStart(username, auth));
    }

    CompletableFuture<Boolean> registerSecurityKeyComplete(String username, String keyName, MultiFactorAuthResponse resp, byte[] auth);

    @JsMethod
    default CompletableFuture<Boolean> registerSecurityKeyComplete(String username,
                                                                   String keyName,
                                                                   MultiFactorAuthResponse resp,
                                                                   SigningPrivateKeyAndPublicHash identity) {
        TimeLimitedClient.SignedRequest req =
                TimeLimitedClient.SignedRequest.now(Constants.LOGIN_URL + "registerWebauthnComplete", registerSecurityKeyParams(keyName));
        return req.sign(identity.secret)
                .thenCompose(auth -> registerSecurityKeyComplete(username, keyName, resp, auth));
    }

    CompletableFuture<Boolean> deleteSecondFactor(String username, byte[] credentialId, byte[] auth);
    @JsMethod
    default CompletableFuture<Boolean> deleteSecondFactor(String username, byte[] credentialId, SigningPrivateKeyAndPublicHash identity) {
        TimeLimitedClient.SignedRequest req =
                TimeLimitedClient.SignedRequest.now(Constants.LOGIN_URL + "deleteMfa", deleteMfaParams(credentialId));
        return req.sign(identity.secret)
                .thenCompose(auth -> deleteSecondFactor(username, credentialId, auth));
    }


    static SortedMap<String, String> enableTotpParams(byte[] credentialId, String code) {
        return TimeLimitedClient.params("credid", ArrayOps.bytesToHex(credentialId), "code", code);
    }

    static SortedMap<String, String> addMountParams(String name) {
        return TimeLimitedClient.params("name", name);
    }

    static SortedMap<String, String> enableMountParams(byte[] credentialId, String code) {
        return TimeLimitedClient.params("credid", ArrayOps.bytesToHex(credentialId), "code", code);
    }

    static SortedMap<String, String> registerSecurityKeyParams(String keyName) {
        return TimeLimitedClient.params("keyname", keyName);
    }

    static SortedMap<String, String> deleteMfaParams(byte[] credentialId) {
        return TimeLimitedClient.params("credid", ArrayOps.bytesToHex(credentialId));
    }

    static SortedMap<String, String> revokeAuthKeyParams(byte[] keyId) {
        return TimeLimitedClient.params("keyid", ArrayOps.bytesToHex(keyId));
    }

    String REVOKE_AUTH_KEY_PATH = Constants.LOGIN_URL + "revokeAuthKey";
    String REVOKE_AUTH_KEYS_PATH = Constants.LOGIN_URL + "revokeAuthKeys";

    /** Register an auth key with the user's home server, for their time-limited reads
     *
     * @param signedRegistration an AuthKey.Registration signed by the identity
     */
    default CompletableFuture<Boolean> registerAuthKey(String username, byte[] signedRegistration) {
        throw new IllegalStateException("Unsupported operation!");
    }

    /**
     * @param auth for REVOKE_AUTH_KEY_PATH, from one of the identity's auth keys, or the identity
     */
    default CompletableFuture<Boolean> revokeAuthKey(String username, byte[] keyId, byte[] auth) {
        throw new IllegalStateException("Unsupported operation!");
    }

    /** Revoke all of the identity's auth keys
     *
     * @param signedRequest a TimeLimitedClient.SignedRequest for REVOKE_AUTH_KEYS_PATH, signed by the identity
     */
    default CompletableFuture<Boolean> revokeAuthKeys(String username, byte[] signedRequest) {
        throw new IllegalStateException("Unsupported operation!");
    }
}
