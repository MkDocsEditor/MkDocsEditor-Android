package de.markusressel.mkdocsrestclient.sync.automerge

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileDocumentStoreTest {

    @Test
    fun `documents survive a new store instance and can be moved`() {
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

            store.move("a/b c", "new-id")
            assertNull(store.load("a/b c"))
            assertEquals("e1", store.load("new-id")?.epoch)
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
    fun `moving onto a copy of the same lineage merges both`() {
        val dir = createTempDirectory("store").toFile()
        try {
            val store = FileDocumentStore(dir)
            val base = FakeSyncServer("base").document.save()
            val actor = "0b".repeat(16)
            // two copies that share the start and each have their own edit
            val a = AutomergeTextDocument.load(base, actor.hexToBytes()).apply { applyLocalText("base A") }
            val b = AutomergeTextDocument.load(base, "0c".repeat(16).hexToBytes()).apply { applyLocalText("B base") }
            store.save("old", StoredDocument(a.save(), actor, "e1", listOf("aa")))
            store.save("new", StoredDocument(b.save(), "0c".repeat(16), "e1", listOf("bb")))

            store.move("old", "new")

            assertEquals(listOf("new"), store.ids())
            val merged = requireNotNull(store.load("new"))
            assertEquals("B base A", AutomergeTextDocument.load(merged.documentState).text)
            assertEquals("0c".repeat(16), merged.actorId)
            assertEquals(listOf("bb"), merged.serverHeads)
            assertTrue(store.backups().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a copy that cannot be merged is kept as a backup`() {
        val dir = createTempDirectory("store").toFile()
        try {
            val store = FileDocumentStore(dir)
            val good = FakeSyncServer("good").document.save()
            store.save("old", StoredDocument(byteArrayOf(1, 2, 3), "00ff", "e1", emptyList()))
            store.save("new", StoredDocument(good, "0d".repeat(16), "e1", emptyList()))

            store.move("old", "new")

            assertEquals(listOf("new"), store.ids())
            assertEquals("good", AutomergeTextDocument.load(store.load("new")!!.documentState).text)
            assertEquals(1, store.backups().size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `kept texts survive a new store instance, add up, follow a move and go when discarded`() {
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

            again.move("a/b c", "new-id")
            assertEquals(emptyList(), again.keptTexts("a/b c"))
            assertEquals(listOf("first", "second"), again.keptTexts("new-id").map { it.text })
            assertEquals(setOf("new-id"), again.keptTextIds.value)

            again.discardKeptTexts("new-id")
            assertEquals(emptyList(), again.keptTexts("new-id"))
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
    fun `kept texts stay with a copy whose move failed`() {
        val dir = createTempDirectory("store").toFile()
        try {
            val store = FileDocumentStore(dir)
            store.save("old", StoredDocument(byteArrayOf(1), "00ff", "e1", emptyList()))
            store.save("new", StoredDocument(byteArrayOf(2), "00ff", "e2", emptyList()))
            store.keepText(KeptText("old", "kept", keptAt = 1, origin = null))
            // the backup directory cannot be created, so keeping "new" aside fails
            File(dir, "replaced").writeText("not a directory")

            assertFails { store.move("old", "new") }
            assertEquals(listOf("kept"), store.keptTexts("old").map { it.text })
            assertEquals(emptyList(), store.keptTexts("new"))
        } finally {
            dir.deleteRecursively()
        }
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

    @Test
    fun `kept texts follow a move also without a copy to move, and when the moved copy is kept aside`() {
        val store = FileDocumentStore(createTempDirectory("store").toFile())
        store.keepText(KeptText("a", "without a copy", keptAt = 1))
        store.move("a", "b")
        assertEquals(listOf("without a copy"), store.keptTexts("b").map { it.text })

        // copies of the same lineage that cannot be merged: the moved one is kept aside
        store.save("c", StoredDocument(byteArrayOf(1), "00ff", "e1", emptyList()))
        store.save("d", StoredDocument(byteArrayOf(2), "00ff", "e1", emptyList()))
        store.keepText(KeptText("c", "of the kept aside copy", keptAt = 1))
        store.move("c", "d")
        assertEquals(listOf("of the kept aside copy"), store.keptTexts("d").map { it.text })
        assertEquals(emptyList(), store.keptTexts("c"))
    }
}
