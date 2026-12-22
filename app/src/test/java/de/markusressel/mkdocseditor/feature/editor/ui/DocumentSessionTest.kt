package de.markusressel.mkdocseditor.feature.editor.ui

import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPages
import de.markusressel.mkdocsrestclient.sync.automerge.UnreadableCopyException
import de.markusressel.mkdocseditor.feature.uploads.domain.UnreadableCopy
import de.markusressel.mkdocseditor.data.persistence.SavedDocumentView
import de.markusressel.mkdocseditor.feature.auth.backendConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
import de.markusressel.mkdocseditor.feature.editor.documentData
import de.markusressel.mkdocseditor.feature.editor.domain.OpenDocuments
import de.markusressel.mkdocseditor.feature.editor.domain.WikiTreeHolder
import de.markusressel.mkdocseditor.feature.editor.sectionData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.uploads.domain.PageMemory
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.DocumentNotLoadableException
import de.markusressel.mkdocsrestclient.sync.automerge.KeptText
import de.markusressel.mkdocsrestclient.sync.automerge.DocumentVersion
import de.markusressel.mkdocsrestclient.sync.automerge.SyncedDocument
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.CloseCode
import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import de.markusressel.mkdocseditor.feature.uploads.data.PageKind
import de.markusressel.mkdocseditor.feature.uploads.data.PageState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.DiscardOutcome
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPageRecords
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPageState
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.advanceTimeBy
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DocumentSessionTest {

    private class FakeDocument(
        override val documentId: String,
        override var text: String? = null,
        val listener: AutomergeDocumentSyncManager.Listener,
    ) : SyncedDocument {
        override val version: DocumentVersion? = null
        override val hasLocalCopy: Boolean get() = text != null
        override var hasUnsyncedChanges = false
        override var readOnly = false
        override var isConnected = false
        override var isUnregistered = false
        var connects = 0
        val disconnects = mutableListOf<String>()
        var persists = 0
        var shutDown = false

        override fun applyLocalEdit(base: DocumentVersion, baseText: String, splices: List<TextSplice>) = null
        override fun connect() {
            connects++
        }

        override fun disconnect(reason: String) {
            disconnects += reason
        }

        override fun onLocalViewportChanged(top: Int?, bottom: Int?) = Unit
        override val instanceIdInUse: String? = null
        override val lineage: de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage? = null
        var localColor: String? = null
        var presenceIndexes = false
        override fun onPresenceIndexesChanged(enabled: Boolean) {
            presenceIndexes = enabled
        }
        override fun onLocalColorChanged(color: String?) {
            localColor = color
        }
        override fun onLocalSelectionChanged(anchor: Int?, head: Int?) {}
        var storageFull = false
        override fun persistNow(): Boolean {
            persists++
            return !storageFull
        }

        override fun shutdown() {
            shutDown = true
        }

        /** the connection came up */
        fun connected() {
            isConnected = true
            listener.onConnectionStatusChanged(true)
        }

        /** the server sent the document */
        fun textArrived(text: String) {
            this.text = text
            listener.onTextReplaced(text)
        }

        /** the server answered a sync */
        fun serverAnswered() = listener.onServerAnswered()
    }

    private inner class FakeEnvironment(scope: TestScope) : DocumentSessionEnvironment, DocumentWiki {
        override val ioDispatcher = UnconfinedTestDispatcher(scope.testScheduler)
        override val networkChanges = MutableSharedFlow<Unit>()
        override val sessionChanges = MutableSharedFlow<Long>()

        var onCreated: (FakeDocument) -> Unit = {}
        var lastInstanceId: String? = null
        var signedIn = true
        val unauthenticated = mutableListOf<Long>()
        val serverAnswers = mutableListOf<Long>()
        var backend: BackendConfig? = backendConfig(1)
        val documents = mutableListOf<FakeDocument>()
        var localCopyText: String? = null
        var cached: CachedDocument? = null
        var loadAnswer: CompletableDeferred<DocumentLoad>? = null
        var loadCount = 0
        val cacheUpdates = mutableListOf<Pair<String, String>>()

        override val localPages = FakeRecords()

        override fun isSignedIn() = signedIn
        override val loginRequired = MutableStateFlow(false)
        override fun onUnauthenticated() {
            unauthenticated += backendId
        }

        override fun onServerAnswered() {
            serverAnswers += backendId
        }

        val tooLarge = mutableListOf<Pair<String, Boolean>>()
        override fun onTooLarge(documentId: String, tooLarge: Boolean) {
            this.tooLarge += documentId to tooLarge
        }

        override val backendId get() = backend!!.id
        override val bound = null
        override val pages = object : PageMemory by NoPageMemory {
            override suspend fun saveText(documentId: String, text: String, modtime: Long?) {
                cacheUpdates += documentId to text
            }
        }

        override val isSelected get() = selected == null

        /** the wiki the user selected meanwhile, if another one */
        var selected: DocumentWiki? = null

        override suspend fun currentWiki(): DocumentWiki? = selected ?: this.takeIf { backend != null }

        override fun createSyncedDocument(
            documentId: String,
            listener: AutomergeDocumentSyncManager.Listener,
            instanceId: String,
        ): SyncedDocument = if (failingReads > 0) {
            failingReads--
            throw UnreadableCopyException(documentId, damaged = true, java.io.IOException("no JSON"))
        } else FakeDocument(documentId, localCopyText, listener).also {
            lastInstanceId = instanceId
            onCreated(it)
            documents += it
        }

        /** how often the copy still can't be read */
        var failingReads = 0

        var openDocument: String? = null
        override suspend fun take(wiki: DocumentWiki, documentId: String, holder: OpenDocuments.Holder) {
            openDocument = documentId
        }

        override fun nextShown() = 1L

        override fun has(wiki: DocumentWiki, documentId: String, holder: OpenDocuments.Holder) = openDocument == documentId

        override fun leave(holder: OpenDocuments.Holder) {
            openDocument = null
        }

        val kept = mutableMapOf<String, List<KeptText>>()

        override fun keptTexts(documentId: String) = kept[documentId].orEmpty()

        override fun discardKeptTexts(documentId: String, texts: List<KeptText>) {
            val remaining = keptTexts(documentId) - texts.toSet()
            if (remaining.isEmpty()) kept.remove(documentId) else kept[documentId] = remaining
        }

        override suspend fun loadDocument(documentId: String, onCached: (CachedDocument?) -> Unit): DocumentLoad {
            loadCount++
            onCached(cached)
            return loadAnswer?.await() ?: DocumentLoad(cached)
        }
    }

    /** the records of the pages the server does not have, in memory */
    private class FakeRecords : LocalPageRecords {
        val pages = MutableStateFlow<Map<String, StagedPage>>(emptyMap())
        val current = mutableMapOf<String, String>()
        val calls = mutableListOf<String>()
        var renewalFails = false
        var discardOutcome: DiscardOutcome = DiscardOutcome.Discarded

        fun put(page: StagedPage) = pages.update { it + (page.id to page) }

        /** holds back the lookups after the two of opening the document */
        var lookup: CompletableDeferred<Unit>? = null
        private var lookups = 0

        override suspend fun currentIdOf(id: String): String {
            if (++lookups > 2) lookup?.await()
            return current[id] ?: id
        }

        override fun observe(id: String) = pages.map { it[id] }.distinctUntilChanged()

        val typed = mutableListOf<String?>()
        val shown = mutableListOf<String?>()
        var unreadable: (String) -> UnreadableCopy = { UnreadableCopy.Readable }

        /** the texts stored besides the copies */
        val stored = mutableListOf<Pair<String, String>>()

        override suspend fun onUnreadable(id: String): UnreadableCopy {
            calls += "unreadable $id"
            return unreadable(id)
        }

        override suspend fun storeText(id: String, text: String) {
            stored += id to text
        }

        override suspend fun renew(id: String, typed: String?, shown: String?): String {
            calls += "renew $id"
            this.shown += shown
            this.typed += typed
            current[id]?.let { return it }
            if (renewalFails) throw java.io.IOException("disk full")
            val old = pages.value.getValue(id)
            current[id] = "$id-new"
            pages.update { it - id + ("$id-new" to StagedPage("$id-new", old.owner, old.kind, old.path)) }
            return "$id-new"
        }

        override suspend fun onDeletedOnServer(id: String, text: String?) {
            calls += "deleted $id: $text"
        }

        override suspend fun retry(id: String) {
            calls += "retry $id"
        }

        override suspend fun createAgain(id: String, text: String) {
            calls += "create $id again: $text"
            put(localPage(id, PageState.Rejected, ReservationReason.ID_EXISTS))
        }

        override suspend fun discard(id: String): DiscardOutcome {
            calls += "discard $id"
            if (discardOutcome == DiscardOutcome.Discarded) {
                given += id
                pages.update { it - id }
            }
            return discardOutcome
        }

        val given = mutableSetOf<String>()

        override suspend fun isDiscarded(id: String) = id in given

        override suspend fun onNoticeSeen(id: String) {
            calls += "seen $id"
            pages.update { it + (id to it.getValue(id).copy(earlierTextNotice = false)) }
        }

        override suspend fun dropDiscarded(id: String) {
            calls += "drop $id"
        }
    }

    private object NoPageMemory : PageMemory {
        override suspend fun saveText(documentId: String, text: String, modtime: Long?) = Unit
        override suspend fun saveEditorState(documentId: String, text: String, selection: Int) = Unit
        override suspend fun splitRatio(documentId: String): Float? = null
        override suspend fun saveSplitRatio(documentId: String, ratio: Float) = Unit
        override suspend fun view(documentId: String): SavedDocumentView? = null
        override suspend fun saveView(documentId: String, view: SavedDocumentView) = Unit
    }

    private class FakeHost : DocumentSession.Host {
        val treesLoaded = mutableListOf<String>()
        var backendGone = false
        var offlineVersions = 0
        var readOnly = 0
        var remoteChanges = 0

        override suspend fun loadWikiTree(documentId: String) {
            treesLoaded += documentId
        }

        override suspend fun onBackendGone() {
            backendGone = true
        }

        override fun onOfflineVersionShown() {
            offlineVersions++
        }

        override fun onReadOnly() {
            readOnly++
        }

        override fun onRemoteChange() {
            remoteChanges++
        }

        var discarded = 0
        var renewalsFailed = 0

        override fun onDiscarded() {
            discarded++
        }

        override fun onRenewalFailed() {
            renewalsFailed++
        }

        var copiesLost = 0

        override fun onCopyLost() {
            copiesLost++
        }
    }

    private inner class Fixture(scope: TestScope) {
        val environment = FakeEnvironment(scope)
        val host = FakeHost()
        val text = EditorTextController(editModeActive = { false })
        val session = DocumentSession(scope.backgroundScope, text, environment, host, instanceId = "instance")
        val document get() = environment.documents.last()
        val fieldText get() = text.text
        val state get() = session.state.value
    }

    /** the user types */
    private fun Fixture.type(text: String) {
        document.text = text
        document.hasUnsyncedChanges = true
        this.text.onTextReplaced()
        session.onTyped()
    }

    private fun test(block: suspend TestScope.(Fixture) -> Unit) = runTest(UnconfinedTestDispatcher()) {
        block(Fixture(this))
    }

    private fun Fixture.open(documentId: String = "page") {
        session.start()
        session.setDocument(documentId)
    }

    @Test
    fun `opening connects right away, without waiting for the item tree`() = test { f ->
        f.environment.loadAnswer = CompletableDeferred()
        f.open()
        assertEquals(1, f.document.connects)
        assertTrue(f.state.loading)
        assertEquals("page", f.state.documentId)
        assertEquals(listOf("page"), f.host.treesLoaded)
    }

    @Test
    fun `a document opens as the instance of the editor, with the color chosen before`() = test { f ->
        f.session.onLocalColorChanged("#112233")
        f.open()
        assertEquals("instance", f.environment.lastInstanceId)
        assertEquals("#112233", f.document.localColor)

        f.session.onLocalColorChanged(null)
        assertNull(f.document.localColor)
    }

    @Test
    fun `a server that takes indexes before the document opens gets them once it is open`() = test { f ->
        f.session.onPresenceIndexesChanged(true)
        f.open()
        assertTrue(f.document.presenceIndexes)

        f.session.onPresenceIndexesChanged(false)
        assertFalse(f.document.presenceIndexes)
    }

    @Test
    fun `the cached text and title show while the document loads, but can not be edited`() = test { f ->
        f.environment.cached = CachedDocument("Title", "cached text")
        f.environment.loadAnswer = CompletableDeferred()
        f.open()
        assertEquals("cached text", f.fieldText)
        assertEquals("Title", f.state.title)
        assertFalse(f.session.editable.value)
    }

    @Test
    fun `the text of the server replaces the cached text, ends the loading and allows editing`() = test { f ->
        f.environment.cached = CachedDocument("Title", "cached text")
        f.open()
        f.document.connected()
        assertTrue(f.state.loading, "connected, but the text is still on its way")

        f.document.textArrived("server text")

        assertEquals("server text", f.fieldText)
        assertFalse(f.state.loading)
        assertTrue(f.session.editable.value)
        assertEquals(listOf("page" to "server text"), f.environment.cacheUpdates)
    }

    @Test
    fun `an answer of the server to the document sync counts as the last sync with its backend`() = test { f ->
        f.environment.backend = backendConfig(7)
        f.open()
        f.document.connected()
        assertEquals(emptyList(), f.environment.serverAnswers, "connected, but no answer yet")

        f.document.serverAnswered()

        assertEquals(listOf(7L), f.environment.serverAnswers)
    }

    @Test
    fun `waiting for the connection shows no loading when a local copy is shown`() = test { f ->
        f.environment.localCopyText = "my offline edits"
        f.open()
        assertTrue(f.state.loading)
        assertFalse(f.session.showsLoading.value)
    }

    @Test
    fun `waiting for the connection shows the loading without a local copy`() = test { f ->
        f.open()
        assertTrue(f.session.showsLoading.value)
    }

    @Test
    fun `a local copy wins over the cached text and can be edited right away`() = test { f ->
        f.environment.localCopyText = "my offline edits"
        f.environment.cached = CachedDocument("Title", "cached text")
        f.open()
        assertEquals("my offline edits", f.fieldText)
        assertTrue(f.session.editable.value)

        f.document.connected()
        assertFalse(f.state.loading, "with a local copy, the connection is all it waits for")
    }

    private fun TestScope.waitForFailedOpening(f: Fixture) = backgroundScope.launch { f.session.openingFailures.first() }

    @Test
    fun `opening has not failed before it starts or while it connects`() = test { f ->
        val failed = waitForFailedOpening(f)
        assertFalse(failed.isCompleted)

        f.open()
        assertFalse(failed.isCompleted)
    }

    @Test
    fun `opening fails with a failed connection`() = test { f ->
        val failed = waitForFailedOpening(f)
        f.open()

        f.document.listener.onConnectionStatusChanged(false, 1006)
        assertTrue(failed.isCompleted)
    }

    @Test
    fun `opening has not failed while the text is on its way after connecting, or when it arrives`() = test { f ->
        val failed = waitForFailedOpening(f)
        f.open()

        f.document.connected()
        assertFalse(failed.isCompleted)

        f.document.textArrived("server text")
        assertFalse(failed.isCompleted)
    }

    @Test
    fun `opening fails when there is neither a connection nor a text`() = test { f ->
        f.environment.loadAnswer = CompletableDeferred(DocumentLoad(null, IOException("no server")))
        val failed = waitForFailedOpening(f)
        f.open()

        assertTrue(failed.isCompleted)
    }

    @Test
    fun `a failed connection ends the loading`() = test { f ->
        f.open()
        f.document.listener.onConnectionStatusChanged(false, 1006)
        assertFalse(f.state.loading)
        assertEquals(ConnectionStatus(false, 1006), f.session.connectionStatus.value)
    }

    @Test
    fun `a failed load without a connection falls back to the cache, the connection ends that`() = test { f ->
        f.environment.cached = CachedDocument("Title", "cached text")
        f.environment.loadAnswer = CompletableDeferred(DocumentLoad(f.environment.cached, IOException("no server")))
        f.open()
        assertEquals(1, f.host.offlineVersions)
        assertEquals(1, f.environment.loadCount)

        f.environment.loadAnswer = null
        f.document.connected()

        assertEquals(2, f.environment.loadCount, "catches up on what is missing")
        assertEquals(1, f.document.connects, "the connection stays")
    }

    @Test
    fun `without a connection and a text it says so, until the text arrives`() = test { f ->
        f.environment.loadAnswer = CompletableDeferred(DocumentLoad(null, IOException("no server")))
        f.open()
        assertTrue(f.state.noOfflineVersion)
        assertEquals(0, f.host.offlineVersions)

        f.document.connected()
        f.document.textArrived("server text")
        assertFalse(f.state.noOfflineVersion)
    }

    @Test
    fun `a failed load without a connection ends the loading, while the connection keeps trying`() = test { f ->
        f.environment.loadAnswer = CompletableDeferred(DocumentLoad(null, IOException("no server")))
        f.open()
        assertTrue(f.state.noOfflineVersion)
        assertFalse(f.session.showsLoading.value)
        assertTrue(f.document.disconnects.isEmpty())
    }

    @Test
    fun `without a local copy, opening stops waiting for a server that does not answer`() = test { f ->
        f.environment.loadAnswer = CompletableDeferred()
        f.open()
        advanceTimeBy(OPENING_TIMEOUT_MS - 1)
        assertTrue(f.session.showsLoading.value)
        assertFalse(f.state.noOfflineVersion)

        advanceTimeBy(2)
        assertFalse(f.session.showsLoading.value)
        assertTrue(f.state.noOfflineVersion)
        assertTrue(f.document.disconnects.isEmpty(), "the connection keeps trying")

        f.document.connected()
        f.document.textArrived("server text")
        assertFalse(f.state.noOfflineVersion)
        assertEquals("server text", f.fieldText)
    }

    @Test
    fun `a server that does not answer brings up the cached text as the offline version`() = test { f ->
        f.environment.cached = CachedDocument("Title", "cached text")
        f.environment.loadAnswer = CompletableDeferred()
        f.open()
        advanceTimeBy(OPENING_TIMEOUT_MS + 1)
        assertFalse(f.session.showsLoading.value)
        assertFalse(f.state.noOfflineVersion)
        assertEquals(1, f.host.offlineVersions)
        assertEquals("cached text", f.fieldText)
    }

    @Test
    fun `a connection in time keeps the loading until the text arrives`() = test { f ->
        f.environment.loadAnswer = CompletableDeferred()
        f.open()
        f.document.connected()
        advanceTimeBy(OPENING_TIMEOUT_MS + 1)
        assertTrue(f.session.showsLoading.value)
        assertFalse(f.state.noOfflineVersion)
    }

    @Test
    fun `retrying asks the server again, and stops waiting again`() = test { f ->
        f.environment.loadAnswer = CompletableDeferred(DocumentLoad(null, IOException("no server")))
        f.open()
        assertTrue(f.state.noOfflineVersion)

        // the server takes its time to answer this time
        f.environment.loadAnswer = CompletableDeferred()
        f.session.retry()
        assertEquals(2, f.document.connects)
        assertEquals(2, f.environment.loadCount)
        assertTrue(f.session.showsLoading.value)

        advanceTimeBy(OPENING_TIMEOUT_MS + 1)
        assertFalse(f.session.showsLoading.value)
        assertTrue(f.state.noOfflineVersion)
    }

    @Test
    fun `the notices of a document do not carry over to the next one`() = test { f ->
        f.open("one")
        f.document.listener.onDocumentDeleted()
        assertTrue(f.state.deletedOnServer)

        f.session.setDocument("two")
        assertFalse(f.state.deletedOnServer)
    }

    @Test
    fun `a failed load with a connection is no offline state`() = test { f ->
        val answer = CompletableDeferred<DocumentLoad>()
        f.environment.loadAnswer = answer
        f.open()
        f.document.connected()

        answer.complete(DocumentLoad(null, IOException("hiccup")))

        assertEquals(0, f.host.offlineVersions)
    }

    @Test
    fun `a moved document keeps its connection and shows its new name`() = test { f ->
        f.environment.cached = CachedDocument("page.md", "text", title = "Page")
        f.open()
        f.document.connected()

        val renamed = sectionData("root", documents = listOf(documentData("page").copy(name = "renamed", title = "Renamed")))
        val holder = WikiTreeHolder(cached = { renamed }, fresh = { renamed })
        holder.follow(flowOf(Unit)) { f.session.onFreshTree(it) }

        assertEquals("renamed", f.state.title)
        assertEquals("Renamed", f.state.pageTitle)
        assertEquals(1, f.environment.documents.size)
        assertEquals(1, f.document.connects)
        assertFalse(f.document.shutDown)
    }

    @Test
    fun `an open page does not take the name of the page with its id in another wiki`() = test { f ->
        f.environment.cached = CachedDocument("index", "text", title = "Home of A")
        f.open()
        f.environment.selected = f.environment

        val ofOther = f.session.onFreshTree(WikiTree(sectionData("root", documents = listOf(documentData("page").copy(title = "Home of B")))))

        assertFalse(ofOther)
        assertEquals("Home of A", f.state.pageTitle)
    }

    @Test
    fun `another document ends the connection of the old one`() = test { f ->
        f.open("one")
        val first = f.document
        f.session.setDocument("two")
        assertTrue(first.shutDown)
        assertEquals("two", f.document.documentId)
        assertEquals(2, f.environment.documents.size)
    }

    @Test
    fun `without a backend the editor closes`() = test { f ->
        f.environment.backend = null
        f.open()
        assertTrue(f.host.backendGone)
        assertTrue(f.environment.documents.isEmpty())
    }

    @Test
    fun `a refused session tells the auth layer, and signing in reconnects`() = test { f ->
        f.open()
        f.document.listener.onConnectionStatusChanged(false, CloseCode.UNAUTHORIZED)
        assertEquals(listOf(1L), f.environment.unauthenticated)
        assertTrue(f.session.connectionStatus.value!!.isAuthenticationFailure)

        f.environment.sessionChanges.emit(99)
        assertEquals(1, f.document.connects, "another backend")

        f.environment.sessionChanges.emit(1)
        assertEquals(2, f.document.connects)
    }

    @Test
    fun `signing in does not reconnect an open connection`() = test { f ->
        f.open()
        f.document.connected()
        f.environment.sessionChanges.emit(1)
        assertEquals(1, f.document.connects)
    }

    @Test
    fun `the icon follows the connection, but ignores a short interruption`() = test { f ->
        assertNull(f.session.connectionIndicator.value)
        f.open()
        advanceTimeBy(1_000)
        assertNull(f.session.connectionIndicator.value, "still connecting")
        advanceTimeBy(2_000)
        assertEquals(ConnectionIndicator.NotConnected, f.session.connectionIndicator.value)

        f.document.connected()
        assertEquals(ConnectionIndicator.Connected, f.session.connectionIndicator.value)

        f.document.listener.onConnectionStatusChanged(false)
        advanceTimeBy(1_000)
        f.document.connected()
        advanceTimeBy(5_000)
        assertEquals(ConnectionIndicator.Connected, f.session.connectionIndicator.value)
    }

    @Test
    fun `the icon shows changes that stay unsynced, but not a change on its way`() = test { f ->
        f.open()
        f.document.connected()
        assertEquals(ConnectionIndicator.Connected, f.session.connectionIndicator.value)

        f.document.listener.onUnsyncedChangesChanged(true)
        advanceTimeBy(1_000)
        f.document.listener.onUnsyncedChangesChanged(false)
        advanceTimeBy(5_000)
        assertEquals(ConnectionIndicator.Connected, f.session.connectionIndicator.value)

        f.document.listener.onUnsyncedChangesChanged(true)
        advanceTimeBy(3_000)
        assertEquals(ConnectionIndicator.UnsyncedChanges, f.session.connectionIndicator.value)
    }

    @Test
    fun `a local copy with unsynced changes shows that when opening, the next document does not`() = test { f ->
        f.environment.onCreated = { it.hasUnsyncedChanges = true }
        f.open("one")
        advanceTimeBy(3_000)
        assertEquals(ConnectionIndicator.UnsyncedChanges, f.session.connectionIndicator.value)

        f.environment.onCreated = {}
        f.session.setDocument("two")
        advanceTimeBy(3_000)
        assertEquals(ConnectionIndicator.NotConnected, f.session.connectionIndicator.value)
    }

    @Test
    fun `a new network reconnects right away`() = test { f ->
        f.open()
        val connects = f.document.connects

        f.environment.networkChanges.emit(Unit)
        assertEquals(connects + 1, f.document.connects)
    }

    @Test
    fun `a new network leaves alone what is connected or signed out`() = test { f ->
        f.open()
        val document = f.document
        val connects = document.connects

        document.connected()
        f.environment.networkChanges.emit(Unit)
        assertEquals(connects, document.connects, "connected")

        document.isConnected = false
        document.listener.onConnectionStatusChanged(false, CloseCode.UNAUTHORIZED)
        f.environment.networkChanges.emit(Unit)
        assertEquals(connects, document.connects, "signed out")
    }

    @Test
    fun `coming back to the foreground reconnects right away, unless connected or signed out`() = test { f ->
        f.open()
        val document = f.document
        val connects = document.connects

        f.session.onForeground()
        assertEquals(connects + 1, document.connects, "not connected")

        document.connected()
        f.session.onForeground()
        assertEquals(connects + 1, document.connects, "connected")

        document.isConnected = false
        document.listener.onConnectionStatusChanged(false, CloseCode.UNAUTHORIZED)
        f.session.onForeground()
        assertEquals(connects + 1, document.connects, "signed out")
    }

    @Test
    fun `changes refused as too large are kept and shown, and nothing but the user reconnects`() = test { f ->
        f.environment.localCopyText = "big"
        f.open()
        val document = f.document
        val connects = document.connects

        document.listener.onConnectionStatusChanged(false, CloseCode.TOO_LARGE)
        assertTrue(f.state.tooLargeForServer)
        assertEquals(listOf("page" to true), f.environment.tooLarge)
        assertEquals("big", f.fieldText, "the local copy stays")

        f.environment.networkChanges.emit(Unit)
        f.session.onForeground()
        f.environment.sessionChanges.emit(1)
        assertEquals(connects, document.connects, "no automatic reconnect")

        f.session.retry()
        assertEquals(connects + 1, document.connects)
        assertFalse(f.state.tooLargeForServer, "until the server refuses them again")
    }

    @Test
    fun `the icon shows changes refused as too large at once, until the user tries again`() = test { f ->
        f.open()
        f.document.listener.onConnectionStatusChanged(false, CloseCode.TOO_LARGE)
        assertEquals(ConnectionIndicator.TooLarge, f.session.connectionIndicator.value)

        f.session.retry()
        advanceTimeBy(3_000)
        assertEquals(ConnectionIndicator.NotConnected, f.session.connectionIndicator.value)
    }

    @Test
    fun `changes the server takes after all end the too large state`() = test { f ->
        f.open()
        f.document.listener.onConnectionStatusChanged(false, CloseCode.TOO_LARGE)
        f.session.retry()
        f.document.connected()
        f.document.listener.onUnsyncedChangesChanged(false)
        assertFalse(f.state.tooLargeForServer)
        assertEquals(listOf("page" to true, "page" to false), f.environment.tooLarge)
    }

    @Test
    fun `a kept text of the page shows when it opens, also one kept while it is open, until the user discards it`() = test { f ->
        f.environment.kept["page"] = listOf(KeptText("page", "kept before", keptAt = 1))
        f.open()
        assertTrue(f.state.hasKeptText)
        assertEquals(listOf("kept before"), f.session.keptTexts().map { it.text })

        f.session.discardKeptTexts(f.session.keptTexts())
        assertFalse(f.state.hasKeptText)
        assertTrue(f.environment.kept.isEmpty())

        // a new epoch without a base, while the page is open
        f.environment.kept["page"] = listOf(KeptText("page", "kept now", keptAt = 2))
        f.document.listener.onLocalEditsKeptAside()
        assertTrue(f.state.hasKeptText)
    }

    @Test
    fun `a document the manager gave up loading is shown, and only the user tries again`() = test { f ->
        f.open()
        val document = f.document
        val connects = document.connects

        document.listener.onConnectionStatusChanged(false, null, DocumentNotLoadableException(IllegalStateException("broken")))
        assertTrue(f.state.notLoadable)
        f.environment.networkChanges.emit(Unit)
        f.session.onForeground()
        assertEquals(connects, document.connects, "no automatic reconnect")

        f.session.retry()
        assertEquals(connects + 1, document.connects)
        assertFalse(f.state.notLoadable)
    }

    @Test
    fun `another document starts without the too large state`() = test { f ->
        f.open("one")
        f.document.listener.onConnectionStatusChanged(false, CloseCode.TOO_LARGE)
        f.session.setDocument("two")
        assertFalse(f.state.tooLargeForServer)
    }

    @Test
    fun `a new network without a document does nothing`() = test { f ->
        f.session.start()
        f.environment.networkChanges.emit(Unit)
        assertEquals(0, f.environment.documents.size)
    }

    @Test
    fun `a read-only document can not be edited, until the role changes back`() = test { f ->
        f.open()
        f.document.textArrived("text")
        assertTrue(f.session.editable.value)

        f.document.listener.onReadOnlyChanged(true)
        assertFalse(f.session.editable.value)

        f.document.listener.onReadOnlyChanged(false)
        assertTrue(f.session.editable.value)
    }

    @Test
    fun `read-only, remote changes and deletion reach the host and the state`() = test { f ->
        f.open()
        f.document.textArrived("text")
        f.document.listener.onReadOnlyChanged(true)
        assertEquals(1, f.host.readOnly)

        f.document.text = "text!"
        f.document.listener.onRemoteChange("text!", emptyList(), author = null)
        assertEquals(1, f.host.remoteChanges)
        assertEquals("text!", f.text.text)

        assertFalse(f.state.deletedOnServer)
        f.document.listener.onDocumentDeleted()
        assertTrue(f.state.deletedOnServer)
    }

    @Test
    fun `the open document changes after the old one wrote its copy`() = test { f ->
        f.open("one")
        assertEquals("one", f.environment.openDocument)
        val first = f.document

        f.session.setDocument("two")
        assertTrue(first.shutDown)
        assertEquals("two", f.environment.openDocument)

        f.session.close()
        assertTrue(f.document.shutDown)
        assertNull(f.environment.openDocument)
    }

    @Test
    fun `closing shuts the document down, persisting writes it`() = test { f ->
        f.open()
        f.session.persist()
        assertEquals(1, f.document.persists)
        f.session.close()
        assertTrue(f.document.shutDown)
    }

    @Test
    fun `persisting only fails with edits the server does not have`() = test { f ->
        assertTrue(f.session.persist(), "nothing is open")
        f.open()
        f.document.storageFull = true
        assertTrue(f.session.persist())
        f.document.hasUnsyncedChanges = true
        assertFalse(f.session.persist())
        f.document.storageFull = false
        assertTrue(f.session.persist())
    }

    @Test
    fun `a document stays with its wiki when another one is selected while it is open`() = test { f ->
        f.open()
        val other = FakeEnvironment(this).apply { backend = backendConfig(2) }
        f.environment.selected = other
        f.document.connected()
        f.document.textArrived("server text")
        f.document.serverAnswered()

        // the network changes: it connects again
        f.environment.networkChanges.emit(Unit)

        assertEquals(1L, f.session.wiki?.backendId)
        assertEquals(listOf("page" to "server text"), f.environment.cacheUpdates)
        assertEquals(listOf(1L), f.environment.serverAnswers)
        assertTrue(other.cacheUpdates.isEmpty())
        assertTrue(other.documents.isEmpty())
    }

    @Test
    fun `a page that got another id opens under that one`() = test { f ->
        f.environment.localPages.current["old"] = "new"

        f.open("old")
        advanceUntilIdle()

        assertEquals(listOf("new"), f.environment.documents.map { it.documentId })
        assertEquals("new", f.session.state.value.documentId)
    }

    @Test
    fun `a page whose id the server refused goes on under a new one with its last edits written`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.localPages.put(localPage("page"))
        f.open("page")
        advanceUntilIdle()
        val before = f.environment.documents.single()
        assertEquals(LocalPageState.Waiting, f.session.state.value.localState)

        f.environment.localPages.put(localPage("page", PageState.Rejected, ReservationReason.ID_EXISTS))
        advanceUntilIdle()

        assertTrue(before.persists > 0 && before.shutDown)
        assertEquals(listOf("page", "page-new"), f.environment.documents.map { it.documentId })
        assertEquals("page-new", f.session.documentId.value)
        assertEquals(1, f.environment.localPages.calls.count { it.startsWith("renew") })
    }

    @Test
    fun `a page that got its new id while it opened goes on there, with what was typed`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.localPages.lookup = CompletableDeferred()
        f.open("page")
        advanceUntilIdle()
        val before = f.environment.documents.single()
        before.text = "my text, typed"
        before.listener.onTextReplaced("my text, typed")

        f.environment.localPages.current["page"] = "page-new"
        f.environment.localPages.put(localPage("page-new"))
        f.environment.localPages.lookup!!.complete(Unit)
        advanceUntilIdle()

        assertTrue(before.shutDown)
        assertEquals("page-new", f.session.documentId.value)
        assertEquals(listOf<String?>("my text, typed"), f.environment.localPages.typed)
        assertEquals(listOf<String?>("my text, typed"), f.environment.localPages.shown)
        assertEquals(0, f.host.discarded)
    }

    @Test
    fun `a page that could not get its new id opens again and waits for the user`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.localPages.renewalFails = true
        f.environment.localPages.put(localPage("page", PageState.Rejected, ReservationReason.ID_EXISTS))

        f.open("page")
        advanceUntilIdle()

        assertEquals(1, f.host.renewalsFailed)
        assertEquals(1, f.environment.localPages.calls.size, "it does not try for ever")
        assertEquals(2, f.environment.documents.size)
        assertTrue(f.session.editable.value)

        f.environment.localPages.renewalFails = false
        f.session.retryLocalPage()
        assertEquals("retry page", f.environment.localPages.calls.last())
    }

    @Test
    fun `a page that can not be written keeps its document instead of getting a new id`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.onCreated = {
            it.hasUnsyncedChanges = true
            it.storageFull = true
        }
        f.environment.localPages.put(localPage("page", PageState.Rejected, ReservationReason.ID_EXISTS))

        f.open("page")
        advanceUntilIdle()

        assertEquals(1, f.host.renewalsFailed)
        assertFalse(f.environment.documents.single().shutDown)
        assertTrue(f.environment.localPages.calls.isEmpty())
    }

    @Test
    fun `a page deleted on the server is noted, read only, and can be created again`() = test { f ->
        f.environment.localCopyText = "my text"
        f.open("page")
        advanceUntilIdle()
        assertTrue(f.session.editable.value)

        f.environment.documents.single().listener.onDocumentDeleted()
        advanceUntilIdle()

        assertTrue(f.session.state.value.deletedOnServer)
        assertFalse(f.session.editable.value)
        val connects = f.environment.documents.single().connects
        f.environment.networkChanges.emit(Unit)
        advanceUntilIdle()
        assertEquals(connects, f.environment.documents.single().connects, "the server would only say the same again")

        f.session.retryLocalPage()
        advanceUntilIdle()
        assertEquals(listOf("deleted page: my text", "create page again: my text", "renew page"), f.environment.localPages.calls)
        assertEquals("page-new", f.session.documentId.value)
        assertFalse(f.session.state.value.deletedOnServer)
        assertTrue(f.session.editable.value)
    }

    @Test
    fun `the screen asking for the id from before again keeps the open document`() = test { f ->
        f.environment.localCopyText = "my text"
        f.open("page")
        f.environment.documents.single().listener.onDocumentDeleted()
        f.session.retryLocalPage()
        advanceUntilIdle()
        assertEquals("page-new", f.session.documentId.value)

        // after a rotation, or back from a screen on top
        f.session.setDocument("page")
        advanceUntilIdle()

        assertEquals("page-new", f.session.documentId.value)
        assertEquals(listOf("page", "page-new"), f.environment.documents.map { it.documentId })
        assertFalse(f.environment.documents.last().shutDown)
        assertTrue(f.session.editable.value)
    }

    @Test
    fun `a page known as deleted does not connect, and does not promise to sync`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.onCreated = { it.hasUnsyncedChanges = true }
        f.environment.localPages.put(localPage("page", PageState.Rejected, ReservationReason.PAGE_DELETED))

        f.open("page")
        advanceTimeBy(3_000)
        f.session.reconnect()

        assertEquals(0, f.environment.documents.single().connects)
        assertEquals(ConnectionIndicator.NotConnected, f.session.connectionIndicator.value)
        assertFalse(f.session.state.value.loading)
    }

    @Test
    fun `a refused page does not promise to sync`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.onCreated = { it.hasUnsyncedChanges = true }
        f.environment.localPages.put(localPage("page", PageState.Rejected, ReservationReason.BLOCKED))

        f.open("page")
        advanceTimeBy(3_000)

        assertEquals(ConnectionIndicator.NotConnected, f.session.connectionIndicator.value)
    }

    @Test
    fun `a page given up on another screen closes without leaving its copy`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.localPages.put(localPage("page", PageState.Rejected, ReservationReason.BLOCKED))
        f.open("page")
        advanceUntilIdle()
        assertEquals(ReservationReason.BLOCKED, f.session.state.value.refusal?.reason)

        f.environment.localPages.discard("page")
        advanceUntilIdle()

        assertTrue(f.environment.documents.single().shutDown)
        assertEquals(1, f.host.discarded)
        assertEquals("drop page", f.environment.localPages.calls.last())
    }

    @Test
    fun `a page that can not be given up yet stays open`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.localPages.put(localPage("page"))
        f.environment.localPages.discardOutcome = DiscardOutcome.NeedsConnection
        f.open("page")
        advanceUntilIdle()

        assertEquals(DiscardOutcome.NeedsConnection, f.session.discardLocalPage())
        advanceUntilIdle()

        assertFalse(f.environment.documents.single().shutDown)
        assertEquals(0, f.host.discarded)
    }

    @Test
    fun `the record of a page the server took ends without closing the page`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.localPages.put(localPage("page"))
        f.open("page")
        advanceUntilIdle()

        f.environment.localPages.put(localPage("page", PageState.Done))
        advanceUntilIdle()
        f.environment.localPages.pages.value = emptyMap()
        advanceUntilIdle()

        assertNull(f.session.state.value.localState)
        assertEquals(0, f.host.discarded)
        assertFalse(f.environment.documents.single().shutDown)
    }

    @Test
    fun `a deleted page that registers again connects once the server has it`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.localPages.put(localPage("page", PageState.Rejected, ReservationReason.PAGE_DELETED))
        f.open("page")
        advanceUntilIdle()
        assertTrue(f.state.deletedOnServer)
        val before = f.document.connects

        f.environment.localPages.put(localPage("page"))
        advanceUntilIdle()
        f.environment.localPages.put(localPage("page", PageState.Done))
        advanceUntilIdle()

        assertFalse(f.state.deletedOnServer)
        assertTrue(f.session.editable.value)
        assertTrue(f.document.connects > before)
    }

    @Test
    fun `a record that is gone does not mean that the user gave the page up`() {
        listOf(ReservationReason.PAGE_DELETED, ReservationReason.BLOCKED, null).forEach { reason ->
            test { f ->
                f.environment.localCopyText = "my text"
                f.environment.localPages.put(localPage("page", if (reason == null) PageState.Staged else PageState.Rejected, reason))
                f.open("page")
                advanceUntilIdle()
                val before = f.document.connects

                // the server has it, and what came in between was missed
                f.environment.localPages.pages.value = emptyMap()
                advanceUntilIdle()

                assertFalse(f.document.shutDown, "$reason")
                assertFalse(f.state.deletedOnServer)
                if (reason == ReservationReason.PAGE_DELETED) assertTrue(f.document.connects > before)
                assertEquals(0, f.host.discarded)
                assertTrue(f.environment.localPages.calls.none { it.startsWith("drop") })
            }
        }
    }

    @Test
    fun `an open page tells that it goes on with an earlier text, until the user has seen it`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.localPages.put(localPage("page").copy(earlierTextNotice = true))
        f.open("page")
        advanceUntilIdle()
        assertTrue(f.state.hasEarlierText)

        f.session.onNoticeSeen()
        advanceUntilIdle()
        assertFalse(f.state.hasEarlierText)
    }

    @Test
    fun `a text that got lost earlier says when it was typed`() = test { f ->
        f.environment.localCopyText = "text of the server"
        f.environment.kept["page"] = listOf(
            KeptText("page", "newest text", keptAt = 9, typedAt = 5), KeptText("page", "older text", keptAt = 9, typedAt = 3),
        )
        f.open("page")
        advanceUntilIdle()
        assertTrue(f.state.hasKeptText)
        assertEquals(5L, f.state.keptTypedAt, "the newest of them")

        f.environment.kept["page"] = listOf(3L, 5, 4).map { KeptText("page", "typed at $it", keptAt = 9, typedAt = it) } +
            KeptText("page", "kept at 6", keptAt = 6)
        assertEquals(listOf("kept at 6", "typed at 5", "typed at 4", "typed at 3"), f.session.keptTexts().map { it.text })
    }

    @Test
    fun `a text found while the user was asked about the others stays, and the banner is about it`() = test { f ->
        val known = KeptText("page", "known", keptAt = 9, typedAt = 5)
        f.environment.kept["page"] = listOf(known)
        f.open()
        val asked = f.session.keptTexts()

        f.environment.kept["page"] = listOf(known, KeptText("page", "found meanwhile", keptAt = 9, typedAt = 3))
        f.session.discardKeptTexts(asked)

        assertEquals(listOf("found meanwhile"), f.session.keptTexts().map { it.text })
        assertTrue(f.state.hasKeptText)
        assertEquals(3L, f.state.keptTypedAt)
    }

    @Test
    fun `the kept text of a damaged copy tells of the earlier text as well, also once it is discarded`() = test { f ->
        f.environment.localCopyText = "text of the server"
        f.environment.localPages.put(localPage("page").copy(state = PageState.Done, earlierTextNotice = true))
        f.environment.kept["page"] = listOf(KeptText("page", "my text", 1, null, ofDamagedCopy = true))
        f.open("page")
        advanceUntilIdle()
        assertTrue(f.state.hasKeptText)
        assertFalse(f.state.tellsOfEarlierText)

        f.session.discardKeptTexts(f.session.keptTexts())
        advanceUntilIdle()

        assertFalse(f.state.hasKeptText)
        assertFalse(f.state.tellsOfEarlierText)
        assertFalse(f.state.hasEarlierText)
    }

    @Test
    fun `a page that waits for its registration is signed out when the server refuses the session of its wiki`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.localPages.put(localPage("page"))
        f.open("page")
        advanceUntilIdle()
        assertFalse(f.session.isSignedOut.value)

        f.environment.loginRequired.value = true
        advanceUntilIdle()
        assertTrue(f.session.isSignedOut.value)

        f.environment.loginRequired.value = false
        advanceUntilIdle()
        assertFalse(f.session.isSignedOut.value)

        // the connection of a page the server has says so itself
        f.environment.localPages.put(localPage("page", PageState.Done))
        f.environment.loginRequired.value = true
        advanceUntilIdle()
        assertFalse(f.session.isSignedOut.value)
        f.document.listener.onConnectionStatusChanged(false, 401)
        advanceUntilIdle()
        assertTrue(f.session.isSignedOut.value)
    }

    @Test
    fun `a copy that can't be read once is read again, and nothing takes its place`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.failingReads = 2
        f.open()
        advanceTimeBy(COPY_READ_TIME_MS)

        assertEquals("my text", f.fieldText)
        assertTrue(f.session.editable.value)
        assertEquals(emptyList(), f.environment.localPages.calls)
        assertFalse(f.state.copyNotReadable)
    }

    @Test
    fun `a new page with a damaged copy shows its stored text, which can not be edited`() = test { f ->
        f.environment.localPages.put(localPage("page"))
        f.environment.cached = CachedDocument("minze", "stored text")
        f.environment.failingReads = 3
        f.environment.localPages.unreadable = {
            f.environment.localPages.put(localPage("page", PageState.Rejected, LocalPages.REASON_UNREADABLE))
            UnreadableCopy.StoredText
        }
        f.open()
        advanceTimeBy(COPY_READ_TIME_MS)

        assertEquals("stored text", f.fieldText)
        assertFalse(f.session.editable.value)
        assertFalse(f.state.loading)
        assertEquals(LocalPageState.Refused, f.state.localState)
        assertEquals(LocalPages.REASON_UNREADABLE, f.state.refusal?.reason)
        assertEquals(emptyList(), f.environment.documents)

        // it can be read again, and goes on as before
        f.environment.localCopyText = "my text"
        f.environment.localPages.put(localPage("page"))
        advanceTimeBy(COPY_READ_TIME_MS)
        assertEquals("my text", f.fieldText)
        assertTrue(f.session.editable.value)
    }

    @Test
    fun `the stored text shows before the server is asked`() = test { f ->
        f.environment.localPages.put(localPage("page", PageState.Rejected, LocalPages.REASON_UNREADABLE))
        f.environment.cached = CachedDocument("minze", "stored text")
        f.environment.loadAnswer = CompletableDeferred()
        f.environment.failingReads = 3
        f.environment.localPages.unreadable = { UnreadableCopy.StoredText }
        f.open()
        advanceTimeBy(1_000)
        assertEquals("stored text", f.fieldText)
        assertFalse(f.state.loading)
    }

    @Test
    fun `a page of the server with a damaged copy loads from the server, and the user is told`() = test { f ->
        f.environment.failingReads = 3
        f.environment.localPages.unreadable = {
            f.environment.kept["page"] = listOf(KeptText("page", "stored text", keptAt = 1, ofDamagedCopy = true))
            UnreadableCopy.SetAside
        }
        f.open()
        advanceTimeBy(COPY_READ_TIME_MS)
        f.document.connected()
        f.document.textArrived("server text")

        assertEquals("server text", f.fieldText)
        assertTrue(f.state.hasKeptText)
        assertTrue(f.state.keptOfDamagedCopy)
        assertEquals(0, f.host.copiesLost)
    }

    @Test
    fun `the user is told about a damaged copy the device has no other text of`() = test { f ->
        f.environment.failingReads = 3
        f.environment.localPages.unreadable = { UnreadableCopy.SetAside }
        f.open()
        advanceTimeBy(COPY_READ_TIME_MS)
        assertEquals(1, f.host.copiesLost)
        assertEquals(1, f.document.connects)
    }

    @Test
    fun `a copy that can't be read now stays, nothing is loaded over it, and the user tries again`() = test { f ->
        f.environment.cached = CachedDocument("beet", "stored text")
        for (unreadable in listOf({ UnreadableCopy.NotNow }, { throw java.io.IOException("disk full") })) {
            f.environment.failingReads = 3
            f.environment.localPages.unreadable = { unreadable() }
            if (f.environment.documents.isEmpty()) f.open() else f.session.setDocument("other")
            advanceTimeBy(COPY_READ_TIME_MS)

            assertTrue(f.state.copyNotReadable)
            assertEquals("stored text", f.fieldText)
            assertFalse(f.session.editable.value)
            val before = f.environment.documents.size

            f.environment.localCopyText = "my text"
            f.session.retry()
            advanceTimeBy(COPY_READ_TIME_MS)

            assertFalse(f.state.copyNotReadable)
            assertEquals("my text", f.fieldText)
            assertEquals(before + 1, f.environment.documents.size)
        }
    }

    @Test
    fun `an open page whose copy broke opens again, with what the editor showed stored`() = test { f ->
        f.environment.localCopyText = "my text"
        f.open()
        f.type("my text, typed")
        f.document.listener.onLocalCopyUnreadable()
        advanceTimeBy(COPY_READ_TIME_MS)
        assertEquals("page" to "my text, typed", f.environment.localPages.stored.first())
        assertEquals(2, f.environment.documents.size)
    }

    @Test
    fun `an unreadable page goes on with the text the editor shows`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.localPages.put(localPage("page", PageState.Rejected, LocalPages.REASON_UNREADABLE))
        f.open()
        f.environment.localPages.put(localPage("page", PageState.Rejected, ReservationReason.ID_EXISTS))
        advanceUntilIdle()
        assertEquals(listOf<String?>(null), f.environment.localPages.typed)
        assertEquals(listOf<String?>("my text"), f.environment.localPages.shown)
    }

    @Test
    fun `an open page the server has already, and whose copy is in the backups, opens again from there`() = test { f ->
        f.environment.localCopyText = "my text"
        f.environment.onCreated = { it.isUnregistered = true }
        f.environment.localPages.put(localPage("page", PageState.Rejected, LocalPages.REASON_UNREADABLE))
        f.open()
        f.environment.localCopyText = null
        f.environment.onCreated = {}

        f.environment.localPages.put(localPage("page", PageState.Done))
        advanceUntilIdle()

        assertEquals(2, f.environment.documents.size)
        assertEquals(1, f.document.connects)
    }

    @Test
    fun `typed text is stored besides the copy after a while, and at once when the editor stops or closes`() = test { f ->
        val stored = f.environment.localPages.stored
        f.environment.localCopyText = "my text"
        f.open()
        f.session.storeTyped()
        advanceUntilIdle()
        assertEquals(emptyList(), stored, "nothing was typed")

        f.type("a")
        f.type("ab")
        advanceTimeBy(STORE_TEXT_DELAY_MS - 1)
        assertEquals(emptyList(), stored)
        advanceTimeBy(2)
        assertEquals(listOf("page" to "ab"), stored)

        f.type("abc")
        f.session.storeTyped()
        assertEquals("page" to "abc", stored.last())

        f.type("abcd")
        f.session.setDocument("other")
        assertEquals("page" to "abcd", stored.last())

        f.type("other text")
        f.session.close()
        advanceUntilIdle()
        assertEquals("other" to "other text", stored.last())
        assertEquals(4, stored.size)
    }

    @Test
    fun `the text of a page the user gave up is not stored again`() = test { f ->
        f.environment.localPages.put(localPage("page"))
        f.environment.localCopyText = "my text"
        f.open()
        f.type("my text, typed")
        f.session.discardLocalPage()
        f.session.close()
        advanceUntilIdle()
        assertEquals(emptyList(), f.environment.localPages.stored)
    }

    private companion object {
        /** longer than all tries to read a copy */
        const val COPY_READ_TIME_MS = 2_000L

        fun localPage(id: String, state: PageState = PageState.Staged, reason: String? = null) =
            StagedPage(id, UploadOwner("wiki:443", "anna"), PageKind.Page, "garten/$id.md", state, reason)
    }
}
