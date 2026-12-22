package de.markusressel.mkdocseditor.feature.editor.ui

import de.markusressel.mkdocsrestclient.sync.automerge.AgentReveal
import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.editor.domain.PageInsertion
import de.markusressel.mkdocseditor.feature.editor.domain.OpenDocuments
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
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
import de.markusressel.mkdocsrestclient.sync.automerge.UnreadableCopyException
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.CloseCode
import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import de.markusressel.mkdocseditor.feature.uploads.data.PageState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.domain.DiscardOutcome
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPageRecords
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPageState
import de.markusressel.mkdocseditor.feature.uploads.domain.UnreadableCopy
import de.markusressel.mkdocseditor.feature.uploads.domain.localState
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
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
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val INDICATOR_DELAY_MS = 2_000L

/** how long an editor waits for the document of another one before it shows that it does */
private const val WAITING_SHOWN_AFTER_MS = 300L

/**
 * How long opening a document without a local copy waits for the server. A server that is down answers at once,
 * but one that hangs, or a proxy in front of it, only fails after the timeouts: the websocket upgrade gives up after 15 s.
 */
internal const val OPENING_TIMEOUT_MS = 3_000L

/** a copy that can't be read this often in a row is given up, one failure can be of the moment */
private const val COPY_READS = 3
private const val COPY_READ_DELAY_MS = 300L

/** how long after the last typing the text is stored */
internal const val STORE_TEXT_DELAY_MS = 2_000L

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

/** Why the server refused a page of this device, see [StagedPage.reason] and [StagedPage.message] */
internal data class PageRefusal(val reason: String?, val message: String?)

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

    /** Waits until nobody else has the document in memory, see [OpenDocuments.take] */
    suspend fun take(wiki: DocumentWiki, documentId: String, holder: OpenDocuments.Holder)

    /** the number of an editor the user looks at from now on, see [OpenDocuments.nextShown] */
    fun nextShown(): Long

    /** whether [holder] is the one who may have the document in memory, see [OpenDocuments] */
    fun has(wiki: DocumentWiki, documentId: String, holder: OpenDocuments.Holder): Boolean

    /** [holder] has no document any more, see [OpenDocuments.leave] */
    fun leave(holder: OpenDocuments.Holder)
}

/**
 * The server and account of an open document, with the data of both on this device. The document stays there when the
 * user selects another wiki while it is open, where the same id is another page: nothing here follows the selection.
 */
internal interface DocumentWiki {
    val backendId: Long

    /** everything of this wiki, for what the editor does with it besides the document itself; null only in tests */
    val bound: BoundWiki?

    /** whether the app still shows this server and account */
    val isSelected: Boolean

    /** where the user was in the document, and its text for reading offline */
    val pages: PageMemory

    /** what this device knows of a page the server does not have */
    val localPages: LocalPageRecords

    fun isSignedIn(): Boolean

    /** whether the server refused the session of any request, until the user signs in again */
    val loginRequired: Flow<Boolean>

    /** The server refused the session of the document */
    fun onUnauthenticated()

    /** The server answered a sync of the document, so it counts as the last sync with it */
    fun onServerAnswered()

    /** @param tooLarge whether the server refused the changes of the local copy as too large, see [ConnectionStatus.isTooLarge] */
    fun onTooLarge(documentId: String, tooLarge: Boolean)

    /** Reads and parses the local copy, so this is not called on the main thread */
    fun createSyncedDocument(documentId: String, listener: AutomergeDocumentSyncManager.Listener, instanceId: String): SyncedDocument

    /** the texts the device kept for the document, see [LocalDocumentStore.keepText]. Reads files. */
    fun keptTexts(documentId: String): List<KeptText>

    /** Deletes these of the texts kept for the document. Writes files. */
    fun discardKeptTexts(documentId: String, texts: List<KeptText>)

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

        /** the page was given up, here or on another screen: there is nothing left to edit */
        fun onDiscarded()

        /** the page could not be stored under its new id, it stays as it is */
        fun onRenewalFailed()

