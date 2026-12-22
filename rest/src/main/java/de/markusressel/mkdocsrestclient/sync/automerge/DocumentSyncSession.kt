package de.markusressel.mkdocsrestclient.sync.automerge

import de.markusressel.mkdocsrestclient.moshi
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.ActorInfo
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.AgentChangeMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.AgentMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.ActorMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.ErrorMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.HeartbeatMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.HelloMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.InitialContentMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.MessageEnvelope
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.MessageType
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.PresenceLeaveMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.PresenceMessage
import java.util.concurrent.TimeUnit
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.LastPositionMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.LocalPresenceMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.PresenceIndexesMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.IndexViewportMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.IndexSelectionMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.ViewportMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.PresenceSnapshotMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.SelectionMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.SyncRequestMessage
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.UserInfo
import de.markusressel.mkdocsrestclient.sync.text.REBASE_BUDGET_MS
import de.markusressel.mkdocsrestclient.sync.text.TextDiff
import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import de.markusressel.mkdocsrestclient.sync.text.diffForMerge
import de.markusressel.mkdocsrestclient.sync.text.rebaseSplices
import org.automerge.SyncState
import java.security.SecureRandom
import java.util.Base64
import timber.log.Timber

/**
 * A selection of another user, resolved to UTF-16 positions in the current text
 */
data class RemoteSelection(
    val anchor: Int,
    val head: Int,
) {
    val start: Int get() = minOf(anchor, head)
    val end: Int get() = maxOf(anchor, head)
}

/**
 * Another connection on the same document
 */
data class RemotePeer(
    val clientId: String,
    val username: String,
    val displayName: String?,
    val color: String?,
    val selections: List<RemoteSelection>,
    /** the stable id of the account, usernames can change */
    val accountId: String? = null,
    /** when this connection last sent its presence, as an ISO instant in UTC */
    val lastActiveAt: String? = null,
    val viewport: RemoteViewport? = null,
    /** the client instance of this connection. A server without instances has none, then each connection is one. */
    val instanceId: String = clientId,
    val deviceName: String? = null,
    /** drawn instead of [color], which stays the color of the account */
    val instanceColor: String? = null,
    /** version of the profile picture of [accountId], null without one */
    val avatar: String? = null,
    /** set when this is an AI agent of [accountId]. Its focus, if it has one, is in [selections] and [viewport]. */
    val agent: RemoteAgent? = null,
)

/** An AI agent that works with an app token of an account */
data class RemoteAgent(
    val tokenId: String,
    /** the name of the app token */
    val name: String,
)

/** The text another user is looking at, as UTF-16 indices of the first and the last visible character */
data class RemoteViewport(
    val top: Int,
    val bottom: Int,
)

/** Where an account last was in this document */
data class RemotePosition(
    val selection: RemoteSelection?,
    val viewport: RemoteViewport?,
)

/**
 * The cursor of a client instance that has left, which stays for a while
 *
 * @param remainingMs how long it stays from now on
 */
data class RemoteGhost(
    val instanceId: String,
    val accountId: String,
    val username: String,
    val displayName: String?,
    val color: String?,
    val selections: List<RemoteSelection>,
    val viewport: RemoteViewport?,
    val remainingMs: Long,
    val deviceName: String? = null,
    val instanceColor: String? = null,
    val avatar: String? = null,
    val agent: RemoteAgent? = null,
)

private fun AgentMessage.toRemote() = RemoteAgent(tokenId, name)

/**
 * Text an agent inserted with a live change, which the app may type out
 *
 * @param clientId the connection of the agent
 * @param ranges UTF-16 ranges of the text after the change that reports them, in the order of the text
 */
data class AgentReveal(
    val clientId: String,
    val instanceId: String,
    val ranges: List<IntRange>,
)

/**
 * The document of an `initial-content` could not be taken. The session stopped syncing: the connection has to be closed,
 * a new one starts with a new sync state.
 */
internal class InitialContentException(cause: Throwable) : Exception("Could not take the document of the server", cause)

/**
 * The changes of the server can't be merged into the local copy, see [isDuplicateSeq]. The connection has to be closed, the
 * next one starts on the document of the server.
 */
internal class UnmergeableException(cause: Throwable) : Exception("The local copy and the server have other changes of the same actor", cause)

/** what the server says before it closes the connection because Automerge did not take the changes of this device */
private const val CHANGES_REFUSED = "unable to apply the sync message"

/**
 * Runs work off the thread of a [DocumentSyncSession]: the rebase onto a new lineage loads a document and diffs whole
 * pages, which takes seconds on a big page.
 */
interface BackgroundRunner {
    /**
     * Runs [work], then [done] with its result on the thread of the session. Until [done] ran, the session must get no
     * messages of the server: they belong to the document [done] sets up. It still takes local edits.
     *
     * @param unused gets the result when [done] does not run, because the connection ended meanwhile: it holds native
     * memory
     */
    fun <T> run(work: () -> T, done: (Result<T>) -> Unit, unused: (T) -> Unit)

    companion object {
        /** runs everything at once, on the calling thread */
        val INLINE = object : BackgroundRunner {
            override fun <T> run(work: () -> T, done: (Result<T>) -> Unit, unused: (T) -> Unit) = done(runCatching(work))
        }
    }
}

/**
 * The document of the server could not be taken several times in a row, so the sync manager stopped trying until it is
 * asked to connect again
 */
class DocumentNotLoadableException(cause: Throwable) : Exception("The document of the server could not be loaded", cause)

/** How long a client waits for a revision of an agent it does not have yet, the wait limit of docs/agent-presence.md */
const val AGENT_WAIT_MS = 30_000L

/** A new actor of a copy: 32 lowercase hex characters */
fun randomActorId(random: SecureRandom = SecureRandom()): String = ByteArray(16).also(random::nextBytes).toHex()

/** A new id of a client instance, which the server expects as 32 lowercase hex characters */
fun newInstanceId(random: SecureRandom = SecureRandom()): String =
    ByteArray(16).also { random.nextBytes(it) }.toHex()

/**
 * Client side of the document websocket protocol (version 1, see docs/sync-protocol.md
 * in MkDocsEditor-Backend), without any networking or threading.
 *
 * - The local copy of the document is loaded from [store] on creation and persisted
 *   with [persist], so edits made offline survive restarts and are merged on reconnect.
 *   The local copy is never replaced by a server copy: documents of the same epoch are
 *   merged through the Automerge sync protocol, and unsynced edits of an old epoch are
 *   rebased onto the new one.
 * - Each persisted copy has its own actor id. A fresh copy loaded from the server gets a
 *   new random actor id, because two copies that change concurrently must never share one. A session that goes on with
 *   a stored copy makes its changes with a new one too, see [LocalCopy.nextActorId].
 * - One [SyncState] per connection, never persisted.
 *
 * Not thread safe: call all methods from one thread. Only the rebase onto a new lineage runs on another, see
 * [BackgroundRunner].
 */
