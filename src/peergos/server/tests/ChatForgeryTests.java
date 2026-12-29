package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.messaging.*;
import peergos.shared.messaging.messages.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

import static peergos.shared.messaging.messages.ApplicationMessage.text;

public class ChatForgeryTests {
    private static final Crypto crypto = Main.initCrypto();
    private static final ContentAddressedStorage ipfs = new RAMStorage(crypto.hasher);
    private static final String UID = "chat-uid";

    private final MapPki pki = new MapPki();
    private final List<SigningPrivateKeyAndPublicHash> ids = IntStream.range(0, 3)
            .mapToObj(i -> newKey())
            .collect(Collectors.toList());
    private final List<String> names = Arrays.asList("alice", "bob", "mallory");
    private final List<Store> stores = IntStream.range(0, 3).mapToObj(i -> new Store()).collect(Collectors.toList());
    private final Chat[] chats;

    public ChatForgeryTests() {
        for (int i = 0; i < 3; i++)
            pki.register(names.get(i), ids.get(i));
        List<Chat> initial = Chat.createNew(UID, names, ids.stream().map(k -> k.publicKeyHash).collect(Collectors.toList()));
        chats = initial.toArray(new Chat[0]);
        send(0, new SetGroupState(GroupProperty.ADMINS_STATE_KEY, "alice"));
        merge(1, 0);
        merge(2, 0);
    }

    private static SigningPrivateKeyAndPublicHash newKey() {
        SigningKeyPair p = SigningKeyPair.random(crypto.random, crypto.signer);
        return new SigningPrivateKeyAndPublicHash(ContentAddressedStorage.hashKey(p.publicSigningKey), p.secretSigningKey);
    }

    private void send(int i, Message m) {
        ChatUpdate u = chats[i].sendMessage(m, ids.get(i), ids.get(i), stores.get(i), ipfs, crypto).join();
        stores.get(i).messages.addAll(u.newMessages);
        chats[i] = u.state;
    }

    private void merge(int into, int from) {
        ChatUpdate u = chats[into].merge(UID, chats[from].host, ids.get(into), stores.get(from), pki, ipfs, crypto).join();
        stores.get(into).messages.addAll(u.newMessages);
        chats[into] = u.state;
    }

    /** mallory appends a message to their own log without going through the normal checks */
    private void append(MessageEnvelope msg, byte[] signature) {
        stores.get(2).messages.add(new SignedMessage(signature, msg));
    }

    private void appendSigned(MessageEnvelope msg) {
        append(msg, ids.get(2).secret.signatureOnly(msg.serialize(), SigningDomain.CHAT).join());
    }

    private MessageEnvelope envelope(Id author, TreeClock time, Message body) {
        return new MessageEnvelope(author, time, LocalDateTime.now(ZoneOffset.UTC), Collections.emptyList(), body);
    }

    private boolean aliceSees(String text) {
        return stores.get(0).messages.stream().anyMatch(s -> s.msg.payload.toString().equals(text));
    }

    @Test
    public void invalidSignature() {
        Id bob = chats[1].host;
        append(envelope(bob, chats[2].current.increment(bob), text("forged")), crypto.random.randomBytes(20_000));
        append(envelope(bob, chats[2].current.increment(bob), text("forged2")), crypto.random.randomBytes(64));
        merge(0, 2);
        Assert.assertFalse(aliceSees("forged"));
        Assert.assertFalse(aliceSees("forged2"));

        // later messages still merge
        send(2, text("hi"));
        merge(0, 2);
        Assert.assertTrue(aliceSees("hi"));
        send(1, text("real"));
        merge(0, 1);
        Assert.assertTrue(aliceSees("real"));
    }

    @Test
    public void signatureOfAnotherMember() {
        Id bob = chats[1].host;
        appendSigned(envelope(bob, chats[2].current.increment(bob), text("forged")));
        merge(0, 2);
        Assert.assertFalse(aliceSees("forged"));
    }

    @Test
    public void invitingYourselfUnderAnotherName() {
        SigningPrivateKeyAndPublicHash stranger = newKey();
        Id mallory = chats[2].host;
        Id newId = mallory.fork(0);
        TreeClock t = chats[2].current.withMember(newId).increment(mallory);
        appendSigned(envelope(mallory, t, new Invite("alice", stranger.publicKeyHash, newId)));
        merge(0, 2);
        Assert.assertNull(chats[0].getMember(newId));
        Assert.assertEquals(3, chats[0].members.size());
    }

    @Test
    public void validInvite() {
        SigningPrivateKeyAndPublicHash carol = newKey();
        pki.register("carol", carol);
        ChatUpdate u = chats[2].inviteMember("carol", carol.publicKeyHash, ids.get(2), ids.get(2), stores.get(2), ipfs, crypto).join();
        stores.get(2).messages.addAll(u.newMessages);
        chats[2] = u.state;
        merge(0, 2);
        Assert.assertEquals("carol", chats[0].getMember(chats[2].host.fork(0)).username);
    }

    @Test
    public void inviteWithEarlierIdentity() {
        SigningPrivateKeyAndPublicHash old = newKey();
        pki.register("carol", old);
        pki.register("carol", newKey());
        ChatUpdate u = chats[2].inviteMember("carol", old.publicKeyHash, ids.get(2), ids.get(2), stores.get(2), ipfs, crypto).join();
        stores.get(2).messages.addAll(u.newMessages);
        chats[2] = u.state;
        merge(0, 2);
        Assert.assertNotNull(chats[0].getMember(chats[2].host.fork(0)));
    }

    @Test
    public void inflatingAnothersClock() {
        Id bob = chats[1].host;
        Id mallory = chats[2].host;
        TreeMap<Id, Long> time = new TreeMap<>(chats[2].current.increment(mallory).time);
        time.put(bob, time.get(bob) + 1000);
        appendSigned(envelope(mallory, new TreeClock(time), text("inflated")));
        merge(0, 2);
        Assert.assertTrue(aliceSees("inflated"));

        send(1, text("real"));
        merge(0, 1);
        Assert.assertTrue(aliceSees("real"));
    }

    @Test
    public void messagesThatCannotBeShown() {
        Id mallory = chats[2].host;
        appendSigned(envelope(mallory, chats[2].current.increment(mallory), new ApplicationMessage(Collections.emptyList())));
        int before = stores.get(0).messages.size();
        merge(0, 2);
        Assert.assertEquals(before, stores.get(0).messages.size());
    }

    @Test
    public void membersOfJoinedState() {
        Assert.assertTrue(chats[0].hasValidMembers(pki).join());
        pki.clear("bob");
        pki.register("bob", newKey());
        Assert.assertFalse(chats[0].hasValidMembers(pki).join());
    }

    private static class Store implements MessageStore {
        final List<SignedMessage> messages = new ArrayList<>();

        @Override
        public CompletableFuture<List<SignedMessage>> getMessagesFrom(long index) {
            return Futures.of(new ArrayList<>(messages.subList((int) index, messages.size())));
        }

        @Override
        public CompletableFuture<List<SignedMessage>> getMessages(long fromIndex, long toIndex) {
            return Futures.of(new ArrayList<>(messages.subList((int) fromIndex, (int) toIndex)));
        }

        @Override
        public CompletableFuture<Snapshot> addMessages(Snapshot initialVersion, Committer committer, long msgIndex, List<SignedMessage> msgs) {
            throw new IllegalStateException();
        }

        @Override
        public CompletableFuture<Snapshot> revokeAccess(Set<String> usernames, Snapshot initialVersion, Committer committer) {
            return Futures.of(new Snapshot(Collections.emptyMap()));
        }
    }
}
