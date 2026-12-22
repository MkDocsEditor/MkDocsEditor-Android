package de.markusressel.mkdocsrestclient.sync.automerge

import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FileDocumentStoreTest {

    @Test
    fun `documents survive a new store instance`() {
        val dir = createTempDirectory("store").toFile()
        try {
            FileDocumentStore(dir).save(
                "a/b c",
                StoredDocument(byteArrayOf(1, 2, 3), "00ff", "e1", listOf("abcd")),
            )

            val store = FileDocumentStore(dir)
            val loaded = requireNotNull(store.load("a/b c"))
            assertEquals(listOf<Byte>(1, 2, 3), loaded.documentState.toList())
            assertEquals("00ff", loaded.actorId)
            assertEquals("e1", loaded.epoch)
            assertEquals(listOf("abcd"), loaded.serverHeads)

            assertNull(store.load("missing"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `contains knows a stored document and a missing one`() {
        val store = FileDocumentStore(createTempDirectory("store").toFile())
        store.save("a/b c", StoredDocument(byteArrayOf(1, 2, 3), "00ff", "e1", listOf("abcd")))
        assertEquals(true, store.contains("a/b c"))
        assertEquals(false, store.contains("missing"))
    }

    @Test
    fun `kept texts survive a new store instance, add up and go when discarded`() {
        val dir = createTempDirectory("store").toFile()
        try {
            val store = FileDocumentStore(dir)
            store.save("a/b c", StoredDocument(byteArrayOf(1), "00ff", "e1", emptyList()))
            store.keepText(KeptText("a/b c", "first", keptAt = 1, origin = "host:1"))
            store.keepText(KeptText("a/b c", "second", keptAt = 2, origin = "host:1"))
            assertEquals(setOf("a/b c"), store.keptTextIds.value)

            val again = FileDocumentStore(dir)
            assertEquals(emptySet(), again.keptTextIds.value)
            again.scanUnsynced()
            assertEquals(setOf("a/b c"), again.keptTextIds.value)
            assertEquals(listOf("first", "second"), again.keptTexts("a/b c").map { it.text })

            val first = again.keptTexts("a/b c").take(1)
            again.discardKeptTexts("a/b c", only = first)
            assertEquals(listOf("second"), again.keptTexts("a/b c").map { it.text })
            assertEquals(setOf("a/b c"), again.keptTextIds.value)
            again.discardKeptTexts("a/b c", only = first)
            assertEquals(1, again.keptTexts("a/b c").size)
            again.discardKeptTexts("a/b c", only = again.keptTexts("a/b c"))
            assertEquals(emptyList(), again.keptTexts("a/b c"))
            assertEquals(emptySet(), again.keptTextIds.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a text is kept once, also when what follows failed and runs again`() {
        val store = FileDocumentStore(createTempDirectory("store").toFile())
        store.keepText(KeptText("a", "mine", keptAt = 1, origin = "host:1"))
        store.keepText(KeptText("a", "mine", keptAt = 2, origin = "host:1"))
        store.keepText(KeptText("a", "mine", keptAt = 3, origin = "other:1"))
        assertEquals(listOf(1L, 3L), store.keptTexts("a").map { it.keptAt })
    }

    @Test
    fun `the kept texts of a removed server go with its copies`() {
        val store = FileDocumentStore(createTempDirectory("store").toFile())
        store.keepText(KeptText("a", "of the removed server", keptAt = 1, origin = "old:1"))
        store.keepText(KeptText("b", "of another server", keptAt = 1, origin = "other:1"))
        store.deleteCopiesOf("old:1")
        assertEquals(emptyList(), store.keptTexts("a"))
        assertEquals(1, store.keptTexts("b").size)
    }

    @Test
    fun `a removed server takes only its own texts from a document with texts of several servers`() {
        val store = FileDocumentStore(createTempDirectory("store").toFile())
        store.keepText(KeptText("a", "of the removed server", keptAt = 1, origin = "old:1"))
        store.keepText(KeptText("a", "of another server", keptAt = 2, origin = "other:1"))
        assertEquals(setOf("a"), store.pagesToLose("old:1"))
        store.deleteCopiesOf("old:1")
        assertEquals(listOf("of another server"), store.keptTexts("a").map { it.text })
        assertEquals(emptySet(), store.pagesToLose("old:1"))
        assertEquals(setOf("a"), store.pagesToLose("other:1"))
    }

    @Test
    fun `old backups of replaced copies are pruned, recent ones stay`() {
        val dir = createTempDirectory("store").toFile()
        val store = FileDocumentStore(dir)
        store.save("a", StoredDocument(byteArrayOf(1), "00ff", "e1", emptyList()))
        store.keepAside("a")
        store.save("b", StoredDocument(byteArrayOf(2), "00ff", "e1", emptyList()))
        store.keepAside("b")
        val (old, recent) = store.backups()
        old.setLastModified(System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(200))

        store.scanUnsynced()
        assertEquals(listOf(recent), store.backups())
        dir.deleteRecursively()
    }

    @Test
    fun `kept texts count as pages to lose, of their server only`() {
        val store = FileDocumentStore(createTempDirectory("store").toFile())
        store.keepText(KeptText("a", "kept", keptAt = 1, origin = "one:1"))
        store.keepText(KeptText("b", "kept", keptAt = 1, origin = "two:1"))
        assertEquals(setOf("a", "b"), store.pagesToLose(null))
        assertEquals(setOf("a"), store.pagesToLose("one:1"))
    }

    private fun copyOf(text: String): StoredDocument {
        val document = AutomergeTextDocument.create(text, ByteArray(16) { 1 })
        return StoredDocument(document.save(), "01".repeat(16), "e1", emptyList(), document.headsHex, "host:1")
    }

    @Test
    fun `the time of the newest edit is stored only while the server lacks an edit`() {
        val store = FileDocumentStore(createTempDirectory("store").toFile())
        val copy = copyOf("text")
        fun saved(serverHeads: List<String>): Long? {
            store.save("a", StoredDocument(copy.documentState, copy.actorId, copy.epoch, serverHeads, copy.heads, lastEditAt = 7))
            return store.load("a")!!.lastEditAt
        }
        assertEquals(7, saved(serverHeads = emptyList()))
        assertNull(saved(serverHeads = copy.heads!!))
    }

    @Test
    fun `a damaged copy is told from one that can't be read now`() {
        val dir = createTempDirectory("store").toFile()
        val store = FileDocumentStore(dir)
        val file = File(dir, "a.json")
        store.save("a", copyOf("text"))
        val json = file.readText()
        for (broken in listOf(json.take(json.length / 2), "", "null", "{}", json.replace("\"documentState\":\"", "\"documentState\":\"%%"))) {
            file.writeText(broken)
            assertTrue(assertFailsWith<UnreadableCopyException> { store.load("a") }.damaged, broken)
            assertNull(store.loadOrNull("a"))
            assertNull(store.textOrNull("a"))
        }
        file.delete()
        // reading a directory fails like a storage that does not answer
        file.mkdirs()
        assertFalse(assertFailsWith<UnreadableCopyException> { store.load("a") }.damaged)
        assertFailsWith<UnreadableCopyException> { store.update("a") { copyOf("new") } }
        assertTrue(store.backups().isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `a damaged copy does not end the scan of the others`() {
        val dir = createTempDirectory("store").toFile()
        val store = FileDocumentStore(dir)
        store.save("a", copyOf("text"))
        store.save("b", copyOf("text"))
        val file = File(dir, "a.json")
        // valid JSON, but no copy
        file.writeText(file.readText().replace("\"documentState\":\"", "\"documentState\":\"%%"))

        store.scanUnsynced()

        assertEquals(setOf("b"), store.unsyncedIds.value)
        assertEquals(listOf("b"), store.unsyncedOf("host:1"))
        store.deleteCopiesOf("host:1")
        assertTrue(store.contains("a"))
        dir.deleteRecursively()
    }

    @Test
    fun `an open page writes its text over a damaged copy, whose bytes go to the backups`() {
        val dir = createTempDirectory("store").toFile()
        val store = FileDocumentStore(dir)
        store.save("a", copyOf("text"))
        val session = DocumentSyncSession("a", store, object : DocumentSyncSession.Listener {})
        File(dir, "a.json").writeText("{\"documentId\":\"a")
        session.applyLocalEdit(session.version!!, "text", listOf(TextSplice(4, 0, " and more")))

        session.persist()

        assertEquals("text and more", store.textOrNull("a"))
        assertEquals(listOf("{\"documentId\":\"a"), store.backups().map { it.readText() })
        dir.deleteRecursively()
    }

    @Test
    fun `a session does not start without a copy that can't be read`() {
        val dir = createTempDirectory("store").toFile()
        val store = FileDocumentStore(dir)
        val copy = copyOf("text")
        store.save("a", StoredDocument(ByteArray(20) { 1 }, copy.actorId, copy.epoch, copy.serverHeads, copy.heads, copy.origin))

        assertTrue(assertFailsWith<UnreadableCopyException> { DocumentSyncSession("a", store, object : DocumentSyncSession.Listener {}) }.damaged)

        assertTrue(store.contains("a"))
        dir.deleteRecursively()
    }
}
