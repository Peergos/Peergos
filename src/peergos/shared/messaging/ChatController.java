package peergos.shared.messaging;

import jsinterop.annotations.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.display.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.messaging.messages.*;
import peergos.shared.storage.auth.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.logging.*;
import java.util.stream.*;

public class ChatController {
    public static final String SHARED_CHAT_STATE = "peergos-chat-state.cbor";
    private static final Logger LOG = Logger.getLogger(ChatController.class.getName());
    public static final String SHARED_MSG_LOG = "peergos-chat-messages.cborstream";
    public static final String SHARED_MSG_LOG_INDEX = "peergos-chat-messages.index.bin";
    public static final String PRIVATE_CHAT_STATE = "private-chat-state.cbor";

    public final String chatUuid;
    public final MessageStore store;
    public final PrivateChatState privateChatState;
    private final Chat state;
    private final FileWrapper root; // includes the version that the state above was derived from
    private final LRUCache<MessageRef, MessageEnvelope> cache;
    private final Hasher hasher;
    private final UserContext context;

    public ChatController(String chatUuid,
                          Chat state,
                          MessageStore store,
                          PrivateChatState privateChatState,
                          FileWrapper root,
                          LRUCache<MessageRef, MessageEnvelope> cache,
                          UserContext context) {
        this.chatUuid = chatUuid;
        this.state = state;
        this.store = store;
        this.privateChatState = privateChatState;
        this.root = root;
        this.cache = cache;
        this.hasher = context.crypto.hasher;
        this.context = context;
    }

    public Member host() {
        return state.host();
    }

    public Member getMember(String username) {
        return state.getMember(username);
    }

    @JsMethod
    public String getUsername(Id author) {
        Member member = state.getMember(author); // null if only a removal from before #1702 names it
        return member == null ? "" : member.username;
    }

    @JsMethod
    public Set<String> getMemberNames() {
        return state.members.values().stream()
                .filter(m -> !m.removed)
                .filter(m -> ! privateChatState.deletedMembers.contains(m.username))
                .map(m -> m.username)
                .collect(Collectors.toSet());
    }

    @JsMethod
    public Set<String> getPendingMemberNames() {
        return state.members.values().stream()
                .filter(m -> !m.removed)
                .filter(m -> m.chatIdentity.isEmpty())
                .map(m -> m.username)
                .collect(Collectors.toSet());
    }

    public ChatController with(PrivateChatState priv) {
        return new ChatController(chatUuid, state, store, priv, root, cache, context);
    }

    @JsMethod
    public Set<String> deletedMemberNames() {
        return privateChatState.deletedMembers;
    }

    @JsMethod
    public List<MessageEnvelope> getRecent() {
        return state.getRecent();
    }

    @JsMethod
    public CompletableFuture<MessageEnvelope> getMessageFromRef(MessageRef ref, int sourceIndex) {
        MessageEnvelope cached = cache.get(ref);
        if (cached != null)
            return Futures.of(cached);
        // Try 100 message prior to reference source first, then try previous chunks
        return store.getMessages(Math.max(0, sourceIndex - 100), sourceIndex)
                .thenCompose(allSigned -> Futures.findFirst(allSigned, s -> hashMessage(s.msg)
                        .thenApply(h -> h.equals(ref) ? Optional.of(s.msg) : Optional.empty())))
                .thenCompose(resOpt -> resOpt.map(Futures::of)
                        .orElseGet(() -> getMessageFromRef(ref, sourceIndex - 100)));
    }

    @JsMethod
    public CompletableFuture<MessageRef> generateHash(MessageEnvelope m) {
        byte[] raw = m.serialize();
        return hasher.bareHash(raw)
                .thenApply(MessageRef::new);
    }

    private CompletableFuture<MessageRef> hashMessage(MessageEnvelope m) {
        return generateHash(m)
                .thenApply(r -> {
                    cache.put(r, m);
                    return r;
                });
    }

