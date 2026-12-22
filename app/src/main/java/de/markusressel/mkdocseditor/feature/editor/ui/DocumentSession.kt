package de.markusressel.mkdocseditor.feature.editor.ui

import de.markusressel.mkdocsrestclient.sync.automerge.AgentReveal
import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.PageMemory
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.DocumentNotLoadableException
import de.markusressel.mkdocsrestclient.sync.automerge.KeptText
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import de.markusressel.mkdocsrestclient.sync.automerge.RemotePeer
import de.markusressel.mkdocsrestclient.sync.automerge.RemoteGhost
import de.markusressel.mkdocsrestclient.sync.automerge.RemotePosition
import de.markusressel.mkdocsrestclient.sync.automerge.SyncedDocument
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.CloseCode
import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** how long opening a document waits for the redirect lookups of the local copies */
private const val REDIRECT_TIMEOUT_MS = 5_000L
private const val INDICATOR_DELAY_MS = 2_000L

/**
 * How long opening a document without a local copy waits for the server. A server that is down answers at once,
 * but one that hangs, or a proxy in front of it, only fails after the timeouts: the websocket upgrade gives up after 15 s.
 */
internal const val OPENING_TIMEOUT_MS = 3_000L

/**
 * what the database knows about a document
 *
 * @param title the page name of the tree, null from a backend without `page-meta`
 * @param metaTitle the part of [title] that came from the front matter
 */
internal data class CachedDocument(
    val name: String,
    val text: String?,
    val title: String? = null,
    val metaTitle: String? = null,
)

/**
 * The answer when a document is loaded
 *
 * @param document what is known about the document
 * @param error why the server could not be asked
 */
internal data class DocumentLoad(val document: CachedDocument?, val error: Throwable? = null)

internal data class ConnectionStatus(
    val connected: Boolean,
    val errorCode: Int? = null,
    val throwable: Throwable? = null
) {
    /**
     * the server refused the session: HTTP 401 on the upgrade, or close code 4001
     */
    val isAuthenticationFailure: Boolean
        get() = !connected && (errorCode == 401 || errorCode == CloseCode.UNAUTHORIZED)

    /** the manager gave up loading the document of the server, see [DocumentNotLoadableException] */
    val isNotLoadable: Boolean
        get() = !connected && throwable is DocumentNotLoadableException

    /** the server refused the changes of the local copy as too large, close code 1009 */
    val isTooLarge: Boolean
        get() = !connected && errorCode == CloseCode.TOO_LARGE
}

/** what the small icon of the editor shows */
enum class ConnectionIndicator {
    Connected,
    NotConnected,
    UnsyncedChanges,

    /** the server refused the changes as too large, see [DocumentSession.State.tooLargeForServer] */
    TooLarge,
}

/**
 * What a [DocumentSession] needs from the rest of the app
 */
internal interface DocumentSessionEnvironment {
    val ioDispatcher: CoroutineDispatcher

    /** the device got a network, after having none or another one */
    val networkChanges: Flow<Unit>

    /** a backend id, whenever its session changes */
    val sessionChanges: Flow<Long>

    /** the wiki a document opens in: the selected one now, null without one. Not on the main thread, it reads the database. */
    suspend fun currentWiki(): DocumentWiki?

    /**
     * @param wiki where the document is
     * @param documentId the document of this session, null if none
     */
    fun onDocumentOpen(wiki: DocumentWiki?, documentId: String?)
}

/**
 * The server and account of an open document, with the data of both on this device. The document stays there when the
 * user selects another wiki while it is open, where the same id is another page: nothing here follows the selection.
 */
internal interface DocumentWiki {
    val backendId: Long

    /** everything of this wiki, for what the editor does with it besides the document itself; null only in tests */
    val bound: BoundWiki?

    /** where the user was in the document, and its text for reading offline */
    val pages: PageMemory

    fun isSignedIn(): Boolean

    /** The server refused the session of the document */
    fun onUnauthenticated()

    /** The server answered a sync of the document, so it counts as the last sync with it */
    fun onServerAnswered()

