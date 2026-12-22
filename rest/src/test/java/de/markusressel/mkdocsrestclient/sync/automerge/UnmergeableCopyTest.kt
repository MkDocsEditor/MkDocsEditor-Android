package de.markusressel.mkdocsrestclient.sync.automerge

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Two sessions made changes with the same actor without knowing each other. The app does not let that happen (one
 * document per copy), so this is only about what is left of the text if it ever does.
 */
class UnmergeableCopyTest {

    @TempDir
    lateinit var directory: File

    private val server = FakeSyncServer("start\n")

    private val store by lazy { FileDocumentStore(directory) }

    private var keptAside = 0

    private fun open() = DocumentSyncSession(server.documentId, store, object : DocumentSyncSession.Listener {
        override fun onLocalEditsKeptAside() {
            // the listener reads the texts right away
            assertTrue(store.keptTexts(server.documentId).isNotEmpty())
            keptAside++
        }
    }, origin = "wiki:443")

    private fun synced(): DocumentSyncSession = open().also {
        val connection = server.connect(it)
        server.pump()
        it.persist()
        server.disconnect(connection)
    }

    /** as another session of an older app would have done it: a session makes its changes with a new actor now */
    private fun typeWithSameActor(text: String) = store.load(server.documentId)!!.let { copy ->
        val document = AutomergeTextDocument.load(copy.documentState, copy.actorId.hexToBytes())
        document.applyLocalText(text)
        store.save(
            server.documentId,
            StoredDocument(document.save(), copy.actorId, copy.epoch, copy.serverHeads, document.headsHex, copy.origin),
        )
    }

    @Test
    fun `a copy that can't be merged leaves its text to the user`() {
        val first = synced()
        typeWithSameActor("start\nin the second\n")
        first.onLocalTextChanged("start\nin the first\n")
        first.persist()

        assertEquals("start\nin the first\n", store.textOrNull(server.documentId))
        val kept = store.keptTexts(server.documentId).single()
        assertEquals("start\nin the second\n", kept.text)
        assertEquals("wiki:443", kept.origin)
        assertEquals(1, keptAside)
        assertEquals(1, store.backups().size)

        first.onLocalTextChanged("start\nin the first\nmore\n")
        first.persist()
        assertEquals(1, keptAside, "told once")
    }

    @Test
    fun `nothing is told when the text is there already`() {
        val first = synced()
        typeWithSameActor("start\nsame\n")
        first.onLocalTextChanged("start\nbefore\nsame\n")
        first.persist()

        assertEquals(emptyList(), store.keptTexts(server.documentId).map { it.text })
        assertEquals(0, keptAside)
        assertEquals(1, store.backups().size)
    }

    @Test
    fun `a text is there only with whole lines in their order`() {
        assertTrue("a\nb\nc\n".hasLinesOf("a\nc"))
        assertTrue("a\nb".hasLinesOf("a\n\nb\n"))
        assertFalse("a\nb".hasLinesOf("b\na"))
        assertFalse("a".hasLinesOf("a\na"))
        assertFalse("a word in a line".hasLinesOf("word"))
        assertTrue("a".hasLinesOf(""))
    }

    /** nothing can be written: a directory is where the temporary file would go */
    private fun fillDevice() = File(directory, "${server.documentId}.json.tmp/file").apply { parentFile!!.mkdirs(); writeText("x") }

    @Test
    fun `a copy that can't be written stays in the store until it can`() {
        val first = synced()
        first.onLocalTextChanged("start\ntyped\n")
        val full = fillDevice()
        assertFailsWith<IOException> { first.persist() }
        first.close()

        assertEquals("start\ntyped\n", store.textOrNull(server.documentId))
        assertEquals("start\n", FileDocumentStore(directory).textOrNull(server.documentId))
        assertEquals(setOf(server.documentId), store.unsyncedIds.value)

        val second = open()
        second.onLocalTextChanged("start\ntyped\nmore\n")
        assertFailsWith<IOException> { second.persist() }
        assertEquals("start\ntyped\nmore\n", store.textOrNull(server.documentId))

        full.parentFile!!.deleteRecursively()
        store.scanUnsynced()
        assertEquals("start\ntyped\nmore\n", FileDocumentStore(directory).textOrNull(server.documentId))
        assertEquals(0, store.backups().size)
    }

    @Test
    fun `a copy that was given up does not come back once there is space`() {
        val session = synced()
        session.onLocalTextChanged("start\ntyped\n")
        val full = fillDevice()
        assertFailsWith<IOException> { session.persist() }
        full.parentFile!!.deleteRecursively()

        store.discard(server.documentId)
        store.scanUnsynced()

        assertFalse(store.contains(server.documentId))
        assertEquals(emptySet(), store.unsyncedIds.value)
    }
}
