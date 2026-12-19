package peergos.server.storage.admin;

import peergos.shared.cbor.*;
import peergos.shared.corenode.CoreNode;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.crypto.random.*;
import peergos.shared.io.ipfs.Multihash;
import peergos.server.util.*;
import peergos.shared.storage.*;
import peergos.shared.storage.controller.*;
import peergos.shared.util.*;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

/** The api for administrators approving pending space requests
 *
 */
public interface QuotaAdmin extends QuotaControl {

    AllowedSignups acceptingSignups();

    boolean allowSignupOrUpdate(String username, String token);

    /** A paid signup passes the key that reserved the username, which the quota store binds to it, as until the
     *  signup is in the pki that's the only way to tell who started it.
     */
    PaymentProperties createPaidUser(String username, Optional<PublicKeyHash> signupOwner);

    void removeDesiredQuota(String username);

    boolean addToken(String token);

    boolean consumeToken(String username, String token);

    /** The signup tokens not yet used. */
    List<String> listTokens();

    /** Withdraws an unused signup token, without giving anyone quota for it. */
    boolean removeToken(String token);

    default void setPki(CoreNode core) {}

    /** How to check the time-limited auth of quota and payment property reads, where they are checked here */
    default void setTimeLimitedAuth(TimeLimitedAuth auth) {}

    default String generateToken(SafeRandom rnd) {
        String token = ArrayOps.bytesToHex(rnd.randomBytes(32));
        addToken(token);
        return token;
    }

    /** The username comes from our usage store, as a remote quota admin's pki lookup can't be relied
     *  on to know a user who signed up moments ago on another server.
     */
    default CompletableFuture<PaymentProperties> getPaymentProperties(String username,
                                                                      PublicKeyHash owner,
                                                                      boolean newClientSecret,
                                                                      byte[] signedTime) {
        return getPaymentProperties(owner, newClientSecret, signedTime);
    }

    default CompletableFuture<Long> getQuota(String username, PublicKeyHash owner, byte[] signedTime) {
        return getQuota(owner, signedTime);
    }

    /** The username must be the one owner is known as here: the request is signed by owner but names its own
     *  username, so only a check against it stops a user requesting quota for someone else.
     *
     *  @param pendingSignup when owner is only claimed, for a paid signup not yet in the pki, so must be the key that
     *                       started it rather than one checked against the pki
     */
    CompletableFuture<PaymentProperties> requestQuota(String username,
                                                      PublicKeyHash owner,
                                                      byte[] signedRequest,
                                                      long usage,
                                                      boolean pendingSignup);

    @Override
    default CompletableFuture<PaymentProperties> requestQuota(PublicKeyHash owner, byte[] signedRequest, long usage) {
        throw new IllegalStateException("A space request must be checked against the username of its owner");
    }

    long getQuota(String username);

    /** For a caller that has checked the request is from username */
    PaymentProperties getPaymentProperties(String username, boolean newClientSecret);

    void removeQuota(String username);

    boolean hadQuota(String username, LocalDateTime time);

    List<String> getLocalUsernames();

    List<SpaceUsage.LabelledSignedSpaceRequest> getSpaceRequests();

    void approveSpaceRequest(PublicKeyHash adminIdentity, Multihash instanceIdentity, byte[] signedRequest);

    void rejectSpaceRequest(PublicKeyHash adminIdentity, Multihash instanceIdentity, byte[] signedRejection);

    void removeSpaceRequest(String username, byte[] unsigned);

    static QuotaControl.SpaceRequest parseQuotaRequest(PublicKeyHash owner, byte[] signedRequest, ContentAddressedStorage dht) {
        // check request is valid
        Optional<PublicSigningKey> ownerOpt = dht.getSigningKey(owner, owner).join();
        if (!ownerOpt.isPresent())
            throw new IllegalStateException("Couldn't retrieve owner key!");
        byte[] raw = ownerOpt.get().unsignMessage(signedRequest, SigningDomain.SPACE_REQUEST).join();
        CborObject cbor = CborObject.fromByteArray(raw);
        QuotaControl.SpaceRequest req = QuotaControl.SpaceRequest.fromCbor(cbor);
        long now = System.currentTimeMillis();
        if (req.utcMillis < now - 300_000)
            throw new IllegalStateException("Stale auth time in space request! " + req.utcMillis + " !< " + now + " - 30000");
        if (req.utcMillis > now + 300_000)
            throw new IllegalStateException("Space request time is in the future! " + req.utcMillis);
        return req;
    }

    static QuotaControl.SpaceRequest parseQuotaRequest(String username, PublicKeyHash owner, byte[] signedRequest, ContentAddressedStorage dht) {
        QuotaControl.SpaceRequest req = parseQuotaRequest(owner, signedRequest, dht);
        if (! req.username.equals(username))
            throw new IllegalStateException("Space request for " + req.username + " signed by " + username);
        return req;
    }
}
