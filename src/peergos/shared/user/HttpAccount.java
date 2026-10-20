
package peergos.shared.user;

import peergos.shared.cbor.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.login.*;
import peergos.shared.login.mfa.*;
import peergos.shared.util.*;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

public class HttpAccount implements AccountProxy {
    private static final String P2P_PROXY_PROTOCOL = "/http";

    private final HttpPoster direct, p2p;
    private final String directUrlPrefix;
    private final Optional<DeviceTokenStore> deviceTokens;

    public HttpAccount(HttpPoster direct, HttpPoster p2p, Optional<DeviceTokenStore> deviceTokens) {
        this.direct = direct;
        this.p2p = p2p;
        this.directUrlPrefix = "";
        this.deviceTokens = deviceTokens;
    }

    public HttpAccount(HttpPoster direct, HttpPoster p2p) {
        this(direct, p2p, Optional.empty());
    }

    public HttpAccount(HttpPoster p2p, Multihash targetNodeID) {
        this.directUrlPrefix = getProxyUrlPrefix(targetNodeID);
        this.direct = p2p;
        this.p2p = p2p;
        this.deviceTokens = Optional.empty();
    }

    private static String getProxyUrlPrefix(Multihash targetId) {
        return "/p2p/" + targetId.toString() + P2P_PROXY_PROTOCOL + "/";
    }