        /** the copy of the page was damaged and could not be read, and the device has no other text of it to show the user */
        fun onCopyLost()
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
        /** [hasKeptText] is about a copy that could not be read, see [KeptText.ofDamagedCopy] */
        val keptOfDamagedCopy: Boolean = false,
        /** [hasKeptText] is about edits that got lost before they reached the server, see [KeptText.typedAt] */
        val keptTypedAt: Long? = null,
        /** the copy of the page can't be read now, so nothing is loaded over it, see [retry] */
        val copyNotReadable: Boolean = false,
        /** the document of the server could not be loaded several times, and the session stopped trying */
        val notLoadable: Boolean = false,
        /** how the page stands while only this device has it, null once the server has it */
        val localState: LocalPageState? = null,
        /** why the server refused the page, see [StagedPage.reason] */
        val refusal: PageRefusal? = null,
        /** see [StagedPage.earlierTextNotice] */
        val hasEarlierText: Boolean = false,
    ) {
        /** the kept text of a damaged copy says so already */
        val tellsOfEarlierText: Boolean get() = hasEarlierText && !(hasKeptText && keptOfDamagedCopy)

        /** the server refused or deleted the page: no connection brings its text there */
        val needsUserToSync: Boolean get() = deletedOnServer || localState == LocalPageState.Refused
    }

    private var ghostTimers = emptyList<Job>()

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    private val _documentId = MutableStateFlow<String?>(null)
    val documentId = _documentId.asStateFlow()

    /** when the screen showed this document last, see [OpenDocuments.nextShown] */
    private val _shown = MutableStateFlow(0L)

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
        _state.map { it.tooLargeForServer to it.needsUserToSync }.distinctUntilChanged(),
    ) { status, unsyncedChanges, (tooLarge, needsUser) ->
        when {
            // nothing syncs on its own, the banner says why
            needsUser -> ConnectionIndicator.NotConnected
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
     * The editor shows a text, but has no document that could take an edit: another editor has it, or it is on its way back
     * from there. See [letGo].
     */
    val waitsForDocument: StateFlow<Boolean> get() = _waitsForDocument
    private val _waitsForDocument = MutableStateFlow(false)

    /** whether this editor has the document and it takes edits */
    val canInsert: Boolean
        get() = syncedDocument != null && !letGo && !_waitsForDocument.value && !readOnly.value && !_state.value.deletedOnServer

    /** Whether the document can be edited as soon as this editor has it, see [waitsForDocument] */
    val opensEditable: StateFlow<Boolean> = combine(
        localCopyAvailable,
        readOnly,
        _state.map { it.deletedOnServer }.distinctUntilChanged(),
    ) { localCopyAvailable, readOnly, deleted ->
        localCopyAvailable && !readOnly && !deleted
    }.stateIn(scope, SharingStarted.Eagerly, initialValue = false)

    /**
     * Indicates whether the edit mode can be activated or not.
     * Editing works offline as soon as a local copy exists; the edits are synced later. Not on a page the server deleted:
     * nothing takes them there. And not without the document: what is typed then would be lost.
     */
    val editable: StateFlow<Boolean> = combine(opensEditable, _waitsForDocument) { opensEditable, waits ->
        opensEditable && !waits
    }.stateIn(scope, SharingStarted.Eagerly, initialValue = false)

    /** the editor is shown and still waits for its document after a moment, which is long enough for another editor to let go */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val waitsLong = combine(_waitsForDocument, _shown) { waits, _ -> waits }.transformLatest { waits ->
        emit(false)
        if (waits) {
            delay(WAITING_SHOWN_AFTER_MS)
            emit(true)
        }
    }

    /**
     * Whether the user waits for something. With a local copy the text is there already, and the
     * connection icon shows the state of the connection.
     */
    val showsLoading: StateFlow<Boolean> = combine(_state, localCopyAvailable, waitsLong) { state, localCopyAvailable, waitsLong ->
        waitsLong || (state.loading && !localCopyAvailable)
    }.stateIn(scope, SharingStarted.Eagerly, initialValue = false)

    /**
     * Each time opening the document has come to an end without a connection or without a text. After a connection the text
     * is on its way, and it ends the loading itself. A document also opens anew when another editor had it.
     */
    val openingFailures: Flow<Unit> = combine(
        state.dropWhile { !it.loading },
        _connectionStatus,
        _waitsForDocument,
    ) { state, status, waits ->
        !waits && (state.noOfflineVersion || (!state.loading && status?.connected != true))
    }.distinctUntilChanged().filter { it }.map { }

    private var syncedDocument: SyncedDocument? = null

    /** kept here as well, a document that opens later has to start with it */
    private var localColor: String? = null

    /** see [onPresenceIndexesChanged] */
    private var presenceIndexes = false

    /** the wiki of the open document, null while none is open */
    val wiki: DocumentWiki? get() = _wiki.value
    private val _wiki = MutableStateFlow<DocumentWiki?>(null)

    /**
     * Nothing syncs until the user signs in again. A page that is not registered yet has no connection that could say so:
     * there the server refused its registration.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val isSignedOut: StateFlow<Boolean> = combine(
        _connectionStatus,
        _state.map { it.localState }.distinctUntilChanged(),
        _wiki.flatMapLatest { it?.loginRequired ?: flowOf(false) },
    ) { status, localState, loginRequired ->
        status?.isAuthenticationFailure == true || (localState == LocalPageState.Waiting && loginRequired)
    }.stateIn(scope, SharingStarted.Eagerly, initialValue = false)

    /** @return [wiki] as soon as the document is open */
    suspend fun awaitWiki(): DocumentWiki = _wiki.filterNotNull().first()

    /** the document could not be loaded from the server, until the server is back */
    private var documentLoadFailed = false

    /** what the database knew when the document was last loaded */
    private var loadedDocument: CachedDocument? = null

    /** ends the loading of a document without a local copy, when the server takes too long */
    private var openingTimeout: Job? = null

    /** follows the record of a page the server does not have, see [followLocalPage] */
    private var localPageJob: Job? = null

    /** the document closed to get a new id, or because it was given up */
    private var leavingDocument = false

    /**
     * Another editor has the document of the same page, see [OpenDocuments]. This one shows its last text, and goes on
     * with the document when it is shown again or the other one is closed.
     */
    private var letGo = false

    /** loads what the server knows of the open document, see [load] */
    private var loadJob: Job? = null

    /** the document only opens again because another editor had it, see [takeBack]: not when this one has it already */
    private var takesBack = false

    /** nothing opens any more, the page was closed */
    private var closed = false

    private val holder = object : OpenDocuments.Holder {
        override val isEditor get() = true

        override val shown get() = _shown.value

        override suspend fun letGo() {
            // it replaces the copy, and the next one must not read the old one: nothing stores what is typed there
            renewal?.join()
            letGoOfDocument()
        }

        override fun insert(insertion: PageInsertion): CopyLineage? {
            val document = syncedDocument
            if (document == null || !canInsert || !text.insert(insertion)) return null
            document.persistNow()
            return document.lineage
        }

        override fun onFree() {
            if (letGo && !closed) takeBack()
        }
    }

    /** the text the document opened with */
    private var openedText = ""

    /** the page that could not get its new id: only the user tries again */
    private var renewalFailedOf: String? = null

    /** gives the page a new id, see [renew] */
    private var renewal: Job? = null

    /** the open document is only shown, because its copy can't be read: there is no [syncedDocument] */
    private var showsStoredText = false

    /** stores the text some time after the user typed, see [onTyped] */
    private var storeJob: Job? = null

    /** grows to open the same document again */
    private val reopenings = MutableStateFlow(0)

    fun start() {
        scope.launch {
            combine(_documentId, reopenings) { documentId, count -> documentId to count }.collect { (documentId, _) -> open(documentId) }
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
            !_state.value.tooLargeForServer && !_state.value.notLoadable && !_state.value.deletedOnServer
        ) {
            reconnect()
        }
    }

    /** the document the screen asked for last. The open one can have got another id since, see [open] and [renew]. */
    private var requestedId: String? = null

    /**
     * Sets the document of this session. Asking for the same one again, as a screen does each time it shows, only takes
     * back a document that another editor got meanwhile.
     */
    fun setDocument(documentId: String?) {
        _shown.value = environment.nextShown()
        if (documentId == requestedId) {
            if (letGo) takeBack()
            return
        }
        requestedId = documentId
        _documentId.value = documentId
    }

    private suspend fun open(documentId: String?) {
        if (closed) return
        val onlyBack = takesBack
        takesBack = false
        // asked for twice, by the screen and by the editor that closed
        if (onlyBack && !letGo && documentId == _state.value.documentId) return
        // the page goes on where this editor let go of it, in its own wiki
        val resumes = letGo && wiki != null && documentId == _state.value.documentId
        // everything from here on is about this wiki, also when the user selects another one before the document is open
        val wiki = if (documentId == null) null else if (resumes) this.wiki else environment.currentWiki()
        val currentId = documentId?.let { wiki?.localPages?.currentIdOf(it) }
        if (currentId != null && currentId != documentId) {
            // a link or the back stack still has the id from before the server refused it
            _documentId.value = currentId
            return
        }
        letGoOfDocument()
        if (documentId == null || wiki == null) {
            environment.leave(holder)
            letGo = false
        } else {
            try {
                environment.take(wiki, documentId, holder)
            } catch (e: CancellationException) {
                // closed while it waited
                environment.leave(holder)
                throw e
            }
            // it can have gone to the next one since
            letGo = !environment.has(wiki, documentId, holder)
        }
        if (closed) return environment.leave(holder)
        // the other editor has it now, and this one is next, see [holder]
        if (letGo) return
        // it can have got the id while this one waited for the other editor
        val idNow = documentId?.let { wiki?.localPages?.currentIdOf(it) }
        if (idNow != documentId && idNow != null) {
            _documentId.value = idNow
            return
        }
        if (resumes && documentId != null && wiki?.localPages?.isDiscarded(documentId) == true) {
            // given up in the other editor
            leavingDocument = false
            return onDiscarded(documentId, wiki)
        }
        // the server would only say again that it does not have the page
        val record = documentId?.let { wiki?.localPages?.observe(it)?.first() }
        val deleted = record?.localState() == LocalPageState.Deleted
        _state.update { old ->
            old.copy(
                documentId = documentId,
                loading = documentId != null,
                deletedOnServer = deleted,
                noOfflineVersion = false,
                tooLargeForServer = false,
                hasKeptText = false,
                keptOfDamagedCopy = false,
                keptTypedAt = null,
                copyNotReadable = false,
                notLoadable = false,
                localState = null,
                refusal = null,
                hasEarlierText = false,
            )
        }
        leavingDocument = false
        showsStoredText = false
        if (documentId != null) scope.launch { host.loadWikiTree(documentId) }
        _wiki.value = wiki
        documentLoadFailed = false
        // a page that goes on keeps its text, its selection and the edit mode while the copy is read
        if (!resumes) clearText()

        if (documentId == null) {
            _waitsForDocument.value = false
            return
        }

        if (wiki == null) {
            _waitsForDocument.value = false
            host.onBackendGone()
            return
        }

        val document = createDocument(documentId, wiki)
        if (closed || letGo) {
            // it has no edits, so the one who has the page now does not miss any
            document?.shutdown()
            return
        }
        if (document == null) {
            clearText()
            _waitsForDocument.value = false
            showsStoredText = true
            scope.launch { loadKeptTexts(documentId) }
            localPageJob = scope.launch { followLocalPage(documentId, wiki, record) }
            loadJob = scope.launch {
                load(documentId, opens = false)
                if (_state.value.loading) showOfflineVersionIfPossible()
            }
            return
        }
        syncedDocument = document
        document.onLocalColorChanged(localColor)
        document.onPresenceIndexesChanged(presenceIndexes)
        // show the local copy right away, it may hold edits made offline
        if (resumes && localCopyAvailable.value && document.hasLocalCopy) text.goOnWith(document) else text.bind(document)
        openedText = text.text
        _waitsForDocument.value = false
        localCopyAvailable.value = document.hasLocalCopy
        unsyncedChanges.value = document.hasUnsyncedChanges
        readOnly.value = document.readOnly
        // also those a background upload kept while the page was closed
        scope.launch { loadKeptTexts(documentId) }
        localPageJob = scope.launch { followLocalPage(documentId, wiki, record) }

        // the text comes through the connection, it does not wait for the item tree
        reconnect()
        loadJob = scope.launch { load(documentId, opens = true) }
    }

    private fun clearText() {
        text.unbind()
        localCopyAvailable.value = false
        unsyncedChanges.value = false
        readOnly.value = false
    }

    /**
     * Writes the copy and ends the document, so that another editor can go on with the page. The text stays as it is, and
     * takes no edits until this one goes on, see [open]. A copy that can't be written stays with the store, see
     * [LocalDocumentStore.save].
     */
    private fun letGoOfDocument() {
        letGo = true
        _waitsForDocument.value = true
        loadJob?.cancel()
        localPageJob?.cancel()
        openingTimeout?.cancel()
        ghostTimers.forEach { it.cancel() }
        storeTyped()
        syncedDocument?.shutdown()
        syncedDocument = null
        // after the shutdown, which can still bring changes from the stored copy
        text.detach()
    }

    /** @return null when the page has a copy that can't be read: then only its stored text shows, and nothing connects */
    private suspend fun createDocument(documentId: String, wiki: DocumentWiki): SyncedDocument? {
        repeat(COPY_READS - 1) {
            readDocument(documentId, wiki)?.let { return it }
            delay(COPY_READ_DELAY_MS)
        }
        readDocument(documentId, wiki)?.let { return it }
        val outcome = try {
            wiki.localPages.onUnreadable(documentId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e) { "Could not move the damaged copy of $documentId out of the way" }
            UnreadableCopy.NotNow
        }
        val document = when (outcome) {
            UnreadableCopy.StoredText -> return null
            UnreadableCopy.NotNow -> null
            UnreadableCopy.Readable, UnreadableCopy.SetAside -> readDocument(documentId, wiki)
        }
        if (document == null) _state.update { old -> old.copy(copyNotReadable = true) }
        if (outcome == UnreadableCopy.SetAside && withContext(environment.ioDispatcher) { wiki.keptTexts(documentId).none { it.ofDamagedCopy } }) {
            host.onCopyLost()
        }
        return document
    }

    private suspend fun readDocument(documentId: String, wiki: DocumentWiki): SyncedDocument? {
        var created: SyncedDocument? = null
        return try {
            withContext(environment.ioDispatcher) {
                wiki.createSyncedDocument(documentId, listener(documentId, wiki), instanceId).also { created = it }
            }
        } catch (e: CancellationException) {
            // the user left before the copy was read: nobody else gets to shut it down
            created?.shutdown()
            throw e
        } catch (e: UnreadableCopyException) {
            Timber.e(e) { "Could not read the copy of $documentId" }
            null
        }
    }

    private fun reopen() {
        takesBack = false
        reopenings.update { it + 1 }
    }

    /** the document that another editor got meanwhile */
    private fun takeBack() {
        takesBack = true
        reopenings.update { it + 1 }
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
                wiki.onTooLarge(documentId, true)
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
                wiki.pages.saveText(documentId, text)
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

        override fun onUnsyncedChangesChanged(unsynced: Boolean) {
            unsyncedChanges.value = unsynced
            if (!unsynced) {
                // the server took them after all, after a try of the user: its limits may have changed
                _state.update { old -> old.copy(tooLargeForServer = false) }
                wiki.onTooLarge(documentId, false)
            }
        }

        override fun onDocumentDeleted() {
            onDeletedOnServer(documentId, wiki)
        }

        override fun onServerAnswered() {
            wiki.onServerAnswered()
        }

        // like a page that is opened with such a copy
        override fun onLocalCopyUnreadable() {
            // the editor still shows what was typed last
            val shown = text.text.takeIf { localCopyAvailable.value }
            scope.launch {
                try {
                    if (shown != null) wiki.localPages.storeText(documentId, shown)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e) { "Could not store the text of $documentId" }
                }
                reopen()
            }
        }

        override fun onLocalEditsKeptAside() {
            scope.launch { loadKeptTexts(documentId) }
        }
    }

    // --- a page the server does not have

    /** @param opened the record the document opened with */
    private suspend fun followLocalPage(documentId: String, wiki: DocumentWiki, opened: StagedPage?) = coroutineScope {
        // the look through the backups can find a text after the page was opened
        launch { wiki.bound?.documents?.keptTextIds?.collect { loadKeptTexts(documentId) } }
        var before = opened
        wiki.localPages.observe(documentId).collect { page ->
            val last = before
            before = page
            val localState = page?.localState()
            // the user creates it again, or someone restored it: then its record can also just end
            val isBack = last?.isDeletedOnServer == true && page?.isDeletedOnServer != true
            _state.update { old ->
                old.copy(
                    localState = localState,
                    refusal = page?.takeIf { localState == LocalPageState.Refused }?.let { PageRefusal(it.reason, it.message) },
                    hasEarlierText = page?.earlierTextNotice == true,
                    deletedOnServer = localState == LocalPageState.Deleted || (old.deletedOnServer && !isBack),
                )
            }
            when {
                // it got its new id while it opened, before this session followed it
                page == null && wiki.localPages.currentIdOf(documentId) != documentId -> renew(documentId, wiki)
                // a record also ends when the server has the page, and steps in between can be missing here
                page == null && last != null && wiki.localPages.isDiscarded(documentId) -> onDiscarded(documentId, wiki)
                page?.needsNewId == true -> renew(documentId, wiki)
                // the user tried it again, or the server has it: its copy may be readable now, or in the backups
                showsStoredText && last?.state != page?.state && page?.state != PageState.Rejected -> reopen()
                // the server has the page and its copy went to the backups, so the answer this document waits for never comes
                last?.state != PageState.Done && page?.state == PageState.Done && page.adoption == null &&
                    syncedDocument?.isUnregistered == true -> reopen()
                // it did not connect while it was deleted; a page that registers first waits for that
                isBack -> reconnect()
            }
        }
    }

    /** The server refused the id of the page for good: the text goes on under another one, and nothing is typed in between */
    private fun renew(documentId: String, wiki: DocumentWiki) {
        if (leavingDocument || renewalFailedOf == documentId) return
        if (!persist()) return onRenewalFailed(documentId)
        val shown = text.text.takeIf { localCopyAvailable.value }
        val typed = shown?.takeIf { it != openedText }
        leaveDocument()
        // not in [localPageJob]: opening the new id ends that one
        renewal = scope.launch {
            try {
                val newId = wiki.localPages.renew(documentId, typed, shown)
                _documentId.value = newId
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e) { "Could not give the page $documentId a new id" }
                onRenewalFailed(documentId)
                reopen()
            }
        }
    }

    private fun onRenewalFailed(documentId: String) {
        renewalFailedOf = documentId
        host.onRenewalFailed()
    }

    /** Ends the document of this session. Its copy is written, and nobody but the session wrote to it before. */
    private fun leaveDocument() {
        leavingDocument = true
        loadJob?.cancel()
        storeJob?.cancel()
        openingTimeout?.cancel()
        syncedDocument?.shutdown()
        syncedDocument = null
        text.unbind()
        localCopyAvailable.value = false
    }

    private fun onDeletedOnServer(documentId: String, wiki: DocumentWiki) {
        // the page stays with its text, as one only this device has
        if (!persist()) Timber.e { "The copy of the deleted page $documentId could not be written" }
        _state.update { old -> old.copy(deletedOnServer = true, loading = false) }
        val shown = syncedDocument?.text ?: loadedDocument?.text
        scope.launch {
            try {
                wiki.localPages.onDeletedOnServer(documentId, shown)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // the copy is there, and the next tree of the server finds it
                Timber.e(e) { "Could not note that the page $documentId was deleted" }
            }
        }
    }

    private fun onDiscarded(documentId: String, wiki: DocumentWiki) {
        if (leavingDocument) return
        leaveDocument()
        host.onDiscarded()
        scope.launch {
            try {
                wiki.localPages.dropDiscarded(documentId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e) { "Could not remove the copy of the discarded page $documentId" }
            }
        }
    }

    /**
     * The user sends a page again that the server refused, or creates one again that was deleted there
     *
     * @throws Exception when it could not be stored
     */
    suspend fun retryLocalPage() {
        val documentId = _documentId.value ?: return
        val wiki = wiki ?: return
        renewalFailedOf = null
        if (_state.value.deletedOnServer) {
            if (!persist()) throw IOException("The copy of $documentId could not be written")
            wiki.localPages.createAgain(documentId, syncedDocument?.text ?: text.text)
        } else {
            wiki.localPages.retry(documentId)
        }
    }

    suspend fun onNoticeSeen() {
        val documentId = _documentId.value ?: return
        wiki?.localPages?.onNoticeSeen(documentId)
    }

    /** The user gives up the page. The session ends when that worked. */
    suspend fun discardLocalPage(): DiscardOutcome {
        val documentId = _documentId.value ?: return DiscardOutcome.Discarded
        val wiki = wiki ?: return DiscardOutcome.Discarded
        return wiki.localPages.discard(documentId).also { if (it == DiscardOutcome.Discarded) onDiscarded(documentId, wiki) }
    }

    /**
     * What the server's item tree knows of the document. Runs in [loadJob]: without an answer it takes many seconds, and
     * another editor can need the document in between, or this one can get it back.
     *
     * @param opens whether the document only opens now
     */
    private suspend fun load(documentId: String, opens: Boolean) {
        val wiki = wiki ?: return
        val result = wiki.loadDocument(documentId) { cached ->
            if (opens) {
                // the offline version, if the server does not answer in time
                loadedDocument = cached
                showCachedDocument(cached)
            } else if (showsStoredText) {
                loadedDocument = cached
                updateTitle(cached)
                showOfflineVersionIfPossible()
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
        loadJob?.cancel()
        loadJob = scope.launch {
            host.loadWikiTree(documentId)
            load(documentId, opens = false)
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
        val kept = withContext(environment.ioDispatcher) { wiki.keptTexts(documentId) }
        if (_documentId.value == documentId) _state.update { old ->
            val newest = kept.lastOrNull()
            old.copy(
                hasKeptText = newest != null,
                keptOfDamagedCopy = newest?.ofDamagedCopy == true,
                keptTypedAt = newest?.typedAt?.let { kept.mapNotNull { text -> text.typedAt }.max() },
            )
        }
    }

    /** @return the texts the device kept for the open document, the newest first, see [State.hasKeptText] */
    suspend fun keptTexts(): List<KeptText> {
        val documentId = _documentId.value ?: return emptyList()
        val wiki = wiki ?: return emptyList()
        return withContext(environment.ioDispatcher) { wiki.keptTexts(documentId) }.sortedByDescending { it.writtenAt }
    }

    /** Deletes these [texts] of the open document, see [keptTexts]. One that was found meanwhile stays, and shows. */
    suspend fun discardKeptTexts(texts: List<KeptText>) {
        val documentId = _documentId.value ?: return
        val wiki = wiki ?: return
        withContext(environment.ioDispatcher) { wiki.discardKeptTexts(documentId, texts) }
        // it was about the same, so it would show up only now, see [State.tellsOfEarlierText]
        if (_state.value.run { hasEarlierText && !tellsOfEarlierText }) onNoticeSeen()
        loadKeptTexts(documentId)
    }

    /** Asks the server again for a document that is not on this device, or for changes it refused as too large */
    fun retry() {
        val documentId = _documentId.value ?: return
        if (showsStoredText) return reopen()
        // shows again if the server refuses them again
        _state.update { old -> old.copy(tooLargeForServer = false, notLoadable = false) }
        reconnect()
        if (documentLoadFailed) {
            documentLoadFailed = false
            loadJob?.cancel()
            loadJob = scope.launch { load(documentId, opens = false) }
        }
    }

    private fun updateTitle(document: CachedDocument?) =
        showName(document?.name ?: "", document?.title, document?.metaTitle)

    /**
     * Shows the name the newest tree has for the open document: a rename keeps its id and its connection.
     *
     * @param tree of the selected wiki. A page of another one can still be open, and ids of old pages are hashes of their
     * path: the page with its id in this tree is another one then.
     * @return whether the tree is of the wiki of the document
     */
    fun onFreshTree(tree: WikiTree): Boolean {
        if (wiki?.isSelected != true) return false
        _documentId.value?.let(tree::documentById)?.let { showName(it.name, it.title, it.metaTitle) }
        return true
    }

    private fun showName(name: String, pageTitle: String?, pageMetaTitle: String?) {
        _state.update { old -> old.copy(title = name, pageTitle = pageTitle, pageMetaTitle = pageMetaTitle) }
    }

    /**
     * Disconnects from the server (if necessary) and tries to reestablish a connection. Not for a page the server deleted.
     */
    fun reconnect() {
        if (_state.value.deletedOnServer) {
            _state.update { old -> old.copy(loading = false) }
            return
        }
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

    /** The user typed. The text is stored besides the copy, for the case that the copy can't be read later. */
    fun onTyped() {
        storeJob?.cancel()
        storeJob = scope.launch {
            delay(STORE_TEXT_DELAY_MS)
            storeTyped()
        }
    }

    /** Stores the text now if the server does not have all of it. Outlives [scope]. */
    fun storeTyped() {
        val typed = storeJob ?: return
        storeJob = null
        val documentId = syncedDocument?.documentId ?: return
        val wiki = wiki ?: return
        if (!localCopyAvailable.value || syncedDocument?.hasUnsyncedChanges != true) return
        val shown = text.text
        scope.launch(NonCancellable) {
            try {
                wiki.localPages.storeText(documentId, shown)
            } catch (e: Exception) {
                // the copy has it
                Timber.e(e) { "Could not store the text of $documentId" }
            }
        }
        typed.cancel()
    }

    fun close() {
        closed = true
        letGoOfDocument()
        environment.leave(holder)
    }
}
