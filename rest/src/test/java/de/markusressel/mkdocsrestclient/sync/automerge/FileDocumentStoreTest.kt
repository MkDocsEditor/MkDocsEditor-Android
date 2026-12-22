package de.markusressel.mkdocsrestclient.sync.automerge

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

            again.discardKeptTexts("a/b c")
            assertEquals(emptyList(), again.keptTexts("a/b c"))
            assertEquals(emptySet(), again.keptTextIds.value)
        } finally {
            dir.deleteRecursively()
        }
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
}