    /** The server reads its query from URI.getQuery(), which has already percent decoded it, so a
     *  space has to go over as %20 - URLEncoder's form encoded '+' would arrive as a literal plus.
     */
    private static String encode(String component) {
        try {
            return URLEncoder.encode(component, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public CompletableFuture<Boolean> setLoginData(LoginData login, byte[] auth, boolean forceLocal) {
        return setLoginData(login.username, login, auth, forceLocal);
    }

    @Override
    public CompletableFuture<Boolean> setLoginData(String username, LoginData login, byte[] auth, boolean forceLocal) {
        return setLoginData(directUrlPrefix, direct, username, login, auth, forceLocal);
    }

    @Override
    public CompletableFuture<Boolean> setLoginData(Multihash targetServerId, LoginData login, byte[] auth) {
        return setLoginData(getProxyUrlPrefix(targetServerId), p2p, login.username, login, auth, false);
    }

    private CompletableFuture<Boolean> setLoginData(String urlPrefix,
                                                    HttpPoster poster,
                                                    String username,
                                                    LoginData login,
                                                    byte[] auth,
                                                    boolean forceLocal) {
        return AuthTransport.sendWithBody(poster, urlPrefix + Constants.LOGIN_URL + "setLogin?username=" + username
                + "&local=" + forceLocal, "auth", auth, login.serialize(), true).thenApply(res -> {
            DataInputStream din = new DataInputStream(new ByteArrayInputStream(res));
            try {
                return din.readBoolean();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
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
        // a token passed in explicitly is one we are forwarding for somebody else's device
        Optional<String> token = deviceToken.isPresent() ? deviceToken : deviceTokens.flatMap(t -> t.get(username));
        return getLoginData(directUrlPrefix, direct, username, authorisedReader, auth, mfa, token, forceProxy)
                .thenApply(res -> {
                    if (deviceToken.isEmpty())
                        res.deviceToken.ifPresent(t -> deviceTokens.ifPresent(store -> store.set(username, t)));
                    return res;
                });
    }

    @Override
    public CompletableFuture<LoginResponse> getLoginData(Multihash targetServerId,
                                                        String username,
                                                        PublicSigningKey authorisedReader,
                                                        byte[] auth,
                                                        Optional<MultiFactorAuthResponse> mfa,
                                                        Optional<String> deviceToken) {
        // bounded, because whoever asked us has a mirror to fall back on and a finite patience
        return getLoginData(getProxyUrlPrefix(targetServerId), p2p, username, authorisedReader, auth, mfa, deviceToken, true,
                Constants.PROXIED_READ_TIMEOUT_MILLIS);
    }

    /** Tell the server which second factor types we know how to present, so that a newer server
     *  doesn't offer an older client a method it would fail to parse.
     */
    private static String supportedMfaTypes() {
        StringBuilder res = new StringBuilder();
        for (MultiFactorAuthMethod.Type type : MultiFactorAuthMethod.Type.values()) {
            if (res.length() > 0)
                res.append(",");
            res.append(type.value);
        }
        return res.toString();
    }

    private CompletableFuture<LoginResponse> getLoginData(String urlPrefix,
                                                          HttpPoster poster,
                                                          String username,
                                                          PublicSigningKey authorisedReader,
                                                          byte[] auth,
                                                          Optional<MultiFactorAuthResponse> mfa,
                                                          Optional<String> deviceToken,
                                                          boolean forceProxy) {
        return getLoginData(urlPrefix, poster, username, authorisedReader, auth, mfa, deviceToken, forceProxy,
                HttpPoster.DEFAULT_TIMEOUT_MILLIS);
    }

    private CompletableFuture<LoginResponse> getLoginData(String urlPrefix,
                                                          HttpPoster poster,
                                                          String username,
                                                          PublicSigningKey authorisedReader,
                                                          byte[] auth,
                                                          Optional<MultiFactorAuthResponse> mfa,
                                                          Optional<String> deviceToken,
                                                          boolean forceProxy,
                                                          int timeoutMillis) {
        return poster.postUnzip(urlPrefix + Constants.LOGIN_URL + "getLogin?username=" + username
                        + "&author=" + ArrayOps.bytesToHex(authorisedReader.serialize())
                        + "&auth=" + ArrayOps.bytesToHex(auth)
                        + "&proxy=" + forceProxy
                        + "&mfaTypes=" + supportedMfaTypes()
                        + mfa.map(mfaCode -> "&mfa=" + ArrayOps.bytesToHex(mfaCode.serialize())).orElse("")
                        + deviceToken.map(t -> "&device=" + t).orElse(""),
                        new byte[0], timeoutMillis)
                .thenApply(res -> LoginResponse.fromCbor(CborObject.fromByteArray(res)));
    }

    @Override
    public CompletableFuture<List<MultiFactorAuthMethod>> getSecondAuthMethods(String username, byte[] auth) {
        return getSecondAuthMethods(directUrlPrefix, direct, username, auth);
    }

    @Override
    public CompletableFuture<List<MultiFactorAuthMethod>> getSecondAuthMethods(Multihash targetServerId, String username, byte[] auth) {
        return getSecondAuthMethods(getProxyUrlPrefix(targetServerId), p2p, username, auth);
    }

    private CompletableFuture<List<MultiFactorAuthMethod>> getSecondAuthMethods(String urlPrefix,
                                                                                HttpPoster poster,
                                                                                String username,
                                                                                byte[] auth) {
        return AuthTransport.send(poster, urlPrefix + Constants.LOGIN_URL + "listMfa?username=" + username, "auth", auth)
                .thenApply(res -> ((CborObject.CborList)CborObject.fromByteArray(res)).map(MultiFactorAuthMethod::fromCbor));
    }

    @Override
    public CompletableFuture<TotpKey> addTotpFactor(String username, byte[] auth) {
        return addTotpFactor(directUrlPrefix, direct, username, auth);
    }

    @Override
    public CompletableFuture<TotpKey> addTotpFactor(Multihash targetServerId, String username, byte[] auth) {
        return addTotpFactor(getProxyUrlPrefix(targetServerId), p2p, username, auth);
    }

    private CompletableFuture<TotpKey> addTotpFactor(String urlPrefix, HttpPoster poster, String username, byte[] auth) {
        return AuthTransport.send(poster, urlPrefix + Constants.LOGIN_URL + "addTotp?username=" + username, "auth", auth)
                .thenApply(res -> TotpKey.fromString(new String(res)));
    }

    @Override
    public CompletableFuture<TotpKey> addMountFactor(String username, String name, byte[] auth) {
        return addMountFactor(directUrlPrefix, direct, username, name, auth);
    }

    @Override
    public CompletableFuture<TotpKey> addMountFactor(Multihash targetServerId, String username, String name, byte[] auth) {
        return addMountFactor(getProxyUrlPrefix(targetServerId), p2p, username, name, auth);
    }

    private CompletableFuture<TotpKey> addMountFactor(String urlPrefix, HttpPoster poster, String username, String name, byte[] auth) {
        return AuthTransport.send(poster, urlPrefix + Constants.LOGIN_URL + "addMount?username=" + username
                        + "&name=" + encode(name), "auth", auth) // mount names have spaces in them
                .thenApply(res -> TotpKey.fromString(new String(res)));
    }

    @Override
    public CompletableFuture<Boolean> enableMountFactor(String username, byte[] credentialId, String code, byte[] auth) {
        return enableMountFactor(directUrlPrefix, direct, username, credentialId, code, auth);
    }

    @Override
    public CompletableFuture<Boolean> enableMountFactor(Multihash targetServerId, String username, byte[] credentialId, String code, byte[] auth) {
        return enableMountFactor(getProxyUrlPrefix(targetServerId), p2p, username, credentialId, code, auth);
    }

    private CompletableFuture<Boolean> enableMountFactor(String urlPrefix,
                                                         HttpPoster poster,
                                                         String username,
                                                         byte[] credentialId,
                                                         String code,
                                                         byte[] auth) {
        return AuthTransport.send(poster, urlPrefix + Constants.LOGIN_URL + "enableMount?username=" + username
                        + "&credid=" + ArrayOps.bytesToHex(credentialId)
                        + "&code=" + code, "auth", auth)
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value);
    }

    @Override
    public CompletableFuture<BackupCodes> generateBackupCodes(String username, byte[] auth) {
        return generateBackupCodes(directUrlPrefix, direct, username, auth);
    }

    @Override
    public CompletableFuture<BackupCodes> generateBackupCodes(Multihash targetServerId, String username, byte[] auth) {
        return generateBackupCodes(getProxyUrlPrefix(targetServerId), p2p, username, auth);
    }

    private CompletableFuture<BackupCodes> generateBackupCodes(String urlPrefix, HttpPoster poster, String username, byte[] auth) {
        return AuthTransport.send(poster, urlPrefix + Constants.LOGIN_URL + "genBackupCodes?username=" + username, "auth", auth)
                .thenApply(res -> BackupCodes.fromCbor(CborObject.fromByteArray(res)));
    }

    @Override
    public CompletableFuture<byte[]> registerSecurityKeyStart(String username, byte[] auth) {
        return registerSecurityKeyStart(directUrlPrefix, direct, username, auth);
    }

    @Override
    public CompletableFuture<byte[]> registerSecurityKeyStart(Multihash targetServerId, String username, byte[] auth) {
        return registerSecurityKeyStart(getProxyUrlPrefix(targetServerId), p2p, username, auth);
    }

    private CompletableFuture<byte[]> registerSecurityKeyStart(String urlPrefix, HttpPoster poster, String username, byte[] auth) {
        return AuthTransport.send(poster, urlPrefix + Constants.LOGIN_URL + "registerWebauthnStart?username=" + username, "auth", auth);
    }

    @Override
    public CompletableFuture<Boolean> registerSecurityKeyComplete(String username, String keyName, MultiFactorAuthResponse resp, byte[] auth) {
        return registerSecurityKeyComplete(directUrlPrefix, direct, username, keyName, resp, auth);
    }

    @Override
    public CompletableFuture<Boolean> registerSecurityKeyComplete(Multihash targetServerId, String username, String keyName, MultiFactorAuthResponse resp, byte[] auth) {
        return registerSecurityKeyComplete(getProxyUrlPrefix(targetServerId), p2p, username, keyName, resp, auth);
    }

    private CompletableFuture<Boolean> registerSecurityKeyComplete(String urlPrefix, HttpPoster poster, String username, String keyName, MultiFactorAuthResponse resp, byte[] auth) {
        return AuthTransport.sendWithBody(poster, urlPrefix + Constants.LOGIN_URL + "registerWebauthnComplete?username=" + username
                        + "&keyname=" + keyName, "auth", auth, resp.serialize(), true)
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value);
    }

    @Override
    public CompletableFuture<Boolean> enableTotpFactor(String username, byte[] credentialId, String code, byte[] auth) {
        return enableTotpFactor(directUrlPrefix, direct, username, credentialId, code, auth);
    }

    @Override
    public CompletableFuture<Boolean> enableTotpFactor(Multihash targetServerId, String username, byte[] credentialId, String code, byte[] auth) {
        return enableTotpFactor(getProxyUrlPrefix(targetServerId), p2p, username, credentialId, code, auth);
    }

    private CompletableFuture<Boolean> enableTotpFactor(String urlPrefix,
                                                        HttpPoster poster,
                                                        String username,
                                                        byte[] credentialId,
                                                        String code,
                                                        byte[] auth) {
        return AuthTransport.send(poster, urlPrefix + Constants.LOGIN_URL + "enableTotp?username=" + username
                        + "&credid=" + ArrayOps.bytesToHex(credentialId)
                        + "&code=" + code, "auth", auth)
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value);
    }

    @Override
    public CompletableFuture<Boolean> deleteSecondFactor(String username, byte[] credentialId, byte[] auth) {
        return deleteSecondFactor(directUrlPrefix, direct, username, credentialId, auth);
    }

    @Override
    public CompletableFuture<Boolean> deleteSecondFactor(Multihash targetServerId, String username, byte[] credentialId, byte[] auth) {
        return deleteSecondFactor(getProxyUrlPrefix(targetServerId), p2p, username, credentialId, auth);
    }

    private CompletableFuture<Boolean> deleteSecondFactor(String urlPrefix,
                                                          HttpPoster poster,
                                                          String username,
                                                          byte[] credentialId,
                                                          byte[] auth) {
        return AuthTransport.send(poster, urlPrefix + Constants.LOGIN_URL + "deleteMfa?username=" + username
                        + "&credid=" + ArrayOps.bytesToHex(credentialId), "auth", auth)
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value);
    }

    @Override
    public CompletableFuture<Boolean> registerAuthKey(String username, byte[] signedRegistration) {
        return registerAuthKey(directUrlPrefix, direct, username, signedRegistration);
    }

    @Override
    public CompletableFuture<Boolean> registerAuthKey(Multihash targetServerId, String username, byte[] signedRegistration) {
        return registerAuthKey(getProxyUrlPrefix(targetServerId), p2p, username, signedRegistration);
    }

    private CompletableFuture<Boolean> registerAuthKey(String urlPrefix, HttpPoster poster, String username, byte[] signedRegistration) {
        return poster.postUnzip(urlPrefix + Constants.LOGIN_URL + "registerAuthKey?username=" + username, signedRegistration)
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value);
    }

    @Override
    public CompletableFuture<Boolean> revokeAuthKey(String username, byte[] keyId, byte[] auth) {
        return revokeAuthKey(directUrlPrefix, direct, username, keyId, auth);
    }

    @Override
    public CompletableFuture<Boolean> revokeAuthKey(Multihash targetServerId, String username, byte[] keyId, byte[] auth) {
        return revokeAuthKey(getProxyUrlPrefix(targetServerId), p2p, username, keyId, auth);
    }

    private CompletableFuture<Boolean> revokeAuthKey(String urlPrefix, HttpPoster poster, String username, byte[] keyId, byte[] auth) {
        return poster.postUnzip(urlPrefix + Constants.LOGIN_URL + "revokeAuthKey?username=" + username
                        + "&keyid=" + ArrayOps.bytesToHex(keyId), auth)
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value);
    }

    @Override
    public CompletableFuture<Boolean> revokeAuthKeys(String username, byte[] signedRequest) {
        return revokeAuthKeys(directUrlPrefix, direct, username, signedRequest);
    }

    @Override
    public CompletableFuture<Boolean> revokeAuthKeys(Multihash targetServerId, String username, byte[] signedRequest) {
        return revokeAuthKeys(getProxyUrlPrefix(targetServerId), p2p, username, signedRequest);
    }

    private CompletableFuture<Boolean> revokeAuthKeys(String urlPrefix, HttpPoster poster, String username, byte[] signedRequest) {
        return poster.postUnzip(urlPrefix + Constants.LOGIN_URL + "revokeAuthKeys?username=" + username, signedRequest)
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value);
    }
}