    @JsMethod
    public CompletableFuture<List<MessageEnvelope>> getMessages(int from, int to) {
        return store.getMessages(from, to)
                .thenApply(signed -> signed.stream().map(s -> s.msg).collect(Collectors.toList()));
    }

    @JsMethod
    public CompletableFuture<ChatController> sendMessage(Message message) {
        return applyAndCommit((chat, ourStore) -> chat.sendMessage(message, privateChatState.chatIdentity, context.signer, ourStore,
                context.network.dhtClient, context.crypto), context.username);
    }

    @JsMethod
    public String getGroupProperty(String key) {
        return state.groupState.get(key).value;
    }

    @JsMethod
    public boolean hasGroupProperty(String key) {
        return state.groupState.containsKey(key);
    }

    @JsMethod
    public String getTitle() {
        return state.getTitle();
    }

    @JsMethod
    public Set<String> getAdmins() {
        return state.getAdmins();
    }

    @JsMethod
    public boolean isAdmin() {
        return state.getAdmins().contains(state.host().username);
    }

    private ChatController withState(Chat c) {
        return new ChatController(chatUuid, c, store, privateChatState, root, cache, context);
    }

    private ChatController withStore(MessageStore newStore) {
        return new ChatController(chatUuid, state, newStore, privateChatState, root, cache, context);
    }

    private ChatController withRoot(FileWrapper root) {
        return new ChatController(chatUuid, state, store, privateChatState, root, cache, context);
    }

    public CompletableFuture<ChatController> join(SigningPrivateKeyAndPublicHash identity) {
        return OwnerProof.build(identity, privateChatState.chatIdentity.publicKeyHash)
                .thenCompose(chatId -> applyAndCommit((chat, ourStore) -> chat.join(state.host(), chatId, privateChatState.chatIdPublic,
                        identity, ourStore, context.network.dhtClient, context.crypto), context.username));
    }

    @JsMethod
    public CompletableFuture<ChatController> addAdmin(String username) {
        Set<String> admins = new TreeSet<>(state.getAdmins());
        if (! admins.isEmpty() && ! admins.contains(state.host().username))
            throw new IllegalStateException("Only admins can modify the admin list!");
        admins.add(username);
        SetGroupState msg = new SetGroupState(GroupProperty.ADMINS_STATE_KEY, admins.stream().collect(Collectors.joining(",")));
        return sendMessage(msg);
    }

    @JsMethod
    public CompletableFuture<ChatController> removeAdmin(String username) {
        Set<String> admins = new TreeSet<>(state.getAdmins());
        if (! admins.contains(state.host().username))
            throw new IllegalStateException("Only admins can modify the admin list!");

        admins.remove(username);
        if (admins.isEmpty())
            throw new IllegalStateException("A chat must always have at least 1 admin");
        SetGroupState msg = new SetGroupState(GroupProperty.ADMINS_STATE_KEY, admins.stream().collect(Collectors.joining(",")));
        return sendMessage(msg);
    }

    public CompletableFuture<ChatController> invite(List<String> usernames,
                                                    List<PublicKeyHash> identities) {
        return applyAndCommit((chat, ourStore) -> chat.inviteMembers(usernames, identities, privateChatState.chatIdentity,
                context.signer, ourStore, context.network.dhtClient, context.crypto), context.username);
    }

    public CompletableFuture<ChatController> mergeMessages(String username,
                                                           MessageStore mirrorStore) {
        Member mirrorHost = state.getMember(username);
        return applyAndCommit((chat, ourStore) -> chat.merge(chatUuid, mirrorHost.id, context.signer, mirrorStore, context.network.coreNode, context.network.dhtClient, context.crypto), username);
    }