    /** @param tooLarge whether the server refused the changes of the local copy as too large, see [ConnectionStatus.isTooLarge] */
    fun onTooLarge(documentId: String, tooLarge: Boolean)

    /** Reads and parses the local copy, so this is not called on the main thread */
    fun createSyncedDocument(documentId: String, listener: AutomergeDocumentSyncManager.Listener, instanceId: String): SyncedDocument

    fun hasLocalCopy(documentId: String): Boolean

    /** the texts the device kept for the document, see [LocalDocumentStore.keepText]. Reads files. */
    fun keptTexts(documentId: String): List<KeptText>

    /** Deletes the texts kept for the document. Writes files. */
    fun discardKeptTexts(documentId: String)

    /** @return the current id of a document that may have moved */
    suspend fun followRedirect(documentId: String): String

    /**
     * @param onCached called with what the database knows, before the server is asked
     */
    suspend fun loadDocument(documentId: String, onCached: (CachedDocument?) -> Unit): DocumentLoad
}

/**
 * The open document: its connection to the server, its local copy, and whether it can be edited.
 * All calls must come from the main thread, and [scope] must run on it.
 */
internal class DocumentSession(
    private val scope: CoroutineScope,
    private val text: EditorTextController,
    private val environment: DocumentSessionEnvironment,
    private val host: Host,
    private val instanceId: String,
) {
    /** what the session can not decide on its own */
    interface Host {
        suspend fun loadWikiTree(documentId: String)

        /** The backend of the document is gone, Android restored the editor without it */
        suspend fun onBackendGone()

        /** The offline version is about to be shown, which can not be edited */
        fun onOfflineVersionShown()

        fun onReadOnly()

        fun onRemoteChange()
    }

    data class State(
        val documentId: String? = null,
        /** the file name */
        val title: String = "",
        /** see [CachedDocument.title] */
        val pageTitle: String? = null,
        /** see [CachedDocument.metaTitle] */
        val pageMetaTitle: String? = null,
        val loading: Boolean = false,
        val deletedOnServer: Boolean = false,
        /** there is neither a connection nor a text to show */
        val noOfflineVersion: Boolean = false,
        /**
         * The server does not take the changes of the local copy, they are too large. They stay on this device, and
         * the session does not connect again on its own: that would send them again.
         */
        val tooLargeForServer: Boolean = false,
        /**
         * The device keeps texts of this page that had to give way to the server's (its version of the page from
         * before the server started it anew), until the user discards them. See [LocalDocumentStore.keepText].
         */
        val hasKeptText: Boolean = false,
        /** the document of the server could not be loaded several times, and the session stopped trying */
        val notLoadable: Boolean = false,
    )

    private var ghostTimers = emptyList<Job>()

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    private val _documentId = MutableStateFlow<String?>(null)
    val documentId = _documentId.asStateFlow()

    private val _connectionStatus = MutableStateFlow<ConnectionStatus?>(null)
    val connectionStatus = _connectionStatus.asStateFlow()

    /**
     * Indicates whether a local Automerge copy of the document exists (and may be edited)
     */
    private val localCopyAvailable = MutableStateFlow(false)

    private val unsyncedChanges = MutableStateFlow(false)

    /**
     * Not being connected is normal, edits sync later. So the icon does not change for the moment
     * it takes to connect or to send an edit, or for a short interruption.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val connectionIndicator: StateFlow<ConnectionIndicator?> = combine(
        _connectionStatus,
        unsyncedChanges,
        _state.map { it.tooLargeForServer }.distinctUntilChanged(),
    ) { status, unsyncedChanges, tooLarge ->
        when {
            tooLarge -> ConnectionIndicator.TooLarge
            unsyncedChanges -> ConnectionIndicator.UnsyncedChanges
            status?.connected == true -> ConnectionIndicator.Connected
            else -> ConnectionIndicator.NotConnected
        }
    }.distinctUntilChanged().mapLatest { indicator ->
        if (indicator != ConnectionIndicator.Connected && indicator != ConnectionIndicator.TooLarge) {
            delay(INDICATOR_DELAY_MS)
        }
        indicator
    }.stateIn(scope, SharingStarted.Eagerly, initialValue = null)

    private val readOnly = MutableStateFlow(false)

    /**
     * Indicates whether the edit mode can be activated or not.
     * Editing works offline as soon as a local copy exists; the edits are synced later.
     */
    val editable: StateFlow<Boolean> = combine(
        localCopyAvailable,
        readOnly,
    ) { localCopyAvailable, readOnly ->
        localCopyAvailable && !readOnly
    }.stateIn(scope, SharingStarted.Eagerly, initialValue = false)

    /**
     * Whether the user waits for something. With a local copy the text is there already, and the
     * connection icon shows the state of the connection.
     */
    val showsLoading: StateFlow<Boolean> = combine(_state, localCopyAvailable) { state, localCopyAvailable ->
        state.loading && !localCopyAvailable
    }.stateIn(scope, SharingStarted.Eagerly, initialValue = false)

    /**
     * Waits until opening the document has come to an end without a connection or without a text. After a connection
     * the text is on its way, and it ends the loading itself.
     */
    suspend fun awaitOpeningFailed() {
        state.dropWhile { !it.loading }.first { state ->
            state.noOfflineVersion || (!state.loading && _connectionStatus.value?.connected != true)
        }
    }

    private var syncedDocument: SyncedDocument? = null

    /** kept here as well, a document that opens later has to start with it */
    private var localColor: String? = null

    /** see [onPresenceIndexesChanged] */
    private var presenceIndexes = false

    /** the wiki of the open document, null while none is open */
    val wiki: DocumentWiki? get() = _wiki.value
    private val _wiki = MutableStateFlow<DocumentWiki?>(null)

    /** @return [wiki] as soon as the document is open */
    suspend fun awaitWiki(): DocumentWiki = _wiki.filterNotNull().first()

    /** the current id of a document that moved, and the wiki that told it: the document opens there */
    private var redirectedIn: Pair<String, DocumentWiki>? = null

    /** the document could not be loaded from the server, until the server is back */
    private var documentLoadFailed = false

    /** what the database knew when the document was last loaded */
    private var loadedDocument: CachedDocument? = null

    /** ends the loading of a document without a local copy, when the server takes too long */
    private var openingTimeout: Job? = null

    fun start() {
        scope.launch {
            _documentId.collect { documentId -> open(documentId) }
        }

        scope.launch {
            // sync again as soon as the user signed in again
            environment.sessionChanges.collect { backendId ->
                if (backendId == wiki?.backendId && wiki?.isSignedIn() == true &&
                    syncedDocument?.isConnected == false && !_state.value.tooLargeForServer && !_state.value.notLoadable
                ) {
                    reconnect()
                }
            }
        }

        scope.launch {
            // no need to wait for the next try, which can be up to 30 seconds away
            environment.networkChanges.collect { reconnectIfDown() }
        }
    }

    /**
     * The app is back in the foreground, after a notification was tapped for example. While it was not, Android may
     * have blocked its network (Doze), and the next try can be up to 30 seconds away.
     */
    fun onForeground() = reconnectIfDown()

    /** connects now rather than with the next try, except when signed out, the changes are too large or it gave up */
    private fun reconnectIfDown() {
        if (syncedDocument?.isConnected == false && _connectionStatus.value?.isAuthenticationFailure != true &&
            !_state.value.tooLargeForServer && !_state.value.notLoadable
        ) {
            reconnect()
        }
    }

    /** Sets the document of this session */
    fun setDocument(documentId: String?) {
        _documentId.value = documentId
    }

    private suspend fun open(documentId: String?) {
        if (documentId != null && syncedDocument?.documentId == documentId) {
            // the open document moved: the manager already follows its new id
            _state.update { old -> old.copy(documentId = documentId) }
            environment.onDocumentOpen(wiki, documentId)
            scope.launch { host.loadWikiTree(documentId) }
            load(documentId, connect = false)
            return
        }
        // everything from here on is about this wiki, also when the user selects another one before the document is open
        val redirected = redirectedIn?.takeIf { (id) -> id == documentId }?.second
        redirectedIn = null
        val wiki = if (documentId == null) null else redirected ?: environment.currentWiki()
        if (documentId != null && wiki != null &&
            withContext(environment.ioDispatcher) { !wiki.hasLocalCopy(documentId) }
        ) {
            // a copy held under an old id of this document (moved while the app was
            // offline) must be re-keyed before the copy is loaded, or its edits would not
            // show up
            _state.update { old -> old.copy(loading = true) }
            val currentId = withTimeoutOrNull(REDIRECT_TIMEOUT_MS) {
                withContext(environment.ioDispatcher) { wiki.followRedirect(documentId) }
            }
            if (currentId != null && currentId != documentId) {
                redirectedIn = currentId to wiki
                _documentId.value = currentId
                return
            }
        }
        _state.update { old ->
            old.copy(
                documentId = documentId,
                loading = documentId != null,
                deletedOnServer = false,
                noOfflineVersion = false,
                tooLargeForServer = false,
                hasKeptText = false,
                notLoadable = false,
            )
        }
        if (documentId != null) scope.launch { host.loadWikiTree(documentId) }
        syncedDocument?.shutdown()
        // nothing may reach the old document while the next one loads
        syncedDocument = null
        openingTimeout?.cancel()
        _wiki.value = wiki
        environment.onDocumentOpen(wiki, documentId)
        text.unbind()
        localCopyAvailable.value = false
        unsyncedChanges.value = false
        readOnly.value = false
        documentLoadFailed = false

        if (documentId == null) return

        if (wiki == null) {
            host.onBackendGone()
            return
        }

        val document = withContext(environment.ioDispatcher) {
            wiki.createSyncedDocument(documentId, listener(documentId, wiki), instanceId)
        }
        syncedDocument = document
        document.onLocalColorChanged(localColor)
        document.onPresenceIndexesChanged(presenceIndexes)
        // show the local copy right away, it may hold edits made offline
        text.bind(document)
        localCopyAvailable.value = document.hasLocalCopy
        unsyncedChanges.value = document.hasUnsyncedChanges
        readOnly.value = document.readOnly
        // also those a background upload kept while the page was closed
        scope.launch { loadKeptTexts(documentId) }

        load(documentId, connect = true)
    }

    private fun listener(documentId: String, wiki: DocumentWiki) = object : AutomergeDocumentSyncManager.Listener {
        override fun onConnectionStatusChanged(connected: Boolean, closeCode: Int?, throwable: Throwable?) {
            val status = ConnectionStatus(connected, closeCode, throwable)
            if (status.isAuthenticationFailure) {
                // edits stay in the local copy and sync after the next sign-in
                wiki.onUnauthenticated()
            }
            if (status.isNotLoadable) {
                // the manager stopped trying, only the user tries again
                _state.update { old -> old.copy(notLoadable = true) }
            }
            if (status.isTooLarge) {
                // the manager does not reconnect, the changes stay in the local copy
                _state.update { old -> old.copy(tooLargeForServer = true) }
                wiki.onTooLarge(syncedDocument?.documentId ?: documentId, true)
            }
            _connectionStatus.value = status
            // without a local copy the text is still on its way. A failed connection
            // ends the loading too: it keeps retrying, and the icon says so.
            _state.update { old -> old.copy(loading = connected && !localCopyAvailable.value) }
            if (connected && documentLoadFailed) reloadAfterServerIsBack()
        }

        override fun onTextReplaced(text: String) {
            this@DocumentSession.text.onTextReplaced()
            localCopyAvailable.value = true
            _state.update { old -> old.copy(loading = false, noOfflineVersion = false) }

            scope.launch {
                wiki.pages.saveText(syncedDocument?.documentId ?: documentId, text)
            }
        }

        override fun onRemoteChange(text: String, splices: List<TextSplice>, author: String?, reveals: List<AgentReveal>) {
            this@DocumentSession.text.onRemoteChange(text, splices, author, reveals)
            host.onRemoteChange()
        }

        override fun onReadOnlyChanged(readOnly: Boolean) {
            this@DocumentSession.readOnly.value = readOnly
            if (readOnly) host.onReadOnly()
        }

        override fun onAuthorColorsChanged(colors: Map<String, String?>) {
            text.onAuthorColorsChanged(colors)
        }

        override fun onPeersChanged(peers: List<RemotePeer>) {
            text.onPeersChanged(peers)
        }

        override fun onLastPositionsChanged(positions: Map<String, RemotePosition>) {
            text.onLastPositionsChanged(positions)
        }

        override fun onGhostsChanged(ghosts: List<RemoteGhost>) {
            text.onGhostsChanged(ghosts)
            ghostTimers.forEach { it.cancel() }
            ghostTimers = ghosts.map { ghost ->
                scope.launch {
                    delay(ghost.remainingMs)
                    text.removeGhost(ghost.instanceId)
                }
            }
        }

        override fun onPresenceKnownChanged(known: Boolean) {
            text.onPresenceKnownChanged(known)
        }

        override fun onDocumentRenamed(oldDocumentId: String, newDocumentId: String) {
            // the copy moved with the document; follow it without reconnecting the editor
            _documentId.value = newDocumentId
        }

        override fun onUnsyncedChangesChanged(unsynced: Boolean) {
            unsyncedChanges.value = unsynced
            if (!unsynced) {
                // the server took them after all, after a try of the user: its limits may have changed
                _state.update { old -> old.copy(tooLargeForServer = false) }
                wiki.onTooLarge(syncedDocument?.documentId ?: documentId, false)
            }
        }

        override fun onDocumentDeleted() {
            // the local copy (and any unsynced edits) stays available
            _state.update { old -> old.copy(deletedOnServer = true) }
        }

        override fun onServerAnswered() {
            wiki.onServerAnswered()
        }

        override fun onLocalEditsKeptAside() {
            scope.launch { loadKeptTexts(syncedDocument?.documentId ?: documentId) }
        }
    }

    /**
     * @param connect false when the document is connected already (after a move)
     */
    private suspend fun load(documentId: String, connect: Boolean) {
        // the text comes through the connection, it does not wait for the item tree
        if (connect) reconnect()

        val wiki = wiki ?: return
        val result = wiki.loadDocument(documentId) { cached ->
            if (connect) {
                // the offline version, if the server does not answer in time
                loadedDocument = cached
                showCachedDocument(cached)
            }
        }
        // a failed load may know nothing, while the cached text is still the offline version
        loadedDocument = result.document ?: loadedDocument
        updateTitle(result.document)
        if (result.error != null) {
            Timber.e(result.error) { "Error loading document resource" }
            val connected = syncedDocument?.isConnected == true
            documentLoadFailed = !connected
            // a local copy is shown and editable already, and its edits sync later. The
            // connection keeps trying, and ends the offline state as soon as the server answers
            if (!localCopyAvailable.value && !connected) showOfflineVersionIfPossible()
        }
    }

    /**
     * Shows the text of the offline cache until the server sends the document. It cannot be
     * edited: without a local copy the edit mode stays off. The text of a local copy wins.
     */
    private fun showCachedDocument(cached: CachedDocument?) {
        cached ?: return
        updateTitle(cached)
        cached.text?.let { text.showDetachedText(it) }
    }

    /**
     * The document could not be loaded when it was opened. Catches up on what is missing, the
     * sync manager already brought the text up to date.
     */
    private fun reloadAfterServerIsBack() {
        val documentId = _documentId.value ?: return
        documentLoadFailed = false
        scope.launch {
            host.loadWikiTree(documentId)
            load(documentId, connect = false)
        }
    }

    /** Ends the loading: what can be shown now is all there is until the server answers */
    private fun showOfflineVersionIfPossible() {
        // prefer the local Automerge copy, it includes edits made offline
        val cachedContent = syncedDocument?.text ?: loadedDocument?.text
        _state.update { old -> old.copy(loading = false, noOfflineVersion = cachedContent == null) }
        if (cachedContent == null) return
        host.onOfflineVersionShown()
        text.showDetachedText(cachedContent)
    }

    /**
     * Without a local copy there is nothing to read while the server does not answer, so the user is not kept waiting
     * for the timeouts of the requests. The connection keeps trying, and the text replaces what is shown when it comes.
     */
    private fun endLoadingLater() {
        openingTimeout?.cancel()
        openingTimeout = scope.launch {
            delay(OPENING_TIMEOUT_MS)
            if (_state.value.loading && !localCopyAvailable.value && syncedDocument?.isConnected == false) {
                showOfflineVersionIfPossible()
            }
        }
    }

    private suspend fun loadKeptTexts(documentId: String) {
        val wiki = wiki ?: return
        val kept = withContext(environment.ioDispatcher) { wiki.keptTexts(documentId).isNotEmpty() }
        if (_documentId.value == documentId) _state.update { old -> old.copy(hasKeptText = kept) }
    }

    /** @return the texts the device kept for the open document, see [State.hasKeptText] */
    suspend fun keptTexts(): List<KeptText> {
        val documentId = _documentId.value ?: return emptyList()
        val wiki = wiki ?: return emptyList()
        return withContext(environment.ioDispatcher) { wiki.keptTexts(documentId) }
    }

    /** Deletes the texts the device kept for the open document, see [State.hasKeptText] */
    suspend fun discardKeptTexts() {
        val documentId = _documentId.value ?: return
        val wiki = wiki ?: return
        withContext(environment.ioDispatcher) { wiki.discardKeptTexts(documentId) }
        _state.update { old -> old.copy(hasKeptText = false) }
    }

    /** Asks the server again for a document that is not on this device, or for changes it refused as too large */
    fun retry() {
        val documentId = _documentId.value ?: return
        // shows again if the server refuses them again
        _state.update { old -> old.copy(tooLargeForServer = false, notLoadable = false) }
        reconnect()
        if (documentLoadFailed) {
            documentLoadFailed = false
            scope.launch { load(documentId, connect = false) }
        }
    }

    private fun updateTitle(document: CachedDocument?) {
        _state.update { old ->
            old.copy(
                title = document?.name ?: "",
                pageTitle = document?.title,
                pageMetaTitle = document?.metaTitle,
            )
        }
    }

    /**
     * Disconnects from the server (if necessary) and tries to reestablish a connection
     */
    fun reconnect() {
        val document = syncedDocument
        _state.update { old -> old.copy(loading = document != null) }
        document ?: return
        document.connect()
        endLoadingLater()
    }

    fun onLocalSelectionChanged(anchor: Int, head: Int) {
        syncedDocument?.onLocalSelectionChanged(anchor, head)
    }

    fun onLocalViewportChanged(top: Int?, bottom: Int?) {
        syncedDocument?.onLocalViewportChanged(top, bottom)
    }

    /** the actor and lineage of the local copy, for the links to files staged from this page */
    val lineage: CopyLineage?
        get() = syncedDocument?.lineage

    /** the id of this editor on the server */
    val instanceIdInUse: String
        get() = syncedDocument?.instanceIdInUse ?: instanceId

    /** @param enabled whether the server takes the position as indexes too, for agents (`presence-indexes`) */
    fun onPresenceIndexesChanged(enabled: Boolean) {
        presenceIndexes = enabled
        syncedDocument?.onPresenceIndexesChanged(enabled)
    }

    fun onLocalColorChanged(color: String?) {
        localColor = color
        syncedDocument?.onLocalColorChanged(color)
    }

    /**
     * Writes the local copy to disk, so no edit is lost if the app gets killed
     *
     * @return false when edits the server does not have could not be written
     */
    fun persist(): Boolean {
        val document = syncedDocument ?: return true
        return document.persistNow() || !document.hasUnsyncedChanges
    }

    fun close() {
        syncedDocument?.shutdown()
        environment.onDocumentOpen(null, null)
    }
}
