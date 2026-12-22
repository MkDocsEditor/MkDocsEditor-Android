package de.markusressel.mkdocsrestclient.sync.automerge

import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Automerge documents are native memory that no garbage collector frees, so the session has to */
class ClosedDocumentTest {

    private val listener = object : DocumentSyncSession.Listener {}

    private fun Any.field(name: String): Any? =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    /** the document the session has in memory now */
    private fun DocumentSyncSession.document() = field("local")!!.field("document") as AutomergeTextDocument

    private fun Any.isFreed() = !(field("pointer") as java.util.Optional<*>).isPresent
    private fun AutomergeTextDocument.isFreed() = document.isFreed()

    /** holds the work of the session, to end the connection before its result is taken */
    private class HeldRunner : BackgroundRunner {
        var work: (() -> Any?)? = null
        var done: ((Result<Any?>) -> Unit)? = null
        var unused: ((Any?) -> Unit)? = null

        @Suppress("UNCHECKED_CAST")
        override fun <T> run(work: () -> T, done: (Result<T>) -> Unit, unused: (T) -> Unit) {
            this.work = work
            this.done = { done(it as Result<T>) }
            this.unused = { unused(it as T) }
        }
    }

    private fun connected(server: FakeSyncServer, store: LocalDocumentStore, runner: BackgroundRunner = BackgroundRunner.INLINE) =
        DocumentSyncSession(server.documentId, store, listener, background = runner).also {
            connection = server.connect(it)
            server.pump()
        }

    private var connection: FakeSyncServer.Connection? = null

    /** the server comes back with a new epoch for the file, and [session] connects again */
    private fun restart(server: FakeSyncServer, session: DocumentSyncSession, text: String) {
        server.disconnect(connection!!)
        server.restartWithLostState(text)
        server.connect(session)
        server.pump()
    }

    @Test
    fun `closing a session frees its document and its sync state`() {
        val store = InMemoryDocumentStore()
        val session = connected(FakeSyncServer("alpha\n"), store)
        val document = session.document()
        val syncState = session.field("syncState")!!
        val version = session.version!!
        session.persist()

        session.close()

        assertTrue(document.isFreed())
        assertTrue(syncState.isFreed())
        // what still calls it finds no document instead of a freed one
        assertNull(session.text)
        assertNull(session.version)
        assertNull(session.applyLocalEdit(version, "alpha\n", listOf(TextSplice(0, 0, "x"))))
        session.flushSync()
        session.persist()
        session.close()
        assertEquals("alpha\n", store.textOrNull(session.documentId))
    }

    @Test
    fun `losing the connection frees the sync state and keeps the document`() {
        val session = connected(FakeSyncServer("alpha\n"), InMemoryDocumentStore())
        val syncState = session.field("syncState")!!

        session.onDisconnected()

        assertTrue(syncState.isFreed())
        assertEquals("alpha\n", session.text)
    }

    @Test
    fun `a new lineage frees the old document`() {
        val server = FakeSyncServer("alpha\n")
        val session = connected(server, InMemoryDocumentStore())
        val old = session.document()

        restart(server, session, "alpha\nbeta\n")

        assertEquals("alpha\nbeta\n", session.text)
        assertTrue(old.isFreed())
        assertFalse(session.document().isFreed())
    }

    @Test
    fun `a new lineage for a copy that was loaded again meanwhile is freed`() {
        val server = FakeSyncServer("alpha\n")
        val runner = HeldRunner()
        val session = connected(server, InMemoryDocumentStore(), runner)
        session.persist()
        restart(server, session, "alpha\nbeta\n")
        val prepared = runner.work!!()!!

        session.reloadAfterPanic()
        assertFailsWith<InitialContentException> { runner.done!!(Result.success(prepared)) }

        assertTrue((prepared.field("document") as AutomergeTextDocument).isFreed())
        assertFalse(session.document().isFreed())
        assertEquals("alpha\n", session.text)
    }

    @Test
    fun `a new lineage that came too late is freed, and the copy stays`() {
        val server = FakeSyncServer("alpha\n")
        val runner = HeldRunner()
        val session = connected(server, InMemoryDocumentStore(), runner)

        restart(server, session, "alpha\nbeta\n")
        val prepared = runner.work!!()!!
        runner.unused!!(prepared)

        assertTrue((prepared.field("document") as AutomergeTextDocument).isFreed())
        assertEquals("alpha\n", session.text)
    }
}