    private CompletableFuture<Snapshot> copyFile(FileWrapper dir, Path sourcePath, Multihash contentHash, String mirrorUsername, Snapshot v, Committer c) {
        // Try copying file from source first, and then fallback to mirror we are currently merging
        return Futures.asyncExceptionally(() -> context.getByPath(sourcePath.toString(), v),
                        t -> Futures.of(Optional.<FileWrapper>empty()))
                .thenCompose(source -> source.isPresent() ? Futures.of(source) :
                        context.getByPath(PathUtil.get(mirrorUsername).resolve(sourcePath.subpath(1, sourcePath.getNameCount())).toString(), v))
                .thenCompose(found -> {
                    // An attachment found in neither place is skipped: failing here reads as the member's whole
                    // mirror being gone, which removes them from the chat.
                    if (found.isEmpty()) {
                        LOG.warning("Not copying a chat attachment that is no longer there");
                        return Futures.of(v);
                    }
                    // Nor is a folder an attachment, and reading one fails this merge and every later one.
                    if (found.get().isDirectory()) {
                        LOG.warning("Not copying a folder named as a chat attachment");
                        return Futures.of(v);
                    }
                    FileWrapper f = found.get();
                    // A media file's name is unique, so one already there is this file, mirrored before or our own
                    // named back at us: skipped, or the merge would fail on it now and at every later merge of this chat.
                    return f.getInputStream(f.version.get(f.writer()), context.network, context.crypto, x -> {})
                            .thenCompose(r -> hasher.hashFromStream(r, f.getSize())
                                    .thenCompose(h -> r.reset().thenApply(r2 -> new Pair<>(r2, h))))
                            .thenCompose(p -> {
                                if (! p.right.equals(contentHash)) {
                                    LOG.warning("Not copying a chat attachment that doesn't match its hash");
                                    return Futures.of(v);
                                }
                                AsyncReader r = p.left;
                                return dir.uploadFileSection(v, c, f.getName(), r, false, 0, f.getSize(),
                                        Optional.empty(), true, false, false, context.network, context.crypto, () -> false, x -> {},
                                        context.crypto.random.randomBytes(RelativeCapability.MAP_KEY_LENGTH), Optional.empty(),
                                        Optional.of(Bat.random(context.crypto.random)), dir.mirrorBatId());
                            });
                });
    }

    private Path getChatMediaDir(ChatController current) {
        return PathUtil.get(Messenger.MESSAGING_BASE_DIR,
                current.chatUuid,
                "shared",
                "media");
    }

    /** Whether a path is a file in some member's media folder for this chat, which is where every attachment is
     *  uploaded. The copy is made with our own access, so any other path would copy one of our own files, or one
     *  shared with us, into the chat for its members to read. */
    static boolean isChatMedia(Path source, Path mediaDir) {
        if (source.getNameCount() != 1 + mediaDir.getNameCount() + 3) // year/month/file, or a file could take a folder's name
            return false;
        for (int i = 0; i < source.getNameCount(); i++) {
            String part = source.getName(i).toString();
            if (part.isEmpty() || part.equals(".") || part.equals(".."))
                return false;
        }
        return source.subpath(1, 1 + mediaDir.getNameCount()).equals(mediaDir);
    }

    private CompletableFuture<Snapshot> mirrorMedia(FileRef ref, ChatController chat, String currentMirrorUsername, Snapshot in, Committer committer) {
        if (currentMirrorUsername.equals(context.username))
            return Futures.of(in);
        Path mediaDir = getChatMediaDir(chat);
        Path sourcePath = PathUtil.get(ref.path);
        if (! isChatMedia(sourcePath, mediaDir)) {
            // skipped rather than failed, or one such message would stop every later merge of this chat
            LOG.warning("Not copying a chat attachment from outside the chat's media folders");
            return Futures.of(in);
        }
        Path chatRelativePath = sourcePath.subpath(1 + mediaDir.getNameCount(), sourcePath.getNameCount());
        Path ourCopy = mediaDir.resolve(chatRelativePath);
        Path parent = ourCopy.getParent();
        List<String> mediaFileParentPath = IntStream.range(0, parent.getNameCount())
                .mapToObj(i -> parent.getName(i).toString())
                .collect(Collectors.toList());
        return context.getByPath(context.username, in)
                .thenApply(Optional::get)
                .thenCompose(home -> home.getOrMkdirs(mediaFileParentPath, false, home.mirrorBatId(), context.network, context.crypto, in, committer))
                .thenCompose(dir -> copyFile(dir.right, sourcePath, ref.contentHash, currentMirrorUsername, dir.left, committer));
    }

