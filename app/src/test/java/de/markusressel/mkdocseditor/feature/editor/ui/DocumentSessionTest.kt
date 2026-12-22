package de.markusressel.mkdocseditor.feature.editor.ui

import de.markusressel.mkdocseditor.data.persistence.SavedDocumentView
import de.markusressel.mkdocseditor.feature.auth.backendConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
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
        override var documentId: String,
        override var text: String? = null,
        val listener: AutomergeDocumentSyncManager.Listener,
    ) : SyncedDocument {
        override val version: DocumentVersion? = null
        override val hasLocalCopy: Boolean get() = text != null
        override var hasUnsyncedChanges = false
        override var readOnly = false
        override var isConnected = false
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
        var localCopyInStore = true
        var redirects = mapOf<String, String>()
        var redirectLookups = 0
        /** the lookup waits for it, if set */
        var redirectAnswer: CompletableDeferred<Unit>? = null
        var cached: CachedDocument? = null
        var loadAnswer: CompletableDeferred<DocumentLoad>? = null
        var loadCount = 0
        val cacheUpdates = mutableListOf<Pair<String, String>>()

        override fun isSignedIn() = signedIn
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

        /** the wiki the user selected meanwhile, if another one */
        var selected: DocumentWiki? = null

        override suspend fun currentWiki(): DocumentWiki? = selected ?: this.takeIf { backend != null }

        override fun createSyncedDocument(
            documentId: String,
            listener: AutomergeDocumentSyncManager.Listener,
            instanceId: String,
        ): SyncedDocument = FakeDocument(documentId, localCopyText, listener).also {
            lastInstanceId = instanceId
            onCreated(it)
            documents += it
        }

        var openDocument: String? = null
        override fun onDocumentOpen(wiki: DocumentWiki?, documentId: String?) {
            openDocument = documentId
        }

        override fun hasLocalCopy(documentId: String) = localCopyInStore

        val kept = mutableMapOf<String, List<KeptText>>()

        override fun keptTexts(documentId: String) = kept[documentId].orEmpty()

        override fun discardKeptTexts(documentId: String) {
            kept.remove(documentId)
        }
        override suspend fun followRedirect(documentId: String): String {
            redirectLookups++
            redirectAnswer?.await()
            return redirects[documentId] ?: documentId
        }

        override suspend fun loadDocument(documentId: String, onCached: (CachedDocument?) -> Unit): DocumentLoad {
            loadCount++
            onCached(cached)
            return loadAnswer?.await() ?: DocumentLoad(cached)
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

    private fun TestScope.waitForFailedOpening(f: Fixture) = backgroundScope.launch { f.session.awaitOpeningFailed() }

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
    fun `the loading shows while it looks for a moved copy`() = test { f ->
        f.environment.localCopyInStore = false
        f.environment.redirectAnswer = CompletableDeferred()
        f.open()
        assertTrue(f.session.showsLoading.value)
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
    fun `a moved document keeps its connection`() = test { f ->
        f.open()
        val document = f.document
        document.documentId = "moved"
        document.listener.onDocumentRenamed("page", "moved")

        assertEquals(1, f.environment.documents.size)
        assertEquals(1, document.connects)
        assertEquals("moved", f.state.documentId)
        assertEquals(listOf("page", "moved"), f.host.treesLoaded)
    }

    @Test
    fun `a copy under an old id opens under the current id`() = test { f ->
        f.environment.localCopyInStore = false
        f.environment.redirects = mapOf("old" to "current")
        f.open("old")
        assertEquals(listOf("current"), f.environment.documents.map { it.documentId })
        assertEquals("current", f.state.documentId)
    }

    @Test
    fun `a moved document opens in the wiki that told its current id, not in the one selected meanwhile`() = test { f ->
        val other = FakeEnvironment(this).apply { backend = backendConfig(2) }
        f.environment.localCopyInStore = false
        f.environment.redirects = mapOf("old" to "current")
        val answer = CompletableDeferred<Unit>().also { f.environment.redirectAnswer = it }
        f.open("old")
        f.environment.selected = other
        answer.complete(Unit)

        assertEquals(listOf("current"), f.environment.documents.map { it.documentId })
        assertTrue(other.documents.isEmpty())
        assertEquals(1, f.session.wiki?.backendId)

        // only that one document: the next one opens in the selected wiki
        f.session.setDocument("page")
        assertEquals(listOf("page"), other.documents.map { it.documentId })
    }

    @Test
    fun `an existing copy opens without looking for moved copies`() = test { f ->
        f.open()
        assertEquals(0, f.environment.redirectLookups)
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

        f.session.discardKeptTexts()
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
}
