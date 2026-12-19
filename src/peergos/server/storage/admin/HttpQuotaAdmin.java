package peergos.server.storage.admin;

import peergos.shared.cbor.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.Multihash;
import peergos.shared.storage.*;
import peergos.shared.storage.controller.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

public class HttpQuotaAdmin implements QuotaAdmin {
    public static final String QUOTA_URL = "quota-admin/";

    public static final String SIGNUPS = "signups";
    public static final String USERNAMES = "usernames";
    public static final String ALLOWED = "allowed";
    public static final String CREATE_PAID = "create-paid";
    public static final String REMOVE_DESIRED = "remove-desired-quota";
    public static final String TOKEN_ADD = "token-add";
    public static final String TOKEN_REMOVE = "token-remove";
    public static final String TOKEN_LIST = "token-list";
    public static final String TOKEN_DELETE = "token-delete";
    public static final String QUOTA_PRIVATE = "quota-by-name";
    public static final String QUOTA_PRIVATE_REMOVE = "quota-remove";
    public static final String QUOTA_PRIVATE_TIME = "quota-by-name-time";
    public static final String PAYMENT_PROPERTIES = "payment-properties";
    public static final String PAYMENT_PROPERTIES_PRIVATE = "payment-properties-by-name";
    public static final String QUOTA_PUBLIC = "quota";
    public static final String REQUEST_QUOTA = "request";

    private final HttpPoster poster;

    public HttpQuotaAdmin(HttpPoster poster) {
        this.poster = poster;
    }

    /** Every free-form value is encoded, so none can add parameters of its own, e.g. a signup token of
     *  "x&username=<an existing user>"
     */
    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Override
    public AllowedSignups acceptingSignups() {
        return poster.get(QUOTA_URL + SIGNUPS)
                .thenApply(res -> AllowedSignups.fromCbor(CborObject.fromByteArray(res))).join();
    }