    private CompletableFuture<Snapshot> overwriteState(FileWrapper root, Chat c, Snapshot v, Committer com) {
        byte[] raw = c.serialize();
        return root.getDescendentByPath("shared/"+ SHARED_CHAT_STATE, context.crypto.hasher, context.network)
                .thenCompose(file -> file.get().overwriteFile(AsyncReader.build(raw), raw.length, context.network, context.crypto, x -> {}, v, com));
    }

    /** The update works on the chat state and message log as they are in its snapshot, not this controller's
     *  copies, which another controller may since have outdated: appending at an old size overwrites messages. */
    private CompletableFuture<ChatController> applyAndCommit(BiFunction<Chat, MessageStore, CompletableFuture<ChatUpdate>> modifier,
                                                             String mirrorUsername) {
        NetworkAccess network = context.network;
        return network.synchronizer.applyComplexComputation(context.signer.publicKeyHash, root.signingPair(),
                (s, c) -> root.getUpdated(s, network)
                        .thenCompose(updated -> updated.getChild("shared", hasher, network)
                                .thenCompose(sharedDir -> getChatState(sharedDir.get(), network, context.crypto))
                                .thenCompose(chatState -> getChatMessageStore(updated, context)
                                        .thenCompose(ourStore -> modifier.apply(chatState, ourStore)
                                                .thenCompose(u -> commitUpdate(u, chatState, ourStore, mirrorUsername, s, c))))))
                .thenApply(res -> res.right);
    }

    private CompletableFuture<Pair<Snapshot, ChatController>> commitUpdate(ChatUpdate u,
                                                                           Chat current,
                                                                           MessageStore ourStore,
                                                                           String mirrorUsername,
                                                                           Snapshot in,
                                                                           Committer c) {
        if (u.isEmpty() && u.state.equals(state))
            return Futures.of(new Pair<>(in, this));
        // 1. rotate access control
        // 2. copy media
        // 3. commit any new private state
        // 4. append messages
        // 5. commit state file
        boolean noRemovals = u.toRevokeAccess.isEmpty();
        // if we joined again, whoever invited us now gets our copy too, as in cloneLocallyAndJoin
        Optional<String> inviter = u.priv.map(p -> u.state.getMember(u.state.host().id.parent())).filter(m -> ! m.removed).map(m -> m.username);
        return (noRemovals ? Futures.of(in) : store.revokeAccess(u.toRevokeAccess, in, c))
                .thenCompose(s -> Futures.reduceAll(u.mediaToCopy, s, (v, f) -> mirrorMedia(f, this, mirrorUsername, v, c),
                        (a, b) -> a.merge(b))
                        .thenCompose(s2 -> root.getUpdated(s2, context.network)
                                .thenCompose(base -> commitPrivateState(u.priv, base, context.network, context.crypto, s2, c)
                                        .thenCompose(s3 -> base.getUpdated(s3, context.network))))
                        .thenCompose(base -> (noRemovals ? Futures.of(ourStore) : getChatMessageStore(base, context))
                                .thenCompose(newStore -> newStore.addMessages(base.version, c, current.host().messagesMergedUpto, u.newMessages))
                                .thenCompose(s4 -> overwriteState(base, u.state, s4, c)))
                        .thenCompose(s5 -> inviter.isEmpty() ? Futures.of(s5) : context.getByPath("/" + context.username + "/shared/" + inviter.get(), s5)
                                .thenCompose(dir -> dir.isEmpty() ? Futures.of(s5) : // they don't follow us
                                        context.shareReadAccessWith(Messenger.getChatPath(context.username, chatUuid).resolve("shared"), Collections.singleton(inviter.get()), s5, c)))
                        .thenCompose(s5 -> root.getUpdated(s5, context.network)
                                .thenCompose(newRoot -> getChatMessageStore(newRoot, context)
                                        .thenApply(newStore -> new Pair<>(s5, withState(u.state).withRoot(newRoot).withStore(newStore)
                                                .with(u.priv.orElse(privateChatState)))))));
    }

