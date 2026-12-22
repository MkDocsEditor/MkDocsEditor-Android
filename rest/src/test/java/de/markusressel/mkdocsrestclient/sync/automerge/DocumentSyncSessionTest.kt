package de.markusressel.mkdocsrestclient.sync.automerge

import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import de.markusressel.mkdocsrestclient.sync.text.applySplices
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.InitialContentMessage
import java.io.File
import java.util.Base64
import java.util.zip.Deflater
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DocumentSyncSessionTest {

    /**
     * Records the callbacks and keeps an "editor" text in sync the way the app does
     */
    private class EditorListener : DocumentSyncSession.Listener {
        var lastPositions = emptyMap<String, RemotePosition>()
        var ghosts = emptyList<RemoteGhost>()
        var presenceKnown = false
        var editorText: String? = null
        var peers: List<RemotePeer> = emptyList()
        var readOnly = false
        var deleted = false
        val remoteSplices = mutableListOf<TextSplice>()
        val remoteAuthors = mutableListOf<String?>()
        var serverAnswers = 0

        override fun onServerAnswered() {
            serverAnswers++
        }

        override fun onTextReplaced(text: String) {
            editorText = text
        }

        override fun onRemoteChange(text: String, splices: List<TextSplice>, author: String?, reveals: List<AgentReveal>) {
            // the splices must turn the shown text into the new one
            assertEquals(text, editorText!!.applySplices(splices))
            remoteSplices += splices
            remoteAuthors += author
            editorText = text
        }

        override fun onPeersChanged(peers: List<RemotePeer>) {
            this.peers = peers
        }

        override fun onLastPositionsChanged(positions: Map<String, RemotePosition>) {
            lastPositions = positions
        }

        override fun onGhostsChanged(ghosts: List<RemoteGhost>) {
            this.ghosts = ghosts
        }

        override fun onPresenceKnownChanged(known: Boolean) {
            presenceKnown = known
        }

        override fun onReadOnlyChanged(readOnly: Boolean) {
            this.readOnly = readOnly
        }

        override fun onDocumentDeleted() {
            deleted = true
        }

        val lineages = mutableListOf<CopyLineage>()

        override fun onLineageChanged(lineage: CopyLineage) {
            lineages += lineage
        }

        var keptAside = 0

        override fun onLocalEditsKeptAside() {
            keptAside++
        }
    }

    private val tempDir: File = createTempDirectory("sync-session").toFile()

    @AfterTest
    fun cleanup() {
        tempDir.deleteRecursively()
    }

    private fun DocumentSyncSession.type(newText: String, listener: EditorListener) {
        assertTrue(onLocalTextChanged(newText))
        listener.editorText = newText
        flushSync()
    }

    @Test
    fun `a remote change names its author, a change of the server does not`() {
        val server = FakeSyncServer("text")
        val aliceListener = EditorListener()
        val alice = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), aliceListener)
        val bobListener = EditorListener()
        val bob = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), bobListener)
        server.connect(alice, username = "alice")
        server.pump()
        server.connect(bob, username = "bob")
        server.pump()
        assertEquals("alice", alice.localAuthor)

        bob.type("text by bob", bobListener)
        server.pump()
        assertEquals("text by bob", aliceListener.editorText)
        assertEquals(listOf<String?>("bob"), aliceListener.remoteAuthors)

        server.edit("text by bob, and the disk")
        server.pump()
        assertEquals(listOf("bob", null), aliceListener.remoteAuthors)
    }

    @Test
    fun `the actors of changes are read from their encoded form`() {
        val document = AutomergeTextDocument.load(FakeSyncServer("").document.save(), "aa".repeat(16).hexToBytes())
        val start = document.heads
        document.applyLocalText("one")
        val other = AutomergeTextDocument.load(document.save(), "bb".repeat(16).hexToBytes())
        other.applyLocalText("one two")
        document.merge(other)

        assertEquals(setOf("aa".repeat(16), "bb".repeat(16)), document.actorsSince(start))
        assertEquals(emptySet(), document.actorsSince(document.heads))
    }

    @Test
    fun `the actor of a compressed change is read too`() {
        val document = AutomergeTextDocument.load(FakeSyncServer("").document.save(), "aa".repeat(16).hexToBytes())
        val start = document.heads
        document.applyLocalText("text")
        val chunk = document.document.encodeChangesSince(start)
        // magic and checksum, the type, a length of one byte, and the contents
        assertEquals(1, chunk[8].toInt())
        val contents = chunk.copyOfRange(10, chunk.size)
        assertEquals(contents.size, chunk[9].toInt())
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        deflater.setInput(contents)
        deflater.finish()
        val compressed = ByteArray(1024).let { it.copyOf(deflater.deflate(it)) }
        deflater.end()

        val compressedChunk = chunk.copyOfRange(0, 8) + byteArrayOf(2, compressed.size.toByte()) + compressed

        assertEquals(setOf("aa".repeat(16)), changeActors(compressedChunk))
    }

    @Test
    fun `first connection loads the server document with a new actor id`() {
        val server = FakeSyncServer("# Hello\n")
        val store = InMemoryDocumentStore()
        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, store, listener)
        assertFalse(session.hasLocalCopy)

        server.connect(session)
        server.pump()

        val hello = server.receivedHellos.single()
        assertTrue(hello.actorId.matches(Regex("[0-9a-f]{32}")))
        assertNull(hello.epoch)
        assertEquals("# Hello\n", session.text)
        assertEquals("# Hello\n", listener.editorText)
        assertEquals("epoch-1", session.epoch)

        session.persist()
        val stored = store.documents.getValue(server.documentId)
        assertEquals(hello.actorId, stored.actorId)
        assertEquals("epoch-1", stored.epoch)
    }

    @Test
    fun `the document and each sync message of the server count as its answer`() {
        val server = FakeSyncServer("one\n")
        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), listener)
        assertEquals(0, listener.serverAnswers)

        server.connect(session)
        server.pump()
        assertTrue(listener.serverAnswers > 0)

        val before = listener.serverAnswers
        session.type("one\ntwo\n", listener)
        server.pump()
        assertTrue(listener.serverAnswers > before, "the answer to an edit")
    }

    @Test
    fun `edits sync between two clients through the server`() {
        val server = FakeSyncServer("one\ntwo\n")
        val alice = EditorListener()
        val bob = EditorListener()
        val aliceSession = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), alice)
        val bobSession = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), bob)
        server.connect(aliceSession, "alice")
        server.connect(bobSession, "bob")
        server.pump()

        aliceSession.type("zero\none\ntwo\n", alice)
        bobSession.type("one\ntwo\nthree\n", bob)
        server.pump()

        val expected = "zero\none\ntwo\nthree\n"
        assertEquals(expected, server.document.text)
        assertEquals(expected, aliceSession.text)
        assertEquals(expected, bobSession.text)
        assertEquals(expected, alice.editorText)
        assertEquals(expected, bob.editorText)
    }

    @Test
    fun `each client copy uses its own actor id`() {
        val server = FakeSyncServer("x")
        val a = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), EditorListener())
        val b = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), EditorListener())
        server.connect(a, "markus")
        server.connect(b, "markus")
        server.pump()

        val (first, second) = server.receivedHellos
        assertNotEquals(first.actorId, second.actorId)
    }

    @Test
    fun `offline edits survive a restart and merge with server changes made meanwhile`() {
        val server = FakeSyncServer("# Title\n\nSome text.\n")

        // first app process: load the document, then lose the connection
        run {
            val listener = EditorListener()
            val session = DocumentSyncSession(server.documentId, FileDocumentStore(tempDir), listener)
            val connection = server.connect(session)
            server.pump()
            server.disconnect(connection)

            // edit offline, persist (debounced in the app), then the process dies
            assertTrue(session.onLocalTextChanged("# Title\n\nSome text.\nWritten offline.\n"))
            session.persist()
        }

        // meanwhile someone else edits the document on the server
        server.edit("# New title\n\nSome text.\n")

        // second app process: a new store instance on the same files
        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, FileDocumentStore(tempDir), listener)
        assertTrue(session.hasLocalCopy)
        assertEquals("# Title\n\nSome text.\nWritten offline.\n", session.text)
        listener.editorText = session.text

        server.connect(session)
        server.pump()

        val expected = "# New title\n\nSome text.\nWritten offline.\n"
        assertEquals("epoch-1", server.receivedHellos.last().epoch)
        assertEquals(expected, server.document.text)
        assertEquals(expected, session.text)
        assertEquals(expected, listener.editorText)
    }

    @Test
    fun `offline edits are rebased onto a new epoch without duplicating text`() {
        val server = FakeSyncServer("alpha\nbeta\n")
        val store = InMemoryDocumentStore()

        val first = DocumentSyncSession(server.documentId, store, EditorListener())
        val connection = server.connect(first)
        server.pump()
        server.disconnect(connection)
        first.onLocalTextChanged("alpha\nbeta\ngamma\n")
        first.persist()
        val oldActor = store.documents.getValue(server.documentId).actorId

        // the server lost its state; the file has an external edit
        server.restartWithLostState("ALPHA\nbeta\n")

        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, store, listener)
        listener.editorText = session.text
        server.connect(session)
        server.pump()

        val expected = "ALPHA\nbeta\ngamma\n"
        assertEquals(expected, session.text)
        assertEquals(expected, listener.editorText)
        assertEquals(expected, server.document.text)
        assertEquals("epoch-2", session.epoch)

        session.persist()
        val stored = store.documents.getValue(server.documentId)
        assertEquals("epoch-2", stored.epoch)
        assertNotEquals(oldActor, stored.actorId)
        // staged files linked from the page register again with the new actor
        assertEquals(listOf(CopyLineage(stored.actorId, "epoch-2")), listener.lineages.map { it.copy(lastEditAt = null) })
        assertEquals(CopyLineage(stored.actorId, "epoch-2"), session.lineage)
    }

    /** holds the work of the session, to run it and its result apart */
    private class DeferredRunner : BackgroundRunner {
        val works = ArrayList<() -> Any?>()
        val dones = ArrayList<(Result<Any?>) -> Unit>()
        val unused = ArrayList<(Any?) -> Unit>()

        @Suppress("UNCHECKED_CAST")
        override fun <T> run(work: () -> T, done: (Result<T>) -> Unit, unused: (T) -> Unit) {
            works += work
            dones += { result -> done(result as Result<T>) }
            this.unused += { result -> unused(result as T) }
        }
    }

    @Test
    fun `edits made while the rebase onto a new epoch runs are rebased too`() {
        val server = FakeSyncServer("alpha\nbeta\n")
        val store = InMemoryDocumentStore()
        val first = DocumentSyncSession(server.documentId, store, EditorListener())
        val connection = server.connect(first)
        server.pump()
        server.disconnect(connection)
        first.onLocalTextChanged("alpha\nbeta\ngamma\n")
        first.persist()
        server.restartWithLostState("ALPHA\nbeta\n")

        val listener = EditorListener()
        val runner = DeferredRunner()
        val session = DocumentSyncSession(server.documentId, store, listener, background = runner)
        listener.editorText = session.text
        server.connect(session)
        server.pump()
        assertEquals(1, runner.works.size)
        val result = runCatching(runner.works.single())
        // the old copy still takes edits meanwhile
        session.type("alpha\nbeta\ngamma\ndelta\n", listener)
        assertEquals("epoch-1", session.epoch)
        assertFalse(session.isSyncing)

        runner.dones.single()(result)
        server.pump()

        val expected = "ALPHA\nbeta\ngamma\ndelta\n"
        assertEquals(expected, session.text)
        assertEquals(expected, listener.editorText)
        assertEquals(expected, server.document.text)
        assertEquals("epoch-2", session.epoch)
        assertEquals(0, listener.keptAside)
    }

    @Test
    fun `a failed load of a new epoch leaves the local copy as it is`() {
        val server = FakeSyncServer("alpha\n")
        val store = InMemoryDocumentStore()
        val first = DocumentSyncSession(server.documentId, store, EditorListener())
        val connection = server.connect(first)
        server.pump()
        server.disconnect(connection)
        first.onLocalTextChanged("alpha\nlocal\n")
        first.persist()
        server.restartWithLostState("alpha\nserver\n")

        val runner = DeferredRunner()
        val session = DocumentSyncSession(server.documentId, store, EditorListener(), background = runner)
        server.connect(session)
        server.pump()
        assertFailsWith<InitialContentException> { runner.dones.single()(Result.failure(RuntimeException("Rust panic: broken"))) }
        assertEquals("alpha\nlocal\n", session.text)
        assertEquals("epoch-1", session.epoch)
    }

    @Test
    fun `the time of the newest own edit stays with the copy until the server has it, also through two new epochs`() {
        val server = FakeSyncServer("alpha\n")
        val store = InMemoryDocumentStore()
        var now = 100L
        fun stored() = store.documents.getValue(server.documentId)
        fun open(listener: EditorListener) = DocumentSyncSession(server.documentId, store, listener, wallClock = { now })
            .also { listener.editorText = it.text }

        val first = EditorListener()
        val online = open(first)
        val connection = server.connect(online)
        server.pump()
        online.type("alpha\nsent\n", first)
        server.pump()
        server.edit("alpha\nsent\ndisk\n")
        server.pump()
        online.persist()
        assertNull(stored().lastEditAt, "the server has everything")

        server.disconnect(connection)
        now = 200
        online.type("alpha\nsent\ndisk\nlocal\n", first)
        now = 300
        online.persist()
        assertEquals(200, stored().lastEditAt)

        // the server gets nothing after its document, so the edit stays unsent
        listOf("server\nalpha\nsent\ndisk\n", "again\nserver\nalpha\nsent\ndisk\n").forEach { text ->
            server.restartWithLostState(text)
            val listener = EditorListener()
            val session = open(listener)
            val lost = server.connect(session)
            while (listener.lineages.isEmpty()) assertTrue(server.pumpOnce())
            server.disconnect(lost)
            now += 100
            session.persist()
            assertEquals(listOf<Long?>(200), listener.lineages.map { it.lastEditAt })
            assertEquals(200, stored().lastEditAt)
        }
    }

    @Test
    fun `a new epoch without an own edit tells no time`() {
        val server = FakeSyncServer("alpha\n")
        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), listener)
        val connection = server.connect(session)
        server.pump()
        session.type("alpha\nsent\n", listener)
        server.pump()
        server.disconnect(connection)
        server.restartWithLostState("alpha\nsent\nserver\n")

        server.connect(session)
        server.pump()

        assertEquals(listOf<Long?>(null), listener.lineages.map { it.lastEditAt })
    }

    @Test
    fun `an unsent edit that the text of a new epoch has already tells no time`() {
        val server = FakeSyncServer("alpha\n")
        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), listener)
        server.disconnect(server.connect(session).also { server.pump() })
        session.type("alpha\nsame\n", listener)
        server.restartWithLostState("alpha\nsame\n")

        server.connect(session)
        server.pump()

        assertEquals(listOf<Long?>(null), listener.lineages.map { it.lastEditAt })
    }

    @Test
    fun `of two that wrote a copy, the later edit counts`() {
        for ((mine, theirs) in listOf(100L to 200L, 200L to 100L)) {
            val server = FakeSyncServer("alpha\n")
            val store = InMemoryDocumentStore()
            val listener = EditorListener()
            val session = DocumentSyncSession(server.documentId, store, listener, wallClock = { mine })
            server.disconnect(server.connect(session).also { server.pump() })
            session.persist()
            val copy = store.documents.getValue(server.documentId)
            val other = AutomergeTextDocument.load(copy.documentState, "0e".repeat(16).hexToBytes())
            other.applyLocalText("alpha\ntheirs\n")
            store.documents[server.documentId] =
                StoredDocument(other.save(), copy.actorId, copy.epoch, copy.serverHeads, other.headsHex, lastEditAt = theirs)

            session.type("mine\nalpha\n", listener)
            session.persist()

            assertEquals("mine\nalpha\ntheirs\n", session.text)
            assertEquals(200, store.documents.getValue(server.documentId).lastEditAt)
        }
    }

    /**
     * A copy with unsynced edits ("alpha\nlocal\n") whose server heads are replaced, then a server that lost its state
     * and has another text
     */
    private fun newEpochWithServerHeads(serverHeads: List<String>, store: InMemoryDocumentStore, server: FakeSyncServer) {
        val first = DocumentSyncSession(server.documentId, store, EditorListener())
        val connection = server.connect(first)
        server.pump()
        server.disconnect(connection)
        first.onLocalTextChanged("alpha\nlocal\n")
        first.persist()
        val stored = store.documents.getValue(server.documentId)
        store.documents[server.documentId] = StoredDocument(stored.documentState, stored.actorId, stored.epoch, serverHeads)
        server.restartWithLostState("alpha\nserver\n")
    }

    @Test
    fun `without server heads a new epoch takes the server text and keeps the local text, nothing twice`() {
        val server = FakeSyncServer("alpha\n")
        val store = InMemoryDocumentStore()
        newEpochWithServerHeads(emptyList(), store, server)

        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, store, listener)
        listener.editorText = session.text
        server.connect(session)
        server.pump()

        // a rebase from the empty text would have inserted all of the local text again
        assertEquals("alpha\nserver\n", session.text)
        assertEquals("alpha\nserver\n", listener.editorText)
        assertEquals("alpha\nserver\n", server.document.text)
        assertEquals("epoch-2", session.epoch)
        assertEquals(1, listener.keptAside)
        assertEquals(listOf("alpha\nlocal\n"), store.keptTexts(server.documentId).map { it.text })

        session.persist()
        assertEquals("epoch-2", store.documents.getValue(server.documentId).epoch)
    }

    @Test
    fun `server heads the copy does not have are no base for a rebase either`() {
        val server = FakeSyncServer("alpha\n")
        val store = InMemoryDocumentStore()
        newEpochWithServerHeads(listOf("ab".repeat(32)), store, server)

        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, store, listener)
        server.connect(session)
        server.pump()

        assertEquals("alpha\nserver\n", session.text)
        assertEquals(1, listener.keptAside)
        assertEquals(listOf("alpha\nlocal\n"), store.keptTexts(server.documentId).map { it.text })
    }

    @Test
    fun `without server heads a copy with the text of the server is not kept aside`() {
        val server = FakeSyncServer("same\n")
        val store = InMemoryDocumentStore()
        val first = DocumentSyncSession(server.documentId, store, EditorListener())
        server.disconnect(server.connect(first).also { server.pump() })
        first.persist()
        val stored = store.documents.getValue(server.documentId)
        store.documents[server.documentId] = StoredDocument(stored.documentState, stored.actorId, stored.epoch, emptyList())
        server.restartWithLostState("same\n")

        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, store, listener)
        server.connect(session)
        server.pump()

        assertEquals("same\n", session.text)
        assertEquals(0, listener.keptAside)
        assertTrue(store.kept.isEmpty())
    }

    @Test
    fun `the editor gets the text of a new epoch even when a later listener call fails`() {
        val server = FakeSyncServer("alpha\n")
        val store = InMemoryDocumentStore()
        val first = DocumentSyncSession(server.documentId, store, EditorListener())
        server.disconnect(server.connect(first).also { server.pump() })
        first.onLocalTextChanged("alpha\nlocal\n")
        first.persist()
        server.restartWithLostState("ALPHA\n")

        var shown: String? = null
        val session = DocumentSyncSession(server.documentId, store, object : DocumentSyncSession.Listener {
            override fun onTextReplaced(text: String) {
                shown = text
            }

            override fun onLineageChanged(lineage: CopyLineage) = throw IllegalStateException("broken listener")
        })
        server.connect(session)
        assertFailsWith<InitialContentException> { server.pump() }
        assertEquals("ALPHA\nlocal\n", session.text)
        assertEquals(session.text, shown)
    }

    @Test
    fun `an initial-content that fails stops the sync of the old document`() {
        val server = FakeSyncServer("one")
        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), listener)
        val connection = server.connect(session)
        server.pump()
        assertTrue(session.isSyncing)

        // a second initial-content mid-connection, of a new epoch, whose document cannot be loaded
        val broken = Base64.getEncoder().encodeToString("no automerge document".toByteArray())
        server.send(connection, InitialContentMessage(documentId = server.documentId, epoch = "epoch-2", documentState = broken))
        assertFailsWith<InitialContentException> { server.pump() }
        assertFalse(session.isSyncing)
        assertEquals("one", session.text)

        // neither direction syncs with the old sync state anymore
        session.type("one two", listener)
        server.edit("one, the server")
        server.pump()
        assertEquals("one, the server", server.document.text)
        assertEquals("one two", session.text)

        // a new connection starts over
        server.disconnect(connection)
        server.connect(session)
        server.pump()
        assertTrue(session.isSyncing)
        assertEquals(server.document.text, session.text)
        assertTrue(session.text!!.contains("two"))
    }

    @Test
    fun `the server heads follow the acknowledgements of the server while the user keeps typing`() {
        val server = FakeSyncServer("one")
        val store = InMemoryDocumentStore()
        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, store, listener)
        val connection = server.connect(session)
        server.pump()

        session.type("one two", listener)
        val sent = session.version!!.headsHex
        // typed again before the server answered
        assertTrue(session.onLocalTextChanged("one two three"))
        listener.editorText = "one two three"
        // the server takes "two" and answers, then the connection is gone
        assertTrue(server.pumpOnce())
        server.disconnect(connection)

        session.persist()
        assertEquals(sent, store.documents.getValue(server.documentId).serverHeads)
        assertTrue(session.hasUnsyncedChanges)

        // so after a new epoch only "three" is applied again, "two" is in the server text already
        server.restartWithLostState(server.document.text + "\nfour")
        server.connect(session)
        server.pump()
        assertEquals("one two three\nfour", session.text)
    }

    @Test
    fun `remote cursors are resolved and follow remote edits`() {
        val server = FakeSyncServer("hello world")
        val alice = EditorListener()
        val bob = EditorListener()
        val aliceSession = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), alice)
        val bobSession = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), bob)
        server.connect(aliceSession, "alice")
        val bobConnection = server.connect(bobSession, "bob")
        server.pump()

        // bob selects "world"
        bobSession.updateLocalSelection(anchor = 6, head = 11)
        server.pump()

        val peer = alice.peers.single()
        assertEquals("bob", peer.username)
        assertEquals("#123456", peer.color)
        assertEquals(listOf(RemoteSelection(6, 11)), peer.selections)

        // alice inserts in front of bob's selection: it moves along
        aliceSession.type(">> hello world", alice)
        server.pump()
        assertEquals(listOf(RemoteSelection(9, 14)), alice.peers.single().selections)

        server.disconnect(bobConnection)
        server.pump()
        assertTrue(alice.peers.isEmpty())
    }

    @Test
    fun `a caret at the end of the text is shared`() {
        val server = FakeSyncServer("abc")
        val alice = EditorListener()
        val aliceSession = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), alice)
        val bobSession = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), EditorListener())
        server.connect(aliceSession, "alice")
        server.connect(bobSession, "bob")
        server.pump()

        bobSession.updateLocalSelection(3, 3)
        server.pump()
        assertEquals(listOf(RemoteSelection(3, 3)), alice.peers.single().selections)
    }

    @Test
    fun `a presence snapshot lists peers that joined earlier`() {
        val server = FakeSyncServer("abc")
        val first = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), EditorListener())
        server.connect(first, "alice")
        server.pump()
        first.updateLocalSelection(1, 1)
        server.pump()

        val listener = EditorListener()
        server.connect(DocumentSyncSession(server.documentId, InMemoryDocumentStore(), listener), "bob")
        server.pump()

        assertEquals(listOf(RemoteSelection(1, 1)), listener.peers.single().selections)
    }

    @Test
    fun `last positions of a snapshot are resolved and unknown cursors left out`() {
        val server = FakeSyncServer("abc")
        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), listener)
        server.connect(session)
        server.pump()

        session.onMessage(
            """{"type":"presence-snapshot","documentId":"${server.documentId}","peers":[],"lastPositions":[
                {"accountId":"gone","selections":[{"anchor":"end","head":"end"}]},
                {"accountId":"deleted-text","selections":[{"anchor":"nonsense","head":"nonsense"}]},
                {"accountId":"empty","selections":[]},
                {"accountId":"reader","selections":[],"viewport":{"top":"start","bottom":"end"}}
            ]}"""
        )

        assertEquals(
            mapOf(
                "gone" to RemotePosition(RemoteSelection(3, 3), null),
                "reader" to RemotePosition(null, RemoteViewport(0, 3)),
            ),
            listener.lastPositions,
        )
    }

    private fun connectedSession(listener: EditorListener, now: () -> Long = { 0 }): Pair<FakeSyncServer, DocumentSyncSession> {
        val server = FakeSyncServer("abc")
        val session = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), listener, now = now)
        server.connect(session)
        server.pump()
        return server to session
    }

    @Test
    fun `an instance that leaves stays as a ghost with its name and device`() {
        val listener = EditorListener()
        val (server, session) = connectedSession(listener)
        session.onMessage(
            """{"type":"presence","documentId":"${server.documentId}","clientId":"c1","instanceId":"i1","accountId":"a1","username":"bob",
                "selections":[{"anchor":"end","head":"end"}]}"""
        )

        session.onMessage(
            """{"type":"presence-leave","documentId":"${server.documentId}","clientId":"c1","instanceId":"i1","accountId":"a1","deviceName":"Pixel","instanceColor":"#112233",
                "selections":[{"anchor":"end","head":"end"}],"viewport":{"top":"start","bottom":"end"},"ghostMs":60000}"""
        )

        assertTrue(listener.peers.isEmpty())
        val ghost = listener.ghosts.single()
        assertEquals("i1", ghost.instanceId)
        assertEquals("a1", ghost.accountId)
        assertEquals("bob", ghost.username)
        assertEquals("Pixel", ghost.deviceName)
        assertEquals("#112233", ghost.instanceColor)
        assertEquals(listOf(RemoteSelection(3, 3)), ghost.selections)
        assertEquals(RemoteViewport(0, 3), ghost.viewport)
        assertEquals(60000, ghost.remainingMs)
    }

    @Test
    fun `a leave without a position leaves no ghost`() {
        val listener = EditorListener()
        val (server, session) = connectedSession(listener)
        session.onMessage("""{"type":"presence-leave","documentId":"${server.documentId}","clientId":"c1","instanceId":"i1"}""")

        assertTrue(listener.ghosts.isEmpty())
    }

    @Test
    fun `several instances of one account each have a ghost`() {
        val listener = EditorListener()
        val (server, session) = connectedSession(listener)
        listOf("i1", "i2").forEach {
            session.onMessage(
                """{"type":"presence-leave","documentId":"${server.documentId}","clientId":"c-$it","instanceId":"$it","accountId":"a1","ghostMs":60000}"""
            )
        }

        assertEquals(listOf("i1", "i2"), listener.ghosts.map { it.instanceId })
    }

    @Test
    fun `a ghost ends when its instance is back, not with another instance of the account`() {
        val listener = EditorListener()
        val (server, session) = connectedSession(listener)
        session.onMessage(
            """{"type":"presence-leave","documentId":"${server.documentId}","clientId":"c1","instanceId":"i1","accountId":"a1","ghostMs":60000}"""
        )
        assertEquals(1, listener.ghosts.size)

        session.onMessage(
            """{"type":"presence","documentId":"${server.documentId}","clientId":"c2","instanceId":"i2","accountId":"a1","username":"bob","selections":[]}"""
        )
        assertEquals(1, listener.ghosts.size)

        session.onMessage(
            """{"type":"presence","documentId":"${server.documentId}","clientId":"c3","instanceId":"i1","accountId":"a1","username":"bob","selections":[]}"""
        )
        assertTrue(listener.ghosts.isEmpty())
    }

    @Test
    fun `the ghosts of a snapshot have their time left`() {
        var time = 1000L
        val listener = EditorListener()
        val (server, session) = connectedSession(listener) { time }

        session.onMessage(
            """{"type":"presence-snapshot","documentId":"${server.documentId}",
                "peers":[{"documentId":"${server.documentId}","clientId":"c1","instanceId":"i9","accountId":"a1","username":"o","selections":[]}],
                "lastPositions":[{"accountId":"long-gone","selections":[{"anchor":"end","head":"end"}]}],
                "ghosts":[{"instanceId":"i1","accountId":"a1","username":"bob","displayName":"Bob","color":"#112233","instanceColor":"#445566","deviceName":"Pixel",
                    "selections":[],"viewport":{"top":"start","bottom":"end"},"ghostMs":20000}]}"""
        )

        val ghost = listener.ghosts.single()
        assertEquals("i1", ghost.instanceId)
        assertEquals("a1", ghost.accountId)
        assertEquals("Bob", ghost.displayName)
        assertEquals("#445566", ghost.instanceColor)
        assertEquals("Pixel", ghost.deviceName)
        assertEquals(20000, ghost.remainingMs)
        assertTrue(listener.presenceKnown)

        // a later change must not bring back the time, or an expired ghost
        time += 5000
        session.onMessage(
            """{"type":"presence-leave","documentId":"${server.documentId}","clientId":"c1","instanceId":"i9","accountId":"a1","ghostMs":100}"""
        )
        assertEquals(15000, listener.ghosts.first { it.instanceId == "i1" }.remainingMs)
        time += 20000
        session.onMessage(
            """{"type":"presence-leave","documentId":"${server.documentId}","clientId":"c2","instanceId":"i2","accountId":"other","ghostMs":100}"""
        )
        assertEquals(listOf("i2"), listener.ghosts.map { it.instanceId })
    }

    @Test
    fun `a server without instances makes each connection an instance`() {
        val listener = EditorListener()
        val (server, session) = connectedSession(listener)

        session.onMessage(
            """{"type":"presence","documentId":"${server.documentId}","clientId":"c1","accountId":"a1","username":"bob","selections":[]}"""
        )
        assertEquals("c1", listener.peers.single().instanceId)

        session.onMessage(
            """{"type":"presence-leave","documentId":"${server.documentId}","clientId":"c1","accountId":"a1","ghostMs":60000}"""
        )
        assertEquals("c1", listener.ghosts.single().instanceId)
    }

    @Test
    fun `the peers carry their instance, device and color`() {
        val listener = EditorListener()
        val (server, session) = connectedSession(listener)

        session.onMessage(
            """{"type":"presence","documentId":"${server.documentId}","clientId":"c1","instanceId":"i1","deviceName":"Pixel","instanceColor":"#112233",
                "color":"#445566","accountId":"a1","username":"bob","selections":[]}"""
        )

        val peer = listener.peers.single()
        assertEquals("i1", peer.instanceId)
        assertEquals("Pixel", peer.deviceName)
        assertEquals("#112233", peer.instanceColor)
        assertEquals("#445566", peer.color)
    }

    @Test
    fun `peers and ghosts carry the profile picture, a leave keeps the one of the presence`() {
        val listener = EditorListener()
        val (server, session) = connectedSession(listener)

        session.onMessage(
            """{"type":"presence","documentId":"${server.documentId}","clientId":"c1","instanceId":"i1","accountId":"a1","username":"bob",
                "avatar":"0123456789abcdef","selections":[]}"""
        )
        assertEquals("0123456789abcdef", listener.peers.single().avatar)

        session.onMessage(
            """{"type":"presence-leave","documentId":"${server.documentId}","clientId":"c1","instanceId":"i1","accountId":"a1",
                "selections":[{"anchor":"end","head":"end"}],"ghostMs":60000}"""
        )
        assertEquals("0123456789abcdef", listener.ghosts.single().avatar)

        session.onMessage(
            """{"type":"presence-snapshot","documentId":"${server.documentId}",
                "ghosts":[{"instanceId":"i2","accountId":"a2","username":"anna","avatar":"fedcba9876543210","selections":[],"ghostMs":20000}]}"""
        )
        assertEquals("fedcba9876543210", listener.ghosts.single { it.instanceId == "i2" }.avatar)
    }

    @Test
    fun `peers of a snapshot and of a presence name their agent`() {
        val listener = EditorListener()
        val (server, session) = connectedSession(listener)

        session.onMessage(
            """{"type":"presence-snapshot","documentId":"${server.documentId}","peers":[
                {"documentId":"${server.documentId}","clientId":"agent-0123456789ab","instanceId":"i1","accountId":"a1","username":"bob","deviceName":"Claude Code",
                 "agent":{"tokenId":"t1","name":"Claude Code"},"selections":[]}
            ]}"""
        )
        assertEquals(RemoteAgent("t1", "Claude Code"), listener.peers.single().agent)

        session.onMessage(
            """{"type":"presence","documentId":"${server.documentId}","clientId":"c2","instanceId":"i2","accountId":"a1","username":"bob",
                "selections":[]}"""
        )
        assertEquals(null, listener.peers.single { it.instanceId == "i2" }.agent)
    }

    @Test
    fun `hello names the instance and its color, the same after a reconnect`() {
        val session = DocumentSyncSession("doc", InMemoryDocumentStore(), EditorListener(), instanceId = "0f".repeat(16))
        session.updateLocalColor("#112233")
        val sent = mutableListOf<String>()

        session.onConnected(send = { sent += it })
        session.onDisconnected()
        session.onConnected(send = { sent += it })

        assertEquals(2, sent.size)
        sent.forEach {
            assertTrue(it.contains("\"instanceId\":\"${"0f".repeat(16)}\""), it)
            assertTrue(it.contains("\"instanceColor\":\"#112233\""), it)
        }
    }

    @Test
    fun `an old connection of this instance is no peer`() {
        val listener = EditorListener()
        val server = FakeSyncServer("abc")
        val session = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), listener, instanceId = "mine")
        server.connect(session)
        server.pump()

        session.onMessage(
            """{"type":"presence","documentId":"${server.documentId}","clientId":"c1","instanceId":"mine","accountId":"a1","username":"me","selections":[]}"""
        )
        assertTrue(listener.peers.isEmpty())

        session.onMessage(
            """{"type":"presence","documentId":"${server.documentId}","clientId":"c2","instanceId":"other","accountId":"a1","username":"me","selections":[]}"""
        )
        assertEquals(listOf("other"), listener.peers.map { it.instanceId })
    }

    @Test
    fun `the id the server uses goes before the one asked for`() {
        val server = FakeSyncServer("abc")
        server.instanceIdInUse = "c-7"
        val session = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), EditorListener(), instanceId = "mine")
        assertEquals("mine", session.instanceIdInUse)

        server.connect(session)
        server.pump()

        assertEquals("c-7", session.instanceIdInUse)
    }

    @Test
    fun `a new instance id is what the server accepts`() {
        val first = newInstanceId()
        assertTrue(first.matches(Regex("^[0-9a-f]{32}$")), first)
        assertNotEquals(first, newInstanceId())
    }

    @Test
    fun `a color is sent, and clearing it is an explicit null, because a missing one keeps the last`() {
        val (server, session) = connectedSession(EditorListener())

        session.updateLocalColor("#112233")
        server.pump()
        val set = server.receivedPresences.last()
        assertTrue(set.contains("\"instanceColor\":\"#112233\""), set)

        session.updateLocalColor(null)
        server.pump()
        val cleared = server.receivedPresences.last()
        assertTrue(cleared.contains("\"instanceColor\":null"), cleared)
    }

    @Test
    fun `presence is not known while disconnected`() {
        val listener = EditorListener()
        val (server, session) = connectedSession(listener)
        assertTrue(listener.presenceKnown)
        session.onMessage(
            """{"type":"presence-leave","documentId":"${server.documentId}","clientId":"c1","instanceId":"i1","accountId":"a1","ghostMs":60000}"""
        )

        session.onDisconnected()

        assertFalse(listener.presenceKnown)
        assertTrue(listener.ghosts.isEmpty())
    }

    @Test
    fun `the viewport reaches other users`() {
        val server = FakeSyncServer("abc")
        val aliceListener = EditorListener()
        server.connect(DocumentSyncSession(server.documentId, InMemoryDocumentStore(), aliceListener), "alice")
        val bob = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), EditorListener())
        server.connect(bob, "bob")
        server.pump()

        bob.updateLocalViewport(1, 2)
        server.pump()

        assertEquals(RemoteViewport(1, 2), aliceListener.peers.single().viewport)
    }

    @Test
    fun `a viewport that goes away is sent as an explicit null, because a missing one keeps the last`() {
        val listener = EditorListener()
        val (server, session) = connectedSession(listener)

        session.updateLocalViewport(null, null)
        server.pump()

        val sent = server.receivedPresences.last()
        assertTrue(sent.contains("\"viewport\":null"), sent)
    }

    @Test
    fun `readers cannot edit`() {
        val server = FakeSyncServer("abc", readOnly = true)
        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), listener)
        server.connect(session)
        server.pump()

        assertTrue(listener.readOnly)
        assertFalse(session.onLocalTextChanged("changed"))
        assertEquals("abc", session.text)
    }

    @Test
    fun `a deleted document keeps its local copy`() {
        val server = FakeSyncServer("abc")
        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), listener)
        val connection = server.connect(session)
        server.pump()

        server.sendRaw(connection, """{"type":"document-deleted","documentId":"doc-1"}""")
        server.pump()

        assertTrue(listener.deleted)
        assertEquals("abc", session.text)
    }

    @Test
    fun `offline edits merge with the links a move rewrote while the app was offline`() {
        val server = FakeSyncServer("# Title\n\nSome text.\n")

        // first app process: load the document, go offline, edit, persist, die
        run {
            val session = DocumentSyncSession(server.documentId, FileDocumentStore(tempDir), EditorListener())
            val connection = server.connect(session)
            server.pump()
            server.disconnect(connection)
            assertTrue(session.onLocalTextChanged("# Title\n\nSome text.\nWritten offline.\n"))
            session.persist()
        }

        // meanwhile the document moves on the server: it keeps its id, and the move rewrites a link in it
        server.edit("# Title\n\nSome text, rewritten by the move.\n")

        // second app process
        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, FileDocumentStore(tempDir), listener)
        listener.editorText = session.text
        server.connect(session)
        server.pump()

        val expected = "# Title\n\nSome text, rewritten by the move.\nWritten offline.\n"
        assertEquals("epoch-1", server.receivedHellos.last().epoch)
        assertEquals(expected, server.document.text)
        assertEquals(expected, session.text)
        assertEquals(expected, listener.editorText)
    }

    @Test
    fun `persisting never overwrites a copy that a background upload wrote meanwhile`() {
        val server = FakeSyncServer("abc")
        val store = FileDocumentStore(tempDir)
        // a copy with an offline edit
        run {
            val session = DocumentSyncSession(server.documentId, store, EditorListener())
            val connection = server.connect(session)
            server.pump()
            server.disconnect(connection)
            assertTrue(session.onLocalTextChanged("offline abc"))
            session.persist()
        }
        val uploaded = store.load("doc-1")!!
        store.save("doc-1", uploaded.let { copy ->
            // the older state, as the open editor loaded it
            val doc = AutomergeTextDocument.load(server.document.save(), copy.actorId.hexToBytes())
            StoredDocument(doc.save(), "0e".repeat(16), copy.epoch, copy.serverHeads)
        })

        // an editor has it open while someone else writes the copy with the offline edit
        val listener = EditorListener()
        val session = DocumentSyncSession("doc-1", store, listener)
        listener.editorText = session.text
        assertTrue(session.onLocalTextChanged("abc typed"))
        listener.editorText = "abc typed"
        store.save("doc-1", uploaded)
        session.persist()

        val text = AutomergeTextDocument.load(store.load("doc-1")!!.documentState).text
        assertEquals("offline abc typed", text)
        assertEquals(text, session.text)
        assertEquals(text, listener.editorText)
        assertTrue(store.backups().isEmpty())
    }

    @Test
    fun `persisting keeps a stored copy of another lineage as a backup`() {
        val server = FakeSyncServer("abc")
        val store = InMemoryDocumentStore()
        val session = DocumentSyncSession(server.documentId, store, EditorListener())
        server.connect(session)
        server.pump()
        session.persist()

        val foreign = StoredDocument(FakeSyncServer("other").document.save(), "0f".repeat(16), "epoch-9", emptyList())
        store.save("doc-1", foreign)
        assertTrue(session.onLocalTextChanged("abc typed"))
        session.persist()

        assertEquals(listOf(foreign), store.backups)
        assertEquals("abc typed", AutomergeTextDocument.load(store.load("doc-1")!!.documentState).text)
    }

    @Test
    fun `unknown message types are ignored`() {
        val server = FakeSyncServer("abc")
        val session = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), EditorListener())
        val connection = server.connect(session)
        server.sendRaw(connection, """{"type":"something-new","foo":1}""")
        server.pump()
        assertEquals("abc", session.text)
    }

    @Test
    fun `after a panic of Automerge the copy is loaded again from the store, and the server brings back what it got`() {
        val server = FakeSyncServer("one")
        val listener = EditorListener()
        val session = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), listener)
        val connection = server.connect(session)
        server.pump()
        session.type("one two", listener)
        server.pump()
        session.persist()
        session.type("one two three", listener)
        server.pump()

        session.reloadAfterPanic()
        server.disconnect(connection)
        assertEquals("one two", session.text)
        assertEquals("one two", listener.editorText)

        server.connect(session)
        server.pump()
        assertEquals("one two three", session.text)
        assertEquals("one two three", listener.editorText)
    }

    @Test
    fun `the presence goes out after the edits it points into`() {
        val server = FakeSyncServer("abc")
        val alice = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), EditorListener())
        val seen = mutableListOf<List<RemoteSelection>>()
        val bob = DocumentSyncSession(server.documentId, InMemoryDocumentStore(), object : DocumentSyncSession.Listener {
            override fun onPeersChanged(peers: List<RemotePeer>) {
                peers.singleOrNull()?.let { seen += it.selections }
            }
        })
        server.connect(alice, username = "alice")
        server.connect(bob, username = "bob")
        server.pump()
        seen.clear()

        // typed, and the throttled cursor goes out before the timer of the batched sync
        assertTrue(alice.onLocalTextChanged("abXc"))
        alice.updateLocalPresence(selection = Pair<Int?, Int?>(3, 3), viewport = null)
        alice.flushSync()
        server.pump()

        assertEquals("abXc", bob.text)
        // never resolved in the text without the X, where it would be one too far to the left
        assertEquals(listOf(listOf(RemoteSelection(3, 3))), seen.filter { it.isNotEmpty() }.distinct())
    }
}
