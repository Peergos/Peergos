package peergos.shared.storage.controller;

import peergos.shared.cbor.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

public class HttpInstanceAdmin implements InstanceAdmin {
    public static final String VERSION = "version";
    public static final String PENDING = "pending";
    public static final String APPROVE = "approve";
    public static final String REJECT = "reject";
    public static final String SIGNUPS = "signups";
    public static final String WAIT_LIST = "waitlist";
    public static final String TOKENS = "tokens";
    public static final String IS_ADMIN = "isadmin";
    public static final String LIST_TOKENS = "listtokens";
    public static final String REVOKE_TOKEN = "revoketoken";

    private final HttpPoster poster;

    public HttpInstanceAdmin(HttpPoster poster) {
        this.poster = poster;
    }

    @Override
    public CompletableFuture<VersionInfo> getVersionInfo() {
        return poster.get(Constants.ADMIN_URL + VERSION)
                .thenApply(raw -> VersionInfo.fromCbor(CborObject.fromByteArray(raw)));
    }

    @Override
    public CompletableFuture<List<SpaceUsage.LabelledSignedSpaceRequest>> getPendingSpaceRequests(
            PublicKeyHash adminIdentity,
            Multihash instanceIdentity,
            byte[] signedTime) {
        return AuthTransport.send(poster, Constants.ADMIN_URL + PENDING
                + "?admin=" + encode(adminIdentity.toString())
                + "&instance=" + encode(instanceIdentity.toString()), "auth", signedTime)
                .thenApply(raw -> ((CborObject.CborList)CborObject.fromByteArray(raw))
                        .map(QuotaControl.LabelledSignedSpaceRequest::fromCbor));
    }

    @Override
    public CompletableFuture<Boolean> approveSpaceRequest(PublicKeyHash adminIdentity, Multihash instanceIdentity, byte[] signedRequest) {
        return AuthTransport.send(poster, Constants.ADMIN_URL + APPROVE
                + "?admin=" + encode(adminIdentity.toString())
                + "&instance=" + encode(instanceIdentity.toString()), "req", signedRequest)
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value);
    }

    @Override
    public CompletableFuture<Boolean> rejectSpaceRequest(PublicKeyHash adminIdentity, Multihash instanceIdentity, byte[] signedRejection) {
        return AuthTransport.send(poster, Constants.ADMIN_URL + REJECT
                + "?admin=" + encode(adminIdentity.toString())
                + "&instance=" + encode(instanceIdentity.toString()), "req", signedRejection)
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value);
    }

    @Override
    public CompletableFuture<Boolean> isAdmin(PublicKeyHash identity, byte[] signedRequest) {
        return AuthTransport.send(poster, Constants.ADMIN_URL + IS_ADMIN
                + "?admin=" + encode(identity.toString()), "auth", signedRequest)
                .thenApply(raw -> ((CborObject.CborBoolean)CborObject.fromByteArray(raw)).value);
    }

    @Override
    public CompletableFuture<List<String>> listSignupTokens(PublicKeyHash adminIdentity, byte[] signedRequest) {
        return AuthTransport.send(poster, Constants.ADMIN_URL + LIST_TOKENS
                + "?admin=" + encode(adminIdentity.toString()), "auth", signedRequest)
                .thenApply(raw -> ((CborObject.CborList)CborObject.fromByteArray(raw))
                        .map(c -> ((CborObject.CborString) c).value));
    }

    @Override
    public CompletableFuture<Boolean> revokeSignupToken(PublicKeyHash adminIdentity, String token, byte[] signedRequest) {
        return AuthTransport.send(poster, Constants.ADMIN_URL + REVOKE_TOKEN
                + "?admin=" + encode(adminIdentity.toString())
                + "&token=" + encode(token), "auth", signedRequest)
                .thenApply(raw -> ((CborObject.CborBoolean)CborObject.fromByteArray(raw)).value);
    }

    @Override
    public CompletableFuture<List<String>> createSignupTokens(PublicKeyHash adminIdentity,
                                                              Multihash instanceIdentity,
                                                              byte[] signedRequest,
                                                              int count) {
        return AuthTransport.send(poster, Constants.ADMIN_URL + TOKENS
                + "?admin=" + encode(adminIdentity.toString())
                + "&instance=" + encode(instanceIdentity.toString())
                + "&count=" + count, "auth", signedRequest)
                .thenApply(raw -> ((CborObject.CborList)CborObject.fromByteArray(raw))
                        .map(c -> ((CborObject.CborString) c).value));
    }

    @Override
    public CompletableFuture<AllowedSignups> acceptingSignups() {
        return poster.get(Constants.ADMIN_URL + SIGNUPS)
                .thenApply(res -> AllowedSignups.fromCbor(CborObject.fromByteArray(res)));
    }

    @Override
    public CompletableFuture<Boolean> addToWaitList(String email) {
        return poster.get(Constants.ADMIN_URL + WAIT_LIST + "?email=" + email)
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value);
    }

    private static String encode(String component) {
        try {
            return URLEncoder.encode(component, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new RuntimeException(e);
        }
    }
}