    private static CompletableFuture<Snapshot> commitPrivateState(Optional<PrivateChatState> priv,
                                                                  FileWrapper chatRoot,
                                                                  NetworkAccess network,
                                                                  Crypto crypto,
                                                                  Snapshot in,
                                                                  Committer c) {
        if (priv.isEmpty())
            return Futures.of(in);

        byte[] rawPrivateChatState = priv.get().serialize();
        return chatRoot.uploadFileSection(in, c, ChatController.PRIVATE_CHAT_STATE,
                AsyncReader.build(rawPrivateChatState), false, 0, rawPrivateChatState.length,
                Optional.empty(), false, true, true, network, crypto, () -> false, x -> {},
                crypto.random.randomBytes(32), Optional.empty(), Optional.of(Bat.random(crypto.random)), chatRoot.mirrorBatId());
    }

    private static CompletableFuture<Pair<FileWrapper, FileWrapper>> getSharedLogAndIndex(FileWrapper chatRoot, Hasher hasher, NetworkAccess network) {
        return chatRoot.getDescendentByPath("shared/" + SHARED_MSG_LOG, hasher, network)
                .thenCompose(msgFile -> chatRoot.getDescendentByPath("shared/" + SHARED_MSG_LOG_INDEX, hasher, network)
                        .thenApply(index -> new Pair<>(msgFile.get(), index.get())));
    }

    public static CompletableFuture<MessageStore> getChatMessageStore(FileWrapper chatRoot, UserContext context) {
        Path chatRootPath = Messenger.getChatPath(context.username, chatRoot.getName());
        return getSharedLogAndIndex(chatRoot, context.crypto.hasher, context.network)
                .thenApply(files -> new FileBackedMessageStore(files.left, files.right, context,
                        chatRootPath.resolve("shared"),
                        () -> context.getByPath(chatRootPath)
                                .thenApply(Optional::get)
                                .thenCompose(d -> getSharedLogAndIndex(d, context.crypto.hasher, context.network))));
    }

    public static CompletableFuture<Chat> getChatState(FileWrapper chatSharedDir, NetworkAccess network, Crypto crypto) {
        return chatSharedDir.getChild(SHARED_CHAT_STATE, crypto.hasher, network)
                .thenCompose(chatStateOpt -> Serialize.parse(chatStateOpt.get(), Chat::fromCbor, network, crypto));
    }

    private static CompletableFuture<PrivateChatState> getPrivateChatState(FileWrapper chatRoot, NetworkAccess network, Crypto crypto) {
        return chatRoot.getChild(PRIVATE_CHAT_STATE, crypto.hasher, network)
                .thenCompose(priv -> Serialize.parse(priv.get(), PrivateChatState::fromCbor, network, crypto));
    }

    public static CompletableFuture<ChatController> getChatController(FileWrapper chatRoot,
                                                                      UserContext context,
                                                                      LRUCache<MessageRef, MessageEnvelope> cache) {
        return chatRoot.getChild("shared", context.crypto.hasher, context.network)
                .thenCompose(sharedDir -> getChatState(sharedDir.get(), context.network, context.crypto))
                .thenCompose(chat -> getPrivateChatState(chatRoot, context.network, context.crypto)
                        .thenCompose(priv -> getChatMessageStore(chatRoot, context)
                                .thenApply(msgStore -> new ChatController(chatRoot.getName(), chat, msgStore, priv,
                                        chatRoot, cache, context))));
    }
}
