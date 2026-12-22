package de.markusressel.mkdocsrestclient.sync.automerge

import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import java.io.File
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pages created on this device: their copy until and after the server registered them */
class NewPageTest {

    private val tempDir: File = createTempDirectory("new-page").toFile()
    private val store = FileDocumentStore(tempDir)
    private val server = FakeSyncServer("", documentId = PAGE)

    @AfterTest
    fun cleanUp() {
        tempDir.deleteRecursively()
    }

    private class Listener : DocumentSyncSession.Listener {
        val lineages = mutableListOf<CopyLineage>()
        var keptAside = 0
        override fun onLineageChanged(lineage: CopyLineage) {
            lineages += lineage
        }

        override fun onLocalEditsKeptAside() {
            keptAside++
        }
    }

    private fun session(listener: DocumentSyncSession.Listener = Listener()) = DocumentSyncSession(PAGE, store, listener, origin = "wiki:443")

    private fun registerStored(): PageAdoption = server.register(store.load(PAGE)!!.documentState)

    @Test
    fun `a new page is stored as unregistered, with all of its text unsynced`() {
        store.create(PAGE, "# New\n", "wiki:443")

        val copy = assertNotNull(store.load(PAGE))
        assertTrue(copy.isUnregistered)
        assertTrue(copy.hasUnsyncedChanges)
        assertEquals(setOf(PAGE), store.unsyncedIds.value)
        assertEquals(setOf(PAGE), store.unregisteredIds.value)
        assertEquals("# New\n", session().text)

        val restarted = FileDocumentStore(tempDir).also { it.scanUnsynced() }
        assertEquals(setOf(PAGE), restarted.unregisteredIds.value)
    }

    @Test
    fun `an unregistered page never says hello`() {
        store.create(PAGE, "text", "wiki:443")
        assertFailsWith<IllegalStateException> { session().onConnected({ }) }
    }

    @Test
    fun `text typed between the registration and its answer is sent, page closed`() {
        store.create(PAGE, "one\n", "wiki:443")
        val adoption = registerStored()
        session().apply {
            onLocalTextChanged("one\ntwo\n")
            persist()
        }

        store.adopt(PAGE, adoption)

        assertEquals(emptySet(), store.unregisteredIds.value)
        assertEquals(setOf(PAGE), store.unsyncedIds.value, "the background upload takes it from here")
        // after a restart
        val session = DocumentSyncSession(PAGE, FileDocumentStore(tempDir), Listener(), origin = "wiki:443")
        server.connect(session)
        server.pump()
        assertEquals("one\ntwo\n", server.document.text)
        assertFalse(session.hasUnsyncedChanges)
    }

    @Test
    fun `text typed between the registration and its answer is sent, page open`() {
        store.create(PAGE, "one\n", "wiki:443")
        val listener = Listener()
        val session = session(listener)
        val adoption = registerStored()
        session.onLocalTextChanged("one\ntwo\n")

        // the app writes the answer into the stored copy, then tells the session
        store.adopt(PAGE, adoption)
        session.adopt(adoption)
        session.onLocalTextChanged("one\ntwo\nthree\n")
        session.persist()

        assertEquals("adopted", store.load(PAGE)!!.epoch)
        assertEquals(adoption.heads, store.load(PAGE)!!.serverHeads)
        assertEquals(listOf("adopted"), listener.lineages.map { it.epoch })
        server.connect(session)
        server.pump()
        assertEquals("one\ntwo\nthree\n", server.document.text)
        assertEquals("adopted", server.receivedHellos.last().epoch)
        assertTrue(store.backups().isEmpty())
    }

    @Test
    fun `a session that did not hear of the answer never undoes it in the store`() {
        store.create(PAGE, "one\n", "wiki:443")
        val session = session()
        val adoption = registerStored()
        store.adopt(PAGE, adoption)

        session.onLocalTextChanged("one\ntwo\n")
        session.persist()

        val copy = store.load(PAGE)!!
        assertEquals("adopted", copy.epoch)
        assertEquals(adoption.heads, copy.serverHeads)
        assertFalse(session.isUnregistered)
        assertTrue(store.backups().isEmpty())
        assertEquals("one\ntwo\n", session().text)
    }