    @Override
    public boolean allowSignupOrUpdate(String username, String token) {
        return poster.get(QUOTA_URL + ALLOWED + "?username=" + enc(username) + "&token=" + enc(token))
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value).join();
    }

    @Override
    public PaymentProperties createPaidUser(String username, Optional<PublicKeyHash> signupOwner) {
        return poster.get(QUOTA_URL + CREATE_PAID + "?username=" + enc(username)
                        + signupOwner.map(owner -> "&owner=" + owner).orElse(""))
                .thenApply(res -> PaymentProperties.fromCbor(CborObject.fromByteArray(res))).join();
    }

    @Override
    public void removeDesiredQuota(String username) {
        poster.get(QUOTA_URL + REMOVE_DESIRED + "?username=" + enc(username)).join();
    }

    @Override
    public long getQuota(String username) {
        return poster.get(QUOTA_URL + QUOTA_PRIVATE + "?username=" + enc(username))
                .thenApply(res -> ((CborObject.CborLong)CborObject.fromByteArray(res)).value).join();
    }

    @Override
    public PaymentProperties getPaymentProperties(String username, boolean newClientSecret) {
        return poster.get(QUOTA_URL + PAYMENT_PROPERTIES_PRIVATE + "?username=" + enc(username)
                        + "&new-client-secret=" + newClientSecret)
                .thenApply(res -> PaymentProperties.fromCbor(CborObject.fromByteArray(res))).join();
    }

    @Override
    public void removeQuota(String username) {
        poster.get(QUOTA_URL + QUOTA_PRIVATE_REMOVE + "?username=" + enc(username)).join();
    }

    @Override
    public boolean hadQuota(String username, LocalDateTime time) {
        return poster.get(QUOTA_URL + QUOTA_PRIVATE_TIME + "?username=" + enc(username) + "&time=" + enc(time.toString()))
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value).join();
    }

    @Override
    public boolean addToken(String token) {
        return poster.get(QUOTA_URL + TOKEN_ADD + "?token=" + enc(token))
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value).join();
    }

    @Override
    public boolean consumeToken(String username, String token) {
        return poster.get(QUOTA_URL + TOKEN_REMOVE + "?username=" + enc(username) + "&token=" + enc(token))
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value).join();
    }

    /** The unused tokens, for an admin to see. A quota service without this call fails it, and the
     *  admin panel then says to copy new invites straight away. */
    @Override
    public List<String> listTokens() {
        return poster.get(QUOTA_URL + TOKEN_LIST)
                .thenApply(res -> ((CborObject.CborList)CborObject.fromByteArray(res)).value
                        .stream()
                        .map(x -> ((CborObject.CborString)x).value)
                        .collect(Collectors.toList()))
                .join();
    }

    /** Withdraws an unused token. Unlike consumeToken, no one is given quota for it. */
    @Override
    public boolean removeToken(String token) {
        return poster.get(QUOTA_URL + TOKEN_DELETE + "?token=" + enc(token))
                .thenApply(res -> ((CborObject.CborBoolean)CborObject.fromByteArray(res)).value).join();
    }

    @Override
    public List<String> getLocalUsernames() {
        return poster.get(QUOTA_URL + USERNAMES)
                .thenApply(res -> ((CborObject.CborList)CborObject.fromByteArray(res)).value
                        .stream()
                        .map(x -> ((CborObject.CborString)x).value)
                        .collect(Collectors.toList()))
                .join();
    }

    @Override
    public CompletableFuture<PaymentProperties> getPaymentProperties(PublicKeyHash owner, boolean newClientSecret, byte[] signedTime) {
        return AuthTransport.send(poster, QUOTA_URL + PAYMENT_PROPERTIES + "?owner="+owner
                + "&new-client-secret=" + newClientSecret, "auth", signedTime)
                .thenApply(res -> PaymentProperties.fromCbor(CborObject.fromByteArray(res)));
    }

    @Override
    public CompletableFuture<PaymentProperties> getPaymentProperties(String username, PublicKeyHash owner, boolean newClientSecret, byte[] signedTime) {
        return AuthTransport.send(poster, QUOTA_URL + PAYMENT_PROPERTIES + "?owner="+owner
                        + "&username=" + enc(username)
                        + "&new-client-secret=" + newClientSecret, "auth", signedTime)
                .thenApply(res -> PaymentProperties.fromCbor(CborObject.fromByteArray(res)));
    }

    @Override
    public CompletableFuture<Long> getQuota(PublicKeyHash owner, byte[] signedTime) {
        return AuthTransport.send(poster, QUOTA_URL + QUOTA_PUBLIC + "?owner="+owner, "auth", signedTime)
                .thenApply(res -> ((CborObject.CborLong)CborObject.fromByteArray(res)).value);
    }

    @Override
    public CompletableFuture<Long> getQuota(String username, PublicKeyHash owner, byte[] signedTime) {
        return AuthTransport.send(poster, QUOTA_URL + QUOTA_PUBLIC + "?owner="+owner + "&username=" + enc(username), "auth", signedTime)
                .thenApply(res -> ((CborObject.CborLong)CborObject.fromByteArray(res)).value);
    }

    @Override
    public CompletableFuture<PaymentProperties> requestQuota(String username,
                                                             PublicKeyHash owner,
                                                             byte[] signedRequest,
                                                             long usage,
                                                             boolean pendingSignup) {
        return AuthTransport.send(poster, QUOTA_URL + REQUEST_QUOTA + "?owner="+owner
                        + "&username=" + enc(username) + "&usage=" + usage
                        + (pendingSignup ? "&signup=true" : ""), "req", signedRequest)
                .thenApply(res -> PaymentProperties.fromCbor(CborObject.fromByteArray(res)));
    }

   @Override
    public List<LabelledSignedSpaceRequest> getSpaceRequests() {
        return Collections.emptyList();
    }

    @Override
    public void approveSpaceRequest(PublicKeyHash adminIdentity, Multihash instanceIdentity, byte[] signedRequest) {}

    @Override
    public void rejectSpaceRequest(PublicKeyHash adminIdentity, Multihash instanceIdentity, byte[] signedRejection) {}

    @Override
    public void removeSpaceRequest(String username, byte[] unsigned) {}
}