class DocumentSyncSession(
    val documentId: String,
    private val store: LocalDocumentStore,
    private val listener: Listener,
    private val clientName: String = "MkDocsEditor-Android",
    private val random: SecureRandom = SecureRandom(),
    /** the server this session talks to, stored with the copy */
    private val origin: String? = null,
    private val now: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    /** milliseconds since the epoch, for what is stored */
    private val wallClock: () -> Long = System::currentTimeMillis,
    /** see [newInstanceId] */
    private val instanceId: String? = null,
    /** runs the rebase onto a new lineage, see [BackgroundRunner] */
    private val background: BackgroundRunner = BackgroundRunner.INLINE,
) : EditableTextDocument {

    interface Listener {
        /** @param colors the color of each known user by username, also of those who are not online and of this user */
        fun onAuthorColorsChanged(colors: Map<String, String?>) {}

        /**
         * The whole text changed (first load, or a new epoch). There are no splices
         * to move the selection with.
         */
        fun onTextReplaced(text: String) {}

        /**
         * Remote changes were applied to the text.
         *
         * @param splices the changes, relative to the previous text, applied in order
         * @param author the username of whoever made all of them, null if that is not known or they come from several
         * users
         * @param reveals live changes of agents among them, see `agent-change` in docs/agent-presence.md of the backend
         */
        fun onRemoteChange(text: String, splices: List<TextSplice>, author: String?, reveals: List<AgentReveal> = emptyList()) {}

        fun onReadOnlyChanged(readOnly: Boolean) {}

        fun onPeersChanged(peers: List<RemotePeer>) {}

        /** @param positions where accounts last were in this document, by account */
        fun onLastPositionsChanged(positions: Map<String, RemotePosition>) {}

        /** the ghosts changed. Their time runs out without another call, see [RemoteGhost.remainingMs] */
        fun onGhostsChanged(ghosts: List<RemoteGhost>) {}

        /** @param known whether the server told us who is here, it did not while disconnected or still connecting */
        fun onPresenceKnownChanged(known: Boolean) {}

        /**
         * The local copy changed and should be persisted soon (see [persist])
         */
        fun onLocalCopyChanged() {}

        /**
         * See [hasUnsyncedChanges]
         */
        fun onUnsyncedChangesChanged(unsynced: Boolean) {}

        /**
         * The server started a new lineage and the unsynced edits were rebased onto it, with a new actor: links this
         * copy inserted now belong to [lineage]
         */
        fun onLineageChanged(lineage: CopyLineage) {}

        /**
         * The server started a new lineage, and it is not known which edits of the local copy it is missing, so they
         * could not be rebased onto it. The text of the server replaced the local text, which the store keeps for the
         * user until they discard it, see [LocalDocumentStore.keepText].
         */
        fun onLocalEditsKeptAside() {}

        /**
         * The local copy had to be loaded again, and can't be read any more. The session has none now and stays
         * disconnected: the document of the server must not take its place unnoticed. The page has to be opened again.
         */
        fun onLocalCopyUnreadable() {}

        /**
         * The local changes from now on have another actor. Those before stay in the document.
         *
         * @see onLineageChanged
         */
        fun onActorAdded(lineage: CopyLineage) {}

        /**
         * The document was deleted on the server. The local copy is kept.
         */
        fun onDocumentDeleted() {}

        fun onServerError(code: String, message: String?) {}

        /** The server answered for this document: it sent the document or a sync message */
        fun onServerAnswered() {}
    }

    private class LocalCopy(
        val document: AutomergeTextDocument,
        /** who made the newest changes of this copy */
        var actorId: String,
        var epoch: String,
        var serverHeads: List<String>,
        /** see [StoredDocument.serverHeadsUnusable] */
        var serverHeadsUnusable: Boolean = false,
        /** see [StoredDocument.lastEditAt] */
        var lastEditAt: Long? = null,
        /**
         * The actor of the next edit, the one of [document]. A stored copy can lack the last changes of its actor: they reached
         * the server, and the app ended before they were written, or the copy is from a backup. An edit with their number could
         * never be merged with them. Only an edit makes it the [actorId], so that pages do not collect actors by being read.
         */
        var nextActorId: String? = null,
        /** see [StoredDocument.formerActors] */
        var formerActors: List<String> = emptyList(),
    )

    private class Ghost(
        val instanceId: String,
        val accountId: String,
        val username: String,
        val displayName: String?,
        val color: String?,
        val selections: List<SelectionMessage>,
        val viewport: ViewportMessage?,
        val expiresAt: Long,
        val deviceName: String?,
        val instanceColor: String?,
        val avatar: String?,
        val agent: RemoteAgent?,
    )

    private class Peer(
        val presence: PresenceMessage,
        var resolved: List<RemoteSelection>,
    ) {
        /** where the focus of an agent is in the current text, see [resolveFocus] */
        var focus: ResolvedFocus? = null

        /** since when the revision of the focus is missing */
        var focusWaitingSince: Long? = null

        /** a new epoch makes the revision of the focus unknown for good */
        var focusDropped = false
    }

    /** an `agent-change` whose change has not arrived yet */
    private class PendingAgentChange(val message: AgentChangeMessage, val receivedAt: Long)

    /** by the hash of the change */
    private val pendingAgentChanges = LinkedHashMap<String, PendingAgentChange>()

    private class ResolvedFocus(val selection: RemoteSelection, val viewport: RemoteViewport?)

    /** see [SyncedDocument.lineage] */
    val lineage: CopyLineage?
        get() = local?.let { CopyLineage(it.nextActorId ?: it.actorId, it.epoch) }

    /** the state this session last loaded from or wrote to the store */
    private var storedState: ByteArray? = null

    /** the server of the copy, when it was written by a session that knows it */
    private var storedOrigin: String? = null

    // Older ids are hashes of the path, so two servers can share one. A copy of another server stays in the store for that server
    // until this session persists, which keeps it aside (see reconcileWithStore). Its edits must never reach this server.
    private var local: LocalCopy? = loadStoredCopy()

    /** @throws UnreadableCopyException when there is a copy that can't be read */
    private fun loadStoredCopy(): LocalCopy? {
        val stored = store.load(documentId)?.takeUnless { it.isFromOtherServer(origin) } ?: return null
        // a page the server does not have is only here, with all its changes. The server limits how many actors made it.
        val nextActorId = if (stored.isUnregistered) null else newActorId()
        val document = try {
            AutomergeTextDocument.load(stored.documentState, (nextActorId ?: stored.actorId).hexToBytes())
        } catch (e: Exception) {
            throw UnreadableCopyException(documentId, damaged = true, e)
        }
        storedState = stored.documentState
        storedOrigin = stored.origin
        return LocalCopy(
            document = document,
            actorId = stored.actorId,
            epoch = stored.epoch,
            serverHeads = stored.serverHeads,
            serverHeadsUnusable = stored.serverHeadsUnusable,
            lastEditAt = stored.lastEditAt,
            nextActorId = nextActorId,
            formerActors = stored.formerActors,
        )
    }

    /** the server has other changes with the numbers of changes here: the next connection starts on its document */
    private var unmergeable = false

    /** it did that already, and the server did not take the changes since */
    private var startedOver = false

    /** the last error the server sent on this connection */
    private var serverError: ErrorMessage? = null

    private var send: ((String) -> Unit)? = null

    /** actor id announced in hello when there is no local copy yet */
    private var pendingActorId: String? = null

    /** sync state of the current connection, set once initial-content arrived */
    private var syncState: SyncState? = null

    /** The connection does not sync any more, or not with this document. Frees the native memory of the sync state. */
    private fun endSync() {
        val ended = syncState ?: return
        syncState = null
        freeNative("a sync state", ended::free)
    }

    private var dirty = false

    /** [keepTextOf] kept a text, and the listener does not know yet */
    private var keptText = false

    /**
     * Whether the last sync message of the server named heads this copy does not have yet. Presence and sync travel
     * separately, and the server may send a change a round later than the presence that points into it (when the
     * bloom filter of the sync says this side has it already). Cursors resolve once the change arrived.
     */
    private var behindServer = false

    private val peers = linkedMapOf<String, Peer>()
    private var lastPositions = emptyList<LastPositionMessage>()
    private val ghosts = linkedMapOf<String, Ghost>()

    /** the last visible text set with [updateLocalViewport] */
    private var localViewport: Pair<Int, Int>? = null

    /** the last color set with [updateLocalColor] */
    private var localColor: String? = null

    private val actors = mutableMapOf<String, ActorInfo>()

    /** the last selection set with [updateLocalSelection] */
    private var localSelection: Pair<Int, Int>? = null

    /**
     * Whether presence carries the position as indexes too (`at`), for a server that lists `presence-indexes`. It tells
     * agents where people are, see "Indexes" in docs/sync-protocol.md of the backend.
     */
    var sendPresenceIndexes: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            sendPresence()
        }

    /**
     * The current text of the local copy, or null if there is none yet
     */
    override val text: String?
        get() = local?.document?.text

    override val version: DocumentVersion?
        get() = local?.document?.version

    override val localAuthor: String?
        get() = you?.username

    /**
     * true when a local copy exists, so the document can be shown and edited offline
     */
    val hasLocalCopy: Boolean
        get() = local != null

    /**
     * true when the local copy holds changes the server has not confirmed yet
     */
    val hasUnsyncedChanges: Boolean
        get() = local?.let { it.serverHeadsUnusable || it.document.headsHex.toSet() != it.serverHeads.toSet() } ?: false

    /**
     * true for a page created on this device that the server did not register yet. It must not connect: call [adopt]
     * with the answer of the server first.
     */
    val isUnregistered: Boolean
        get() = local?.let { PlaceholderEpoch.isPlaceholder(it.epoch) } ?: false

    /**
     * true while connected and the initial content was received
     */
    val isSyncing: Boolean
        get() = syncState != null

    var readOnly: Boolean = false
        private set

    /**
     * The authenticated user of the current connection
     */
    var you: UserInfo? = null
        private set

    /**
     * Known actor id bindings (actor id to user), for authorship
     */
    val actorMap: Map<String, ActorInfo>
        get() = actors

    /**
     * Epoch of the local copy, if any
     */
    val epoch: String?
        get() = local?.epoch

    /**
     * The server registered this page: the copy goes on in the lineage the server started for it. What was typed since
     * the registration is an ordinary change that the next sync sends.
     */
    fun adopt(adoption: PageAdoption) {
        val current = local ?: return
        if (!isUnregistered) return
        current.takeLineage(adoption.epoch, adoption.heads, unusable = !current.document.hasAdoptedHeads(adoption))
        markDirty()
        listener.onLineageChanged(CopyLineage(current.actorId, current.epoch))
    }

    private fun LocalCopy.takeLineage(epoch: String, serverHeads: List<String>, unusable: Boolean) {
        this.epoch = epoch
        this.serverHeads = if (unusable) emptyList() else serverHeads
        serverHeadsUnusable = unusable
    }

    /**
     * Called when the websocket is open. Sends the hello message.
     *
     * @param send sends one text frame
     * @param ticket an optional websocket ticket (when not using Basic auth on the upgrade)
     */
    fun onConnected(send: (String) -> Unit, ticket: String? = null) {
        check(!isUnregistered) { "The server does not know the page $documentId yet" }
        this.send = send
        syncState = null
        serverError = null
        behindServer = false
        val current = local
        val actorId = current?.actorId ?: newActorId().also { pendingActorId = it }
        sendMessage(
            HelloMessage(
                documentId = documentId,
                actorId = actorId,
                // without heads the server knows, its document comes and the copy is rebased onto it
                epoch = current?.takeUnless { it.serverHeadsUnusable || unmergeable }?.epoch,
                ticket = ticket,
                client = clientName,
                instanceId = instanceId,
                instanceColor = localColor,
            )
        )
    }

    /**
     * The changes of this copy can't be merged with those of the server, see [isDuplicateSeq]: the next connection loads the
     * document of the server and rebases the local edits onto it.
     *
     * @return false when that did not help before: then the connection fails like for any other error
     */
    private fun startOver(): Boolean {
        if (local == null || startedOver) return false
        Timber.w("The server has other changes of the same actor in $documentId, starting over with its document")
        unmergeable = true
        return true
    }

    /**
     * To be called when the server closed the connection with [CloseCode.PROTOCOL_ERROR]. Whoever gets the changes of the other
     * side first finds out that they do not go together: this is the case where the server did.
     *
     * @return whether another connection helps
     */
    fun startOverWhenRefused(): Boolean = serverError?.message == CHANGES_REFUSED && startOver()

    /**
     * Loads the local copy again from the store, after Automerge panicked: the copy in memory is broken then, every call
     * on it panics too. Edits that were not persisted yet are lost, the server still has those it got. Call
     * [onDisconnected] as well, the sync ended with the broken copy.
     *
     * @throws UnreadableCopyException when the stored copy can't be read: then this session has none any more
     */
    fun reloadAfterPanic() {
        // neither is freed: a panic leaves them locked, so that fails, and a second try would end the process
        local = null
        syncState = null
        dirty = false
        pendingAgentChanges.clear()
        local = loadStoredCopy()
        listener.onTextReplaced(local?.document?.text ?: "")
    }

    /**
     * Called when the websocket closed or failed
     */
    fun onDisconnected() {
        send = null
        endSync()
        behindServer = false
        if (peers.isNotEmpty()) {
            peers.clear()
            listener.onPeersChanged(emptyList())
        }
        if (ghosts.isNotEmpty()) {
            ghosts.clear()
            notifyGhosts()
        }
        listener.onPresenceKnownChanged(false)
    }

    /**
     * Frees the native memory of the document. The session has no local copy any more then, so call [persist] before, and
     * [onDisconnected]. Nothing else may be called afterwards; what still is finds no document.
     */
    fun close() {
        endSync()
        val document = local?.document
        local = null
        document?.close()
    }

    /**
     * Handles one text frame from the server
     */
    fun onMessage(text: String) {
        val type = moshi.adapter(MessageEnvelope::class.java).fromJson(text)?.type ?: return
        when (type) {
            MessageType.INITIAL_CONTENT -> onInitialContent(parse(text))
            MessageType.SYNC_REQUEST -> onSyncRequest(parse(text))
            MessageType.PRESENCE -> onPresence(parse(text))
            MessageType.PRESENCE_SNAPSHOT -> onPresenceSnapshot(parse(text))
            MessageType.PRESENCE_LEAVE -> onPresenceLeave(parse(text))
            MessageType.ACTOR -> parse<ActorMessage>(text).let {
                actors[it.actorId] = ActorInfo(it.actorId, it.username, it.displayName, it.color, it.agent)
                reportAuthorColors()
            }

            MessageType.DOCUMENT_DELETED -> listener.onDocumentDeleted()
            MessageType.ERROR -> parse<ErrorMessage>(text).let {
                serverError = it
                listener.onServerError(it.code, it.message)
            }
            MessageType.HEARTBEAT -> Unit
            MessageType.AGENT_CHANGE -> onAgentChange(parse(text))
            // unknown types must be ignored
            else -> Unit
        }
    }

    /**
     * Applies an edit of the editor to the local copy. Works offline too.
     * Call [flushSync] afterwards (throttled) to send the changes. Lines end with `\n`: after an edit with a `\r` the text
     * of the document is another one than that of the editor.
     *
     * @return see [EditableTextDocument.applyLocalEdit], null when there is no local copy or
     * the document is read-only
     */
    override fun applyLocalEdit(
        base: DocumentVersion,
        baseText: String,
        splices: List<TextSplice>,
    ): DocumentVersion? {
        val current = local ?: return null
        if (readOnly) {
            return null
        }
        var applied = current.document.applySplicesAt(base, baseText, splices)
        if (splices.any { '\r' in it.insert }) {
            // pasted text can have them, and the server refuses a new page that does
            current.document.applyLocalText(current.document.text.withLineFeeds())
            applied = current.document.version
        }
        if (splices.isNotEmpty()) {
            current.lastEditAt = wallClock()
            current.nextActorId?.let {
                current.formerActors = current.formerActors.withFormer(current.actorId)
                current.actorId = it
                current.nextActorId = null
                listener.onActorAdded(CopyLineage(it, current.epoch, keepsHistory = true))
            }
            markDirty()
            resolvePeers()
        }
        return applied
    }

    /**
     * Sends sync messages until there is nothing left to send
     */
    fun flushSync() {
        val current = local ?: return
        val state = syncState ?: return
        while (true) {
            val message = current.document.generateSyncMessage(state) ?: break
            sendMessage(
                SyncRequestMessage(
                    documentId = documentId,
                    syncMessage = Base64.getEncoder().encodeToString(message),
                )
            )
        }
        updateServerHeads()
    }

    /**
     * Sets the local selection and sends it to the other users.
     *
     * @param anchor UTF-16 index where the selection started, or null if the editor has no focus
     * @param head UTF-16 index of the caret
     */
    fun updateLocalSelection(anchor: Int?, head: Int?) = updateLocalPresence(anchor to head, null)

    /**
     * Sets the cursor and the viewport at once, so that they go out in one message
     *
     * @param selection anchor and head, see [updateLocalSelection], null to keep the last one
     * @param viewport top and bottom, see [updateLocalViewport], null to keep the last one
     */
    fun updateLocalPresence(selection: Pair<Int?, Int?>?, viewport: Pair<Int?, Int?>?) {
        selection?.let { (anchor, head) -> localSelection = if (anchor != null && head != null) anchor to head else null }
        viewport?.let { (top, bottom) -> localViewport = if (top != null && bottom != null) top to bottom else null }
        sendPresence()
    }

    /**
     * Sets the text the user is looking at and sends it to the other users.
     *
     * @param top UTF-16 index of the first visible character, or null if the editor is not visible
     * @param bottom UTF-16 index of the last visible character
     */
    fun updateLocalViewport(top: Int?, bottom: Int?) = updateLocalPresence(null, top to bottom)

    /** the id other clients know this client by, null if there is none yet */
    val instanceIdInUse: String?
        get() = you?.instanceId ?: instanceId

    /**
     * Sets the color the other users see this client in, without changing the color of the account
     *
     * @param color `#rrggbb`, or null for the color of the account
     */
    fun updateLocalColor(color: String?) {
        localColor = color
        sendPresence()
    }

    /**
     * Sends a heartbeat (the caller decides when, see the protocol: every 5 s of silence)
     */
    fun sendHeartbeat() {
        sendMessage(HeartbeatMessage())
        // a change that does not come within the wait limit shows at once when it comes
        pendingAgentChanges.values.removeAll { now() - it.receivedAt >= AGENT_WAIT_MS }
        // the focus of an agent that waits for its revision falls back after the wait limit
        val waiting = peers.values.filter { it.focusWaitingSince != null }
        if (waiting.isNotEmpty()) {
            waiting.forEach { resolveFocus(it, previous = it.focus) }
            notifyPeers()
        }
    }

    /**
     * Writes the local copy to the store if it changed since the last call
     */
    fun persist() {
        val current = local ?: return
        if (!dirty) {
            return
        }
        var merged = emptyList<TextSplice>()
        var written: ByteArray? = null
        try {
            // in one step with the look at the stored copy: the answer of the server can be written at any moment
            store.update(documentId) { stored ->
                if (stored != null) merged = reconcile(current, stored)
                StoredDocument(
                    documentState = current.document.save().also { written = it },
                    actorId = current.actorId,
                    epoch = current.epoch,
                    serverHeads = current.serverHeads,
                    heads = current.document.headsHex,
                    origin = origin ?: storedOrigin,
                    serverHeadsUnusable = current.serverHeadsUnusable,
                    lastEditAt = current.lastEditAt,
                    formerActors = current.formerActors,
                )
            }
            storedState = written
        } finally {
            if (keptText) {
                keptText = false
                listener.onLocalEditsKeptAside()
            }
            // the document has them, also when it could not be written
            if (merged.isNotEmpty()) listener.onRemoteChange(current.document.text, merged, author = null)
        }
        dirty = false
        reportUnsynced()
    }

    /**
     * Never overwrites a copy that someone else wrote under this id since this session read or
     * wrote it (a background upload may have run while the page opened): a copy of
     * the same lineage is merged into this one, any other copy is kept aside as a backup. When two copies of the same
     * lineage can't be merged, both made changes under the same actor without knowing each other: then the user gets to
     * see the text that has to give way, see [LocalDocumentStore.keepText].
     *
     * @return what the merge changed in the text
     */
    private fun reconcile(current: LocalCopy, stored: StoredDocument): List<TextSplice> {
        if (isUnregistered && !stored.isUnregistered && stored.actorId == current.actorId) {
            // the server registered the page, and its answer is in the stored copy already
            current.takeLineage(stored.epoch, stored.serverHeads, stored.serverHeadsUnusable)
        }
        val known = storedState
        if (known != null && stored.documentState.contentEquals(known)) return emptyList()
        // an unregistered copy with the same actor is an earlier state of this one
        if (stored.epoch == current.epoch || (stored.isUnregistered && stored.actorId == current.actorId)) {
            try {
                val merged = AutomergeTextDocument.load(stored.documentState).use { current.document.merge(it) }
                current.lastEditAt = listOfNotNull(current.lastEditAt, stored.lastEditAt).maxOrNull()
                return merged
            } catch (e: Exception) {
                if (e.isAutomergePanic()) throw e
                Timber.e(e, "Could not merge the stored copy of $documentId")
                keepTextOf(stored, current.document.text)
            }
        }
        store.keepAside(documentId)
        return emptyList()
    }

    /** Not when every line of it is in [shown] too: then there is nothing to tell */
    private fun keepTextOf(stored: StoredDocument, shown: String) {
        try {
            val text = AutomergeTextDocument.load(stored.documentState).use { it.text }
            if (shown.hasLinesOf(text)) return
            store.keepText(KeptText(documentId, text, wallClock(), stored.origin ?: origin))
            keptText = true
        } catch (e: Exception) {
            if (e.isAutomergePanic()) throw e
            // the copy goes to the backups in any case
            Timber.e(e, "Could not keep the text of the stored copy of $documentId")
        }
    }

    private fun onInitialContent(message: InitialContentMessage) {
        if (message.documentId != documentId) {
            return
        }
        // the sync state belongs to the document of the last initial-content: from here on nothing may sync with it,
        // also not when this one fails. A second one mid-connection would mix up the lineages otherwise.
        endSync()
        behindServer = false
        initialContentStep { takeInitialContent(message) }
    }

    /** runs a step of taking the document of the server: what fails in it stops the sync, see [InitialContentException] */
    private inline fun initialContentStep(block: () -> Unit) {
        try {
            block()
        } catch (e: InitialContentException) {
            throw e
        } catch (e: Exception) {
            if (e.isAutomergePanic()) throw e
            throw InitialContentException(e)
        }
    }

    private fun takeInitialContent(message: InitialContentMessage) {
        val current = local
        val bytes = Base64.getDecoder().decode(message.documentState)

        when {
            current != null && current.epoch == message.epoch && !current.serverHeadsUnusable && !unmergeable -> {
                // same lineage: keep the local copy, the sync merges offline edits
            }

            // the server started a new lineage, or the heads it adopted for a new page are not in the copy, or its changes do
            // not go together with those of the copy
            current != null -> {
                startNewLineage(current, bytes, message.epoch, baseHeads = current.serverHeads) {
                    finishInitialContent(message)
                }
                return
            }

            else -> {
                val actorId = pendingActorId ?: newActorId()
                val document = AutomergeTextDocument.load(bytes, actorId.hexToBytes())
                local = LocalCopy(document, actorId, message.epoch, document.headsHex)
                markDirty()
                listener.onTextReplaced(document.text)
            }
        }
        finishInitialContent(message)
    }

    private fun finishInitialContent(message: InitialContentMessage) {
        pendingActorId = null

        you = message.you
        message.actors.forEach { actors[it.actorId] = it }
        reportAuthorColors()
        if (readOnly != message.readOnly) {
            readOnly = message.readOnly
            listener.onReadOnlyChanged(readOnly)
        }

        syncState = SyncState()
        flushSync()
        sendPresence()
        listener.onServerAnswered()
    }

    /**
     * Loads the document of a new lineage with a new actor id and re-applies the edits the server never received: the
     * diff from the text at [baseHeads] to the local text. Without a usable base, which edits are missing is not known.
     * Then nothing is rebased, because a diff from a wrong base applies text twice or reverts the edits of others: the
     * store keeps the local text for the user (see [LocalDocumentStore.keepText]), and the text of the server replaces it.
     * The same happens when the diffs take too long to tell the edits apart.
     *
     * The loading and the rebase run on [background]; local edits made meanwhile go into the old copy, and are rebased
     * as well when it is done. Then [then] runs.
     *
     * In the same lineage (see [startOver]) the base is the newest state both documents have. The heads of [baseHeads] can be
     * older: the app can have ended after it sent changes, before it wrote what the server confirmed.
     *
     * @param baseHeads the heads of the old copy the server has
     */
    private fun startNewLineage(
        current: LocalCopy, bytes: ByteArray, epoch: String, baseHeads: List<String>, then: () -> Unit,
    ) {
        val actorId = newActorId()
        val id = documentId
        val localText = current.document.text
        // without heads, textAt is the empty text, and every local character would be an unsynced edit
        val serverIsBase = current.serverHeadsUnusable
        val known = baseHeads.takeIf { it.isNotEmpty() && current.document.hasHeads(it) }
        val sameLineage = current.epoch == epoch && !serverIsBase
        val base = if (sameLineage) null else known?.let { current.document.textAt(it) }
        val later = if (sameLineage && known != null) current.document.changesSince(known) else emptyList()
        background.run(
            work = {
                prepareLineage(id, bytes, actorId, localText, serverIsBase) { document ->
                    if (sameLineage && known != null) commonHeads(known, later, document)?.let(document::textAt) else base
                }
            },
            done = { result ->
                initialContentStep {
                    // a failure belongs to the new document, the local copy is fine
                    val prepared = result.getOrElse { throw InitialContentException(it) }
                    try {
                        check(local === current) { "The local copy of $documentId changed while its new lineage was loaded" }
                        commitLineage(current, prepared, epoch, actorId, localText)
                    } catch (e: Exception) {
                        // the new document, unless it took the place of the old copy before the failure
                        if (!e.isAutomergePanic()) (if (local?.document === prepared.document) current.document else prepared.document).close()
                        throw e
                    }
                    current.document.close()
                    persistBeforeSending()
                    then()
                }
            },
            unused = { it.document.close() },
        )
    }

    /**
     * Writes the rebased copy before its edits go out. If the app ended in between, the old copy would be rebased again onto
     * a document that has the edits already, and they would be there twice.
     */
    private fun persistBeforeSending() {
        try {
            persist()
        } catch (e: Exception) {
            if (e.isAutomergePanic()) throw e
            // without space the edits still have to reach the server. The copy stays dirty, so it is written later.
            Timber.e(e, "Could not write the rebased copy of $documentId before sending its edits")
        }
    }

    /**
     * A document of a new lineage, with the local edits rebased onto it if [rebased]
     *
     * @param serverHeads its heads as the server sent it
     * @param localToMerged the diff from the local text it was made from to its text, for the edits made meanwhile
     */
    private class PreparedLineage(
        val document: AutomergeTextDocument,
        val serverHeads: List<String>,
        val rebased: Boolean,
        val localToMerged: List<TextSplice>?,
    )

    /**
     * the work of [startNewLineage] off the session thread: it touches no state of the session
     *
     * @param knownBase the text both sides had, null when that is not known. It gets the document of the server.
     * @param serverIsBase the text of the server is the base: the result is exactly [localText]
     */
    private fun prepareLineage(
        id: String, bytes: ByteArray, actorId: String, localText: String, serverIsBase: Boolean,
        knownBase: (AutomergeTextDocument) -> String?,
    ): PreparedLineage {
        val document = AutomergeTextDocument.load(bytes, actorId.hexToBytes())
        return try {
            rebaseOnto(document, id, knownBase(document), localText, serverIsBase)
        } catch (e: Exception) {
            if (!e.isAutomergePanic()) document.close()
            throw e
        }
    }

    private fun rebaseOnto(
        document: AutomergeTextDocument, id: String, knownBase: String?, localText: String, serverIsBase: Boolean,
    ): PreparedLineage {
        val serverHeads = document.headsHex
        val base = if (serverIsBase) document.text else knownBase
        if (base == null) return PreparedLineage(document, serverHeads, rebased = false, localToMerged = null)
        val deadline = System.nanoTime() + REBASE_BUDGET_MS * 1_000_000
        val splices = rebaseSplices(base = base, local = localText, server = document.text, deadline = deadline)
        if (splices == null) {
            Timber.w("Rebasing the local copy of $id took too long")
            return PreparedLineage(document, serverHeads, rebased = false, localToMerged = null)
        }
        document.applyLocalSplices(splices)
        val localToMerged = diffForMerge(localText, document.text, deadline)
        return PreparedLineage(document, serverHeads, rebased = true, localToMerged = localToMerged)
    }

    private fun commitLineage(current: LocalCopy, prepared: PreparedLineage, epoch: String, actorId: String, localText: String) {
        val document = prepared.document
        val currentText = current.document.text
        val keepAside = when {
            !prepared.rebased -> currentText != document.text
            currentText == localText -> false
            else -> {
                // edited while the rebase ran: those edits go on top, as edits against the text the rebase started from
                val splices = prepared.localToMerged?.let {
                    // on the session thread, so within the budget of a diff there; out of time, the text is kept aside
                    val deadline = System.nanoTime() + TextDiff.TIME_BUDGET_MS * 1_000_000
                    rebaseSplices(base = localText, local = currentText, server = document.text, serverDiff = it, deadline = deadline)
                }
                splices?.let { document.applyLocalSplices(it) }
                splices == null
            }
        }
        if (keepAside) {
            Timber.w("Could not rebase the local copy of $documentId, keeping its text")
            // before anything changes: if this fails, the local copy stays as it is
            store.keepText(KeptText(documentId, currentText, wallClock(), origin ?: storedOrigin))
        }
        val keepsHistory = current.epoch == epoch
        // the rebase is no edit of the user
        local = LocalCopy(
            document, actorId, epoch, prepared.serverHeads, lastEditAt = current.lastEditAt,
            formerActors = if (keepsHistory) current.formerActors.withFormer(current.actorId) else emptyList(),
        )
        // null when the text of the server took the place of the edits, or has them already
        val lastEditAt = current.lastEditAt.takeIf { hasUnsyncedChanges }
        startedOver = unmergeable
        unmergeable = false
        dirty = true
        // the editor gets the new text first, so it never shows the old copy when a later listener fails
        listener.onTextReplaced(document.text)
        listener.onLineageChanged(CopyLineage(actorId, epoch, lastEditAt, keepsHistory))
        // their revisions are of the old lineage
        // their changes are of the old lineage, they never arrive
        pendingAgentChanges.clear()
        val agents = peers.values.filter { it.presence.agent?.focus != null }
        agents.forEach {
            it.focusDropped = true
            resolveFocus(it, previous = null)
        }
        if (agents.isNotEmpty()) notifyPeers()
        markDirty()
        if (keepAside) listener.onLocalEditsKeptAside()
    }

    /**
     * The server binds each actor id to one user and refuses changes of an actor that belongs to someone else, so the
     * actor of a change names its author for sure.
     *
     * @return the user who made all changes of [actorIds], null if unknown, imported, or from several users
     */
    private fun authorOf(actorIds: Set<String>?): String? {
        val usernames = actorIds?.map { actors[it]?.username ?: return null }?.toSet() ?: return null
        // ":disk" and ":server" are the backend itself
        return usernames.singleOrNull()?.takeUnless { it.startsWith(":") || it.isBlank() }
    }

    private fun reportAuthorColors() {
        val colors = actors.values.associate { it.username to it.color }
        listener.onAuthorColorsChanged(colors + listOfNotNull(you).associate { it.username to it.color })
    }

    private fun onSyncRequest(message: SyncRequestMessage) {
        if (message.documentId != documentId) {
            return
        }
        val current = local ?: return
        val state = syncState ?: return
        val before = current.document.heads
        val bytes = Base64.getDecoder().decode(message.syncMessage)
        val splices = try {
            current.document.receiveSyncMessage(state, bytes)
        } catch (e: RuntimeException) {
            if (e.isDuplicateSeq() && startOver()) throw UnmergeableException(e)
            throw e
        }
        val wasBehind = behindServer
        behindServer = parseSyncMessageHeads(bytes)?.let { heads ->
            // in sync, the usual case: no lookup of the heads in the document
            heads.toSet() != current.document.headsHex.toSet() && !current.document.hasHeads(heads)
        } ?: false
        if (splices.isNotEmpty()) {
            markDirty()
            listener.onRemoteChange(
                current.document.text, splices, authorOf(current.document.actorsSince(before)), arrivedAgentChanges(current.document),
            )
            resolvePeers()
        } else if (wasBehind && !behindServer) {
            // the cursors that waited for the changes, see onPresence
            resolvePeers()
        }
        flushSync()
        listener.onServerAnswered()
    }

    /**
     * The server heads follow what the server acknowledged: the heads both sides share, as soon as the server reported
     * them. Waiting for the end of a round would keep them back as long as the user keeps typing, and a rebase onto a
     * new lineage would then apply the edits since a second time.
     */
    private fun updateServerHeads() {
        val current = local ?: return
        val state = syncState ?: return
        val heads = if (state.isInSync(current.document.document)) {
            current.document.headsHex
        } else {
            // empty until the server answered on this connection
            sharedHeads(state)?.takeIf { it.isNotEmpty() && current.document.hasHeads(it) } ?: return
        }
        // it has all changes of this copy
        if (heads.toSet() == current.document.headsHex.toSet()) startedOver = false
        if (heads.toSet() != current.serverHeads.toSet()) {
            current.serverHeads = heads
            markDirty()
        }
    }

    private fun onPresence(message: PresenceMessage) {
        val clientId = message.clientId ?: return
        val previous = peers[clientId]
        // the cursors may point into changes still on their way: resolved in the text without them, they would show in the
        // wrong place until the changes arrive, so the last place stays until then (see behindServer). A new peer has no
        // last place: its cursor stays hidden until the changes arrive.
        val resolved = if (behindServer) previous?.resolved.orEmpty() else resolve(message, previous = previous?.resolved)
        peers[clientId] = Peer(message, resolved).also {
            resolveFocus(it, previous = previous?.focus)
        }
        notifyPeers()
        // it is back
        if (ghosts.remove(message.instanceId ?: clientId) != null) notifyGhosts()
    }

    private fun onPresenceSnapshot(message: PresenceSnapshotMessage) {
        lastPositions = message.lastPositions
        notifyLastPositions()
        peers.clear()
        message.peers.forEach { presence ->
            val clientId = presence.clientId ?: return@forEach
            // hidden while changes are on their way, see onPresence
            val resolved = if (behindServer) emptyList() else resolve(presence, previous = null)
            peers[clientId] = Peer(presence, resolved).also { resolveFocus(it, previous = null) }
        }
        notifyPeers()
        ghosts.clear()
        message.ghosts.forEach { ghost ->
            ghosts[ghost.instanceId] = Ghost(
                instanceId = ghost.instanceId,
                accountId = ghost.accountId,
                username = ghost.username.orEmpty(),
                displayName = ghost.displayName,
                color = ghost.color,
                selections = ghost.selections,
                viewport = ghost.viewport,
                expiresAt = now() + ghost.ghostMs,
                deviceName = ghost.deviceName,
                instanceColor = ghost.instanceColor,
                avatar = ghost.avatar,
                agent = ghost.agent?.toRemote(),
            )
        }
        notifyGhosts()
        listener.onPresenceKnownChanged(true)
    }

    private fun onPresenceLeave(message: PresenceLeaveMessage) {
        val left = peers.remove(message.clientId)
        if (left != null) {
            notifyPeers()
        }
        val accountId = message.accountId
        val ghostMs = message.ghostMs
        if (accountId != null && ghostMs != null) {
            val instanceId = message.instanceId ?: left?.presence?.instanceId ?: message.clientId
            ghosts[instanceId] = Ghost(
                instanceId = instanceId,
                accountId = accountId,
                username = left?.presence?.username.orEmpty(),
                displayName = left?.presence?.displayName,
                color = left?.presence?.color,
                selections = message.selections,
                viewport = message.viewport,
                expiresAt = now() + ghostMs,
                deviceName = message.deviceName,
                instanceColor = message.instanceColor,
                avatar = message.avatar ?: left?.presence?.avatar,
                agent = left?.presence?.agent?.toRemote(),
            )
            notifyGhosts()
        }
    }

    private fun notifyGhosts() {
        val time = now()
        ghosts.values.removeAll { it.expiresAt <= time }
        listener.onGhostsChanged(
            ghosts.values.map { ghost ->
                RemoteGhost(
                    instanceId = ghost.instanceId,
                    accountId = ghost.accountId,
                    username = ghost.username,
                    displayName = ghost.displayName,
                    color = ghost.color,
                    selections = resolve(ghost.selections, previous = null),
                    viewport = resolve(ghost.viewport),
                    remainingMs = ghost.expiresAt - time,
                    deviceName = ghost.deviceName,
                    instanceColor = ghost.instanceColor,
                    avatar = ghost.avatar,
                    agent = ghost.agent,
                )
            }
        )
    }

    /**
     * Places the focus of an agent in the current text. Its indexes are of the text at its revision, so they move with
     * what people edited since. A revision that has not arrived yet keeps the place the agent had before, and after
     * [AGENT_WAIT_MS] the indexes count in the current text.
     */
    private fun resolveFocus(peer: Peer, previous: ResolvedFocus?) {
        val focus = peer.presence.agent?.focus
        val document = local?.document
        if (focus == null || peer.focusDropped || document == null) {
            peer.focus = null
            peer.focusWaitingSince = null
            return
        }
        val heads = focus.heads
        val position: (Int) -> Int
        if (document.hasHeads(heads)) {
            peer.focusWaitingSince = null
            position = { document.positionSince(heads, it) }
        } else {
            val since = peer.focusWaitingSince ?: now().also { peer.focusWaitingSince = it }
            if (now() - since < AGENT_WAIT_MS) {
                peer.focus = previous
                return
            }
            peer.focusWaitingSince = null
            position = document::positionOfCodePoint
        }
        peer.focus = ResolvedFocus(
            selection = RemoteSelection(anchor = position(focus.from), head = position(focus.to)),
            viewport = focus.viewport?.let { RemoteViewport(position(it.top), position(it.bottom)) },
        )
    }

    /**
     * A live change of an agent is announced before the sync that carries it. It waits for that sync; a change that is
     * already here was shown at once.
     */
    private fun onAgentChange(message: AgentChangeMessage) {
        if (message.documentId != documentId) return
        val document = local?.document ?: return
        if (document.hasHeads(listOf(message.change))) return
        pendingAgentChanges[message.change] = PendingAgentChange(message, now())
    }

    /** the announced changes that the last sync brought, with what they inserted in the text of now */
    private fun arrivedAgentChanges(document: AutomergeTextDocument): List<AgentReveal> {
        if (pendingAgentChanges.isEmpty()) return emptyList()
        val arrived = pendingAgentChanges.values.filter { document.hasHeads(listOf(it.message.change)) }
        return arrived.mapNotNull { pending ->
            pendingAgentChanges.remove(pending.message.change)
            val message = pending.message
            val base = message.base.split('.').filter { it.isNotEmpty() }
            val ranges = try {
                document.insertedSince(base, message.change)
            } catch (e: RuntimeException) {
                if (e.isAutomergePanic()) throw e
                Timber.w(e, "Could not find what an agent inserted")
                return@mapNotNull null
            }
            if (ranges.isEmpty()) null else AgentReveal(message.clientId, message.instanceId ?: message.clientId, ranges)
        }
    }

    private fun resolve(viewport: ViewportMessage?): RemoteViewport? {
        val document = local?.document ?: return null
        val top = viewport?.let { document.lookupCursor(it.top) } ?: return null
        val bottom = document.lookupCursor(viewport.bottom) ?: return null
        return RemoteViewport(top, bottom)
    }

    /**
     * Resolves the cursors of a peer. A cursor that cannot be resolved yet (its change
     * has not arrived) keeps its previous position.
     */
    private fun resolve(presence: PresenceMessage, previous: List<RemoteSelection>?): List<RemoteSelection> =
        resolve(presence.selections, previous)

    private fun resolve(selections: List<SelectionMessage>, previous: List<RemoteSelection>?): List<RemoteSelection> {
        val document = local?.document ?: return emptyList()
        return selections.mapIndexedNotNull { index, selection ->
            val old = previous?.getOrNull(index)
            val anchor = document.lookupCursor(selection.anchor) ?: old?.anchor
            val head = document.lookupCursor(selection.head) ?: old?.head
            if (anchor != null && head != null) RemoteSelection(anchor, head) else null
        }
    }

    /** A cursor that cannot be resolved is left out: its text may be deleted by now. */
    private fun notifyLastPositions() {
        if (local == null || lastPositions.isEmpty()) return
        listener.onLastPositionsChanged(
            lastPositions.mapNotNull { position ->
                val selection = resolve(position.selections.take(1), previous = null).firstOrNull()
                val viewport = resolve(position.viewport)
                if (selection == null && viewport == null) null else position.accountId to RemotePosition(selection, viewport)
            }.toMap()
        )
    }

    private fun resolvePeers() {
        notifyLastPositions()
        if (ghosts.isNotEmpty()) notifyGhosts()
        // the cursors may point into changes still on their way, see onPresence: they resolve once those arrived
        if (peers.isEmpty() || behindServer) {
            return
        }
        peers.values.forEach {
            it.resolved = resolve(it.presence, it.resolved)
            resolveFocus(it, previous = it.focus)
        }
        notifyPeers()
    }

    private fun notifyPeers() {
        val own = instanceIdInUse
        listener.onPeersChanged(
            // an old connection of this client can still be open on a half-open socket
            peers.values.filter { it.presence.instanceId == null || it.presence.instanceId != own }.map { peer ->
                RemotePeer(
                    clientId = peer.presence.clientId.orEmpty(),
                    username = peer.presence.username.orEmpty(),
                    displayName = peer.presence.displayName,
                    color = peer.presence.color,
                    // an agent has no selections, its focus is drawn and followed like them
                    selections = peer.focus?.let { listOf(it.selection) } ?: peer.resolved,
                    accountId = peer.presence.accountId,
                    lastActiveAt = peer.presence.lastActiveAt,
                    viewport = peer.focus?.viewport ?: resolve(peer.presence.viewport),
                    instanceId = peer.presence.instanceId ?: peer.presence.clientId.orEmpty(),
                    deviceName = peer.presence.deviceName,
                    instanceColor = peer.presence.instanceColor,
                    avatar = peer.presence.avatar,
                    agent = peer.presence.agent?.toRemote(),
                )
            }
        )
    }

    private fun sendPresence() {
        val document = local?.document ?: return
        if (syncState == null) {
            return
        }
        // the cursors point at characters of the edits not sent yet, and others resolve them when the presence arrives
        flushSync()
        // a cursor runs on a timer, outside of any caller that could catch a failure, so one must not end the app
        val (selections, viewport) = try {
            val selections = localSelection?.let { (anchor, head) ->
                listOf(SelectionMessage(anchor = document.makeCursor(anchor), head = document.makeCursor(head)))
            } ?: emptyList()
            val viewport = localViewport?.let { (top, bottom) ->
                ViewportMessage(top = document.makeCursor(top), bottom = document.makeCursor(bottom))
            }
            selections to viewport
        } catch (e: Exception) {
            if (e.isAutomergePanic()) throw e
            Timber.e(e, "Could not create the cursors of the local presence")
            return
        }
        val at = if (sendPresenceIndexes) presenceIndexes(document) else null
        val message = LocalPresenceMessage(
            documentId = documentId,
            selections = selections,
            viewport = viewport,
            instanceColor = localColor,
            at = at,
        )
        send?.invoke(moshi.adapter(LocalPresenceMessage::class.java).serializeNulls().toJson(message))
    }

    /** the local selection and viewport as code points of the text at the current heads, the same the cursors point at */
    private fun presenceIndexes(document: AutomergeTextDocument): PresenceIndexesMessage {
        val text = document.text
        val selections = localSelection?.let { (anchor, head) ->
            listOf(IndexSelectionMessage(document.codePointIndex(text, anchor), document.codePointIndex(text, head)))
        } ?: emptyList()
        val viewport = localViewport?.let { (top, bottom) ->
            val first = document.codePointIndex(text, top)
            // inclusive: the last visible character, 0 and 0 for an empty text
            val last = document.codePointIndex(text, bottom).coerceAtMost(maxOf(0, text.codePointCount(0, text.length) - 1))
            IndexViewportMessage(first, last.coerceAtLeast(first))
        }
        return PresenceIndexesMessage(revision = document.headsHex.joinToString("."), selections = selections, viewport = viewport)
    }

    private fun markDirty() {
        dirty = true
        listener.onLocalCopyChanged()
        reportUnsynced()
    }

    private var reportedUnsynced = hasUnsyncedChanges

    private fun reportUnsynced() {
        val unsynced = hasUnsyncedChanges
        if (!unsynced) local?.lastEditAt = null
        if (unsynced != reportedUnsynced) {
            reportedUnsynced = unsynced
            listener.onUnsyncedChangesChanged(unsynced)
        }
    }

    private fun newActorId(): String = randomActorId(random)

    private inline fun <reified T : Any> sendMessage(message: T) {
        send?.invoke(moshi.adapter(T::class.java).toJson(message))
    }

    private inline fun <reified T : Any> parse(text: String): T {
        return requireNotNull(moshi.adapter(T::class.java).fromJson(text))
    }
}

/** @return whether all lines of [other] are lines of this text too, in the same order */
internal fun String.hasLinesOf(other: String): Boolean {
    val lines = lineSequence().iterator()
    return other.lineSequence().filter { it.isNotBlank() }.all { line ->
        var found = false
        while (!found && lines.hasNext()) found = lines.next() == line
        found
    }
}
