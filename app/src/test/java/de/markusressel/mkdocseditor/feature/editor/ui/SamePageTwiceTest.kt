package de.markusressel.mkdocseditor.feature.editor.ui

import de.markusressel.mkdocseditor.data.persistence.SavedDocumentView
import de.markusressel.mkdocseditor.feature.editor.domain.CopyOfPage
import de.markusressel.mkdocseditor.feature.editor.domain.OpenDocuments
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.domain.DiscardOutcome
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPageRecords
import de.markusressel.mkdocseditor.feature.uploads.domain.PageMemory
import de.markusressel.mkdocseditor.feature.uploads.domain.UnreadableCopy
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.DocumentSyncSession
import de.markusressel.mkdocsrestclient.sync.automerge.DocumentVersion
import de.markusressel.mkdocsrestclient.sync.automerge.FakeSyncServer
import de.markusressel.mkdocsrestclient.sync.automerge.FileDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.SyncedDocument
import de.markusressel.mkdocsrestclient.sync.automerge.textOrNull
import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The same page is open in several editors: a link leads back to it, or it is open in two tabs. The editors are those of
 * the app, with Automerge documents and copies in files; only the server and its connection are simulated.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SamePageTwiceTest {

    private val directory: File = createTempDirectory("copies").toFile()

    @AfterTest
    fun tearDown() {
        directory.deleteRecursively()
    }

    /** a session as the app has it, with the connection to [App.server] */
    private class Document(
        private val app: App,
        override val documentId: String,
        private val listener: AutomergeDocumentSyncManager.Listener,
    ) : SyncedDocument {
        private val session = DocumentSyncSession(documentId, app.store, listener, origin = ORIGIN)
        var connection: FakeSyncServer.Connection? = null
        private var wantsConnection = false
        private var ended = false

        override val text get() = session.text
        override val version: DocumentVersion? get() = session.version
        override val localAuthor get() = session.localAuthor
        override val hasLocalCopy get() = session.hasLocalCopy
        override val hasUnsyncedChanges get() = session.hasUnsyncedChanges
        override val readOnly get() = session.readOnly
        override val isUnregistered get() = session.isUnregistered
        override val isConnected get() = connection != null
        override val instanceIdInUse get() = session.instanceIdInUse
        override val lineage get() = session.lineage

        override fun connect() {
            wantsConnection = true
            if (!app.online || connection != null) return
            connection = app.server.connect(session)
            listener.onConnectionStatusChanged(true)
        }

        fun onNetworkChanged() {
            if (app.online && wantsConnection) connect() else if (!app.online) drop()
        }

        private fun drop() {
            connection?.let { app.server.disconnect(it) }
            connection = null
        }

        override fun disconnect(reason: String) {
            wantsConnection = false
            // like the manager, which sends what it has first
            if (connection != null) session.flushSync()
            drop()
            listener.onConnectionStatusChanged(false)
        }

        override fun applyLocalEdit(base: DocumentVersion, baseText: String, splices: List<TextSplice>): DocumentVersion? {
            check(!ended) { "an edit goes into a document that ended" }
            return session.applyLocalEdit(base, baseText, splices)
        }

        fun send() = session.flushSync()

        override fun persistNow(): Boolean = try {
            session.persist()
            true
        } catch (e: IOException) {
            println("not written: $e")
            false
        }

        override fun shutdown() {
            if (ended) return
            ended = true
            disconnect("closed")
            persistNow()
            session.close()
            app.documents -= this
        }

        override fun onLocalSelectionChanged(anchor: Int?, head: Int?) = session.updateLocalSelection(anchor, head)
        override fun onLocalViewportChanged(top: Int?, bottom: Int?) = Unit
        override fun onLocalColorChanged(color: String?) = Unit
        override fun onPresenceIndexesChanged(enabled: Boolean) = Unit
    }

    /** a run of the app, until it is killed */
    private inner class App(private val test: TestScope, val server: FakeSyncServer) {
        val scope = CoroutineScope(test.backgroundScope.coroutineContext + Job(test.backgroundScope.coroutineContext[Job]))
        val store = FileDocumentStore(directory)
        val openDocuments = OpenDocuments()
        val documents = mutableListOf<Document>()
        val editors = mutableListOf<Editor>()
        var online = true
            set(value) {
                field = value
                documents.toList().forEach { it.onNetworkChanged() }
            }

        /** the most documents of a page that were in memory at once */
        var mostDocuments = 0

        /** holds back the reading of a copy */
        var reading: CompletableDeferred<Unit>? = null

        val discarded = mutableSetOf<String>()

        /** reads the copies */
        var io: CoroutineDispatcher = UnconfinedTestDispatcher()

        fun show(documentId: String = PAGE) = Editor(this, documentId).also {
            editors += it
            it.session.start()
            it.session.setDocument(documentId)
        }

        /** the messages arrive, both ways */
        fun sync() {
            documents.toList().forEach { it.send() }
            server.pump()
        }

        /** the user goes back: the editor below shows first, and the one on top is closed after the animation */
        fun back(closesFirst: Boolean = false) {
            val top = editors.removeLast()
            val below = editors.lastOrNull()
            if (closesFirst) top.close()
            below?.shown()
            if (!closesFirst) top.close()
        }

        /** the delay after which a copy is saved is over for all */
        fun saved() = documents.toList().forEach { it.persistNow() }

        fun kill() {
            scope.cancel()
            documents.toList().forEach { document -> document.connection?.let(server::disconnect) }
            documents.clear()
        }
    }

    private class Editor(private val app: App, private val documentId: String) {
        val text: EditorTextController = EditorTextController(editModeActive = { true }, onLocalEdit = { session.onTyped() })
        val scope = CoroutineScope(app.scope.coroutineContext + Job(app.scope.coroutineContext[Job]))
        val host = Host()
        val session: DocumentSession = DocumentSession(scope, text, Environment(app), host, instanceId = "editor")

        fun type(typed: String, at: Int = text.text.length) = text.replace(at, at, typed)

        fun shown() = session.setDocument(documentId)

        fun close() {
            scope.cancel()
            session.close()
        }
    }

    private class Host : DocumentSession.Host {
        var closed = 0
        override suspend fun loadWikiTree(documentId: String) = Unit
        override suspend fun onBackendGone() = Unit
        override fun onOfflineVersionShown() = Unit
        override fun onReadOnly() = Unit
        override fun onRemoteChange() = Unit
        override fun onDiscarded() {
            closed++
        }

        override fun onRenewalFailed() = Unit
        override fun onCopyLost() = Unit
    }

    private class Environment(private val app: App) : DocumentSessionEnvironment, DocumentWiki {
        override val ioDispatcher get() = app.io
        override val networkChanges = emptyFlow<Unit>()
        override val sessionChanges = emptyFlow<Long>()
        override suspend fun currentWiki() = this

        override suspend fun take(wiki: DocumentWiki, documentId: String, holder: OpenDocuments.Holder, insist: Boolean) {
            app.openDocuments.take(holder, CopyOfPage(app.store, documentId), insist)
            app.reading?.await()
        }

        override fun has(wiki: DocumentWiki, documentId: String, holder: OpenDocuments.Holder) =
            app.openDocuments.has(holder, CopyOfPage(app.store, documentId))

        override fun leave(holder: OpenDocuments.Holder) = app.openDocuments.leave(holder)

        override val backendId = 1L
        override val bound = null
        override val isSelected = true
        override val pages = object : PageMemory {
            override suspend fun saveText(documentId: String, text: String, modtime: Long?) = Unit
            override suspend fun saveEditorState(documentId: String, text: String, selection: Int) = Unit
            override suspend fun splitRatio(documentId: String): Float? = null
            override suspend fun saveSplitRatio(documentId: String, ratio: Float) = Unit
            override suspend fun view(documentId: String): SavedDocumentView? = null
            override suspend fun saveView(documentId: String, view: SavedDocumentView) = Unit
        }
        override val localPages = object : LocalPageRecords {
            override suspend fun currentIdOf(id: String) = id
            override fun observe(id: String): Flow<StagedPage?> = flowOf(null)
            override suspend fun onUnreadable(id: String) = UnreadableCopy.NotNow
            override suspend fun storeText(id: String, text: String) = Unit
            override suspend fun renew(id: String, typed: String?, shown: String?) = id
            override suspend fun onDeletedOnServer(id: String, text: String?) = Unit
            override suspend fun retry(id: String) = Unit
            override suspend fun createAgain(id: String, text: String) = Unit
            override suspend fun discard(id: String) = DiscardOutcome.Discarded
            override suspend fun isDiscarded(id: String) = id in app.discarded
            override suspend fun onNoticeSeen(id: String) = Unit
            override suspend fun dropDiscarded(id: String) = Unit
        }

        override fun isSignedIn() = true
        override val loginRequired = MutableStateFlow(false)
        override fun onUnauthenticated() = Unit
        override fun onServerAnswered() = Unit
        override fun onTooLarge(documentId: String, tooLarge: Boolean) = Unit
        override fun createSyncedDocument(documentId: String, listener: AutomergeDocumentSyncManager.Listener, instanceId: String): SyncedDocument =
            Document(app, documentId, listener).also { document ->
                app.documents += document
                app.mostDocuments = maxOf(app.mostDocuments, app.documents.count { it.documentId == documentId })
            }

        override fun keptTexts(documentId: String) = app.store.keptTexts(documentId)
        override fun discardKeptTexts(documentId: String) = app.store.discardKeptTexts(documentId)
        override suspend fun loadDocument(documentId: String, onCached: (CachedDocument?) -> Unit) = DocumentLoad(null)
    }

    private fun test(block: suspend TestScope.(App) -> Unit) = runTest(UnconfinedTestDispatcher()) {
        block(App(this, FakeSyncServer("start\n", PAGE)))
    }

    /** the page is open, with its copy on the device */
    private fun App.showSynced(): Editor = show().also {
        sync()
        saved()
    }

    private fun App.stored() = store.textOrNull(PAGE)

    @Test
    fun `typed in both editors offline, all of it reaches the server`() = test { app ->
        val first = app.showSynced()
        app.online = false

        val second = app.show()
        second.type("in the second\n")
        app.back()
        assertEquals("start\nin the second\n", first.text.text, "what was typed on top")
        first.type("back in the first\n")
        app.online = true
        app.sync()

        assertEquals("start\nin the second\nback in the first\n", app.server.document.text)
        assertEquals(1, app.mostDocuments)
    }

    @Test
    fun `what was typed right before the link was tapped is in the second editor`() = test { app ->
        val first = app.showSynced()
        app.online = false
        // the copy is only saved a second later
        first.type("in the first\n")

        val second = app.show()
        assertEquals("start\nin the first\n", second.text.text)
        second.type("in the second\n")
        app.back()
        app.online = true
        app.sync()

        assertEquals("start\nin the first\nin the second\n", app.server.document.text)
    }

    @Test
    fun `online, both editors type before the messages arrive`() = test { app ->
        val first = app.showSynced()
        first.type("in the first\n")
        val second = app.show()
        second.type("in the second\n")
        app.back()
        first.type("again in the first\n")
        app.sync()

        assertEquals("start\nin the first\nin the second\nagain in the first\n", app.server.document.text)
    }

    @Test
    fun `the editor below leaves the server, with its cursor`() = test { app ->
        app.showSynced()
        app.show()
        assertEquals(1, app.documents.size)
        assertEquals(1, app.documents.count { it.isConnected })
    }

    @Test
    fun `the editor below goes on where it was, also when the one on top closes first`() = test { app ->
        for (closesFirst in listOf(false, true)) {
            val first = app.showSynced()
            first.text.select(2, 4)
            val second = app.show()
            second.type(if (closesFirst) "ABOVE\n" else "above\n", at = 0)

            app.back(closesFirst)

            assertEquals(8..10, first.text.selection.let { it.start..it.end }, "closes first: $closesFirst")
            assertTrue(first.session.editable.value)
            first.type("x")
            assertEquals(first.text.text, app.documents.single().text)
            app.back()
            app.store.scanUnsynced()
        }
    }

    @Test
    fun `it stays editable all the time, so the edit mode does not end`() = test { app ->
        val first = app.showSynced()
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { first.session.editable.collect { seen += it } }
        app.show()
        app.back()
        assertEquals(listOf(true), seen)
    }

    @Test
    fun `the animation back is interrupted, so the editor below never shows anew`() = test { app ->
        val first = app.showSynced()
        app.online = false
        app.show().type("in the second\n")
        app.editors.removeLast().close()

        assertEquals("start\nin the second\n", first.text.text)
        first.type("in the first\n")
        assertEquals("start\nin the second\nin the first\n", app.documents.single().text)
    }

    @Test
    fun `the editor below has the page as soon as it shows, while the one on top is not closed yet`() = test { app ->
        val first = app.showSynced()
        app.online = false
        app.show().type("in the second\n")
        val top = app.editors.removeLast()

        first.shown()
        first.type("in the first\n")
        top.close()
        first.type("again\n")

        assertEquals("start\nin the second\nin the first\nagain\n", first.text.text)
        assertEquals(first.text.text, app.documents.single().text)
    }

    @Test
    fun `an editor that is covered while it reads the copy does not keep a document`() = test { app ->
        app.showSynced()
        app.back()
        app.io = StandardTestDispatcher(testScheduler)
        val first = app.show()
        val second = app.show()
        runCurrent()

        assertEquals(1, app.documents.size)
        second.type("in the second\n")
        app.back()
        runCurrent()
        assertEquals("start\nin the second\n", first.text.text)
        assertEquals(1, app.documents.size)
    }

    @Test
    fun `an edit in the editor below goes away again, so nothing is typed into nowhere`() = test { app ->
        val first = app.showSynced()
        app.show()
        first.type("lost")
        assertEquals("start\n", first.text.text)
    }

    @Test
    fun `the same page three times, closed in any order`() = test { app ->
        val first = app.showSynced()
        app.online = false
        val second = app.show().also { it.type("2\n") }
        val third = app.show().also { it.type("3\n") }
        // the one in the middle goes first
        app.editors -= second
        second.close()
        third.type("33\n")
        app.back()
        first.type("1\n")
        app.online = true
        app.sync()

        assertEquals("start\n2\n3\n33\n1\n", app.server.document.text)
        assertEquals(1, app.mostDocuments)
    }

    @Test
    fun `the editor on top closes while it still reads the copy`() = test { app ->
        val first = app.showSynced()
        app.online = false
        first.type("in the first\n")
        val reading = CompletableDeferred<Unit>()
        app.reading = reading
        app.show()
        app.reading = null
        app.editors.removeLast().close()
        reading.complete(Unit)

        assertEquals("start\nin the first\n", first.text.text)
        first.type("more\n")
        assertEquals("start\nin the first\nmore\n", app.documents.single().text)
    }

    @Test
    fun `a full device keeps what the editor below could not save`() = test { app ->
        val first = app.showSynced()
        app.online = false
        first.type("not saved\n")
        // nothing can be written: a directory is where the temporary file would go
        val blocker = File(directory, "$PAGE.json.tmp").apply { mkdirs() }
        File(blocker, "file").writeText("x")

        val second = app.show()
        assertEquals("start\nnot saved\n", second.text.text)
        second.type("not either\n")
        app.back()
        assertEquals("start\nnot saved\nnot either\n", first.text.text)
        app.back()
        assertEquals(setOf(PAGE), app.store.unsyncedIds.value, "the background upload knows it")

        blocker.deleteRecursively()
        app.store.scanUnsynced()
        assertEquals("start\nnot saved\nnot either\n", FileDocumentStore(directory).textOrNull(PAGE))
    }

    @Test
    fun `a page given up in the editor on top closes below as well`() = test { app ->
        val first = app.showSynced()
        app.show()
        app.discarded += PAGE
        app.back()
        assertEquals(1, first.host.closed)
    }

    @Test
    fun `an editor that is closed opens nothing any more`() = test { app ->
        val first = app.showSynced()
        app.show()
        // the user selected another wiki, and its screen is still there
        first.session.close()
        first.shown()
        assertEquals(1, app.documents.size)
        app.back()
        assertEquals(0, app.documents.size)
        assertEquals(emptySet(), app.openDocuments.copies)
    }

    @Test
    fun `an open page ends its background upload before it reads the copy`() = test { app ->
        val events = mutableListOf<String>()
        val upload = object : OpenDocuments.Holder {
            override val isEditor get() = false
            override suspend fun letGo() {
                events += "upload ends, ${app.documents.size} documents"
            }

            override fun onFree() = error("an upload does not wait")
        }
        val copy = CopyOfPage(app.store, PAGE)
        assertTrue(app.openDocuments.take(upload, copy, insist = false))
        assertEquals(emptySet(), app.openDocuments.copies, "it is not open")

        app.show()

        assertEquals(listOf("upload ends, 0 documents"), events)
        assertEquals(setOf(copy), app.openDocuments.copies)
        app.openDocuments.leave(upload)
        assertFalse(app.openDocuments.take(upload, copy, insist = false), "an editor has it")
        app.back()
        assertTrue(app.openDocuments.take(upload, copy, insist = false))
    }

    @Test
    fun `another page, or the same id of another wiki, is another document`() = test { app ->
        app.showSynced()
        app.show("other")
        val otherWiki: LocalDocumentStore = FileDocumentStore(File(directory, "other"))
        val holder = object : OpenDocuments.Holder {
            override val isEditor get() = true
            override suspend fun letGo() = Unit
            override fun onFree() = Unit
        }
        app.openDocuments.take(holder, CopyOfPage(otherWiki, PAGE), insist = true)
        assertEquals(2, app.documents.size)
    }

    @Test
    fun `random - open, type, back, offline, online, kill`() = runTest(UnconfinedTestDispatcher(), timeout = kotlin.time.Duration.parse("5m")) {
        repeat(400) { round ->
            directory.deleteRecursively()
            val random = Random(round)
            val server = FakeSyncServer("start\n", PAGE)
            var app = App(this, server)
            app.showSynced()
            val typed = mutableListOf<String>()
            val steps = mutableListOf<String>()
            repeat(25) {
                when (random.nextInt(10)) {
                    0, 1 -> app.show().also { steps += "show" }
                    2, 3, 4 -> app.editors.lastOrNull()?.let { editor ->
                        val text = "<${typed.size}>"
                        typed += text
                        steps += "type $text"
                        editor.type(text, at = random.nextInt(editor.text.text.length + 1).let { at -> editor.text.text.wordEnd(at) })
                    }
                    5 -> if (app.editors.isNotEmpty()) random.nextBoolean().let { app.back(closesFirst = it); steps += "back $it" }
                    6 -> app.online = !app.online.also { steps += "online ${!it}" }
                    7 -> app.sync().also { steps += "sync" }
                    8 -> app.editors.randomOrNull(random)?.let { editor -> // a tab, or the middle of the stack
                        app.editors -= editor
                        editor.close()
                        app.editors.lastOrNull()?.shown()
                        steps += "close one"
                    }
                    9 -> if (random.nextInt(3) == 0) {
                        // killed after the delay of the save: what was typed within it can only be lost
                        app.saved()
                        app.kill()
                        val online = app.online
                        app = App(this, server).also { it.online = online }
                        app.show()
                        steps += "kill"
                    }
                }
                assertTrue(app.mostDocuments <= 1, "round $round: $steps")
            }
            while (app.editors.isNotEmpty()) app.back(closesFirst = random.nextBoolean())
            app.online = true
            app.show()
            app.sync()
            val kept = app.store.keptTexts(PAGE).joinToString { it.text }
            typed.forEach { text -> assertTrue(text in server.document.text || text in kept, "round $round, $text of ${server.document.text}: $steps") }
            assertEquals("", kept, "round $round: $steps")
            app.saved()
            assertEquals(server.document.text, app.stored(), "round $round")
            app.kill()
        }
    }

    private companion object {
        const val PAGE = "page"
        const val ORIGIN = "wiki:443"

        /** the next place that is not inside of a "<12>" */
        fun String.wordEnd(at: Int): Int {
            val open = lastIndexOf('<', at - 1)
            val close = indexOf('>', open.coerceAtLeast(0))
            return if (open in 0 until at && close >= at) close + 1 else at
        }
    }
}