    @Test
    fun `an answer that arrives while the session writes the copy is not lost`() {
        store.create(PAGE, "one\n", "wiki:443")
        val adoption = registerStored()
        val answers = mutableListOf<Thread>()

        /** at the worst moment: the stored copy was read, and the new one is not written yet */
        fun answerNow() {
            if (answers.isEmpty()) answers += thread { store.adopt(PAGE, adoption) }.also { it.join(200) }
        }

        var writing = false
        val racing = object : LocalDocumentStore by store {
            override fun load(documentId: String) = store.load(documentId).also { if (writing) answerNow() }

            override fun update(documentId: String, change: (StoredDocument?) -> StoredDocument) = store.update(documentId) {
                answerNow()
                change(it)
            }
        }
        val session = DocumentSyncSession(PAGE, racing, Listener(), origin = "wiki:443")
        session.onLocalTextChanged("one\ntwo\n")

        writing = true
        session.persist()
        answers.single().join()

        assertFalse(store.load(PAGE)!!.isUnregistered)
        assertEquals("one\ntwo\n", session().text)
    }

    @Test
    fun `an answer that only reached the session wins over the stored copy`() {
        store.create(PAGE, "one\n", "wiki:443")
        val session = session()
        // another state of the same page got into the store, for example by an earlier editor
        session().apply {
            onLocalTextChanged("one\nx\n")
            persist()
        }
        session.adopt(server.register(session.let { store.load(PAGE)!!.documentState }).let { it.copy(heads = store.load(PAGE)!!.heads!!) })
        session.persist()

        assertEquals("adopted", store.load(PAGE)!!.epoch)
        assertTrue(store.backups().isEmpty())
    }

    @Test
    fun `heads the copy lacks keep exactly the local text`() {
        store.create(PAGE, "mine\n", "wiki:443")
        val other = AutomergeTextDocument.create("theirs, longer\n", randomActorId(java.security.SecureRandom()).hexToBytes())
        val adoption = server.register(other.save())

        val copy = assertNotNull(store.adopt(PAGE, adoption))
        assertTrue(copy.serverHeadsUnusable)
        assertTrue(copy.hasUnsyncedChanges)

        val listener = Listener()
        val session = session(listener)
        server.connect(session)
        server.pump()

        assertNull(server.receivedHellos.last().epoch)
        assertEquals("mine\n", session.text)
        assertEquals("mine\n", server.document.text)
        assertEquals(0, listener.keptAside)
        session.persist()
        assertFalse(store.load(PAGE)!!.serverHeadsUnusable)
        assertFalse(session.hasUnsyncedChanges)
    }

    @Test
    fun `a second answer changes nothing`() {
        store.create(PAGE, "one\n", "wiki:443")
        val adoption = registerStored()
        store.adopt(PAGE, adoption)
        store.adopt(PAGE, PageAdoption("later", listOf("00")))
        assertEquals("adopted", store.load(PAGE)!!.epoch)
    }

    @Test
    fun `a session of a discarded page does not bring its copy back`() {
        store.create(PAGE, "one\n", "wiki:443")
        val session = session()
        session.onLocalTextChanged("one\ntwo\n")

        store.discard(PAGE)
        session.persist()

        assertNull(store.load(PAGE))
        assertEquals(emptySet(), store.unsyncedIds.value)
        assertEquals(emptySet(), store.unregisteredIds.value)
    }

    @Test
    fun `lines end with a line feed only, the server takes no others`() {
        store.create(PAGE, "one\r\ntwo\rthree", "wiki:443")
        val session = session()
        assertEquals("one\ntwo\nthree", session.text)

        val text = session.text!!
        assertNotNull(session.applyLocalEdit(session.version!!, text, listOf(TextSplice(4, 0, "\r\nand\r"))))

        assertEquals("one\n\nand\ntwo\nthree", session.text)
        session.persist()
        assertEquals("one\n\nand\ntwo\nthree", session().text)
    }

    @Test
    fun `an emoji in the first text survives`() {
        store.create(PAGE, "Party \uD83C\uDF89\n", "wiki:443")
        assertEquals("Party \uD83C\uDF89\n", session().text)
    }

    private companion object {
        const val PAGE = "0b6e3c1e-5c0f-4f0e-9d7a-0d3c1b2a4f5e"
    }
}
