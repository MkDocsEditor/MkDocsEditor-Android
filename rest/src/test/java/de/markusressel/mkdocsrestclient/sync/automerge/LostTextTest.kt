package de.markusressel.mkdocsrestclient.sync.automerge

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The backups an older version of the app left: two sessions changed one copy with the same actor, and one copy had to go */
class LostTextTest {

    @TempDir
    lateinit var directory: File

    private val actor = "01".repeat(16)

    private val server = AutomergeTextDocument.create("start\nold line\n", ByteArray(16) { 9 })
    private val serverState = server.save()
    private val serverHeads = server.headsHex

    /** the server's text with edits of [by], one change each */
    private fun copy(
        vararg texts: String,
        by: String = actor,
        epoch: String = "e1",
        knownHeads: List<String> = serverHeads,
        formerActors: List<String> = emptyList(),
        lastEditAt: Long? = null,
    ) = AutomergeTextDocument.load(serverState, by.hexToBytes()).use { document ->
        texts.forEach { document.applyLocalText(it) }
        StoredDocument(document.save(), by, epoch, knownHeads, document.headsHex, "wiki:443", lastEditAt = lastEditAt, formerActors = formerActors)
    }

    private fun store() = FileDocumentStore(directory)

    /** leaves [replaced] in the backups, [writtenAt] in milliseconds since the epoch */
    private fun replace(replaced: StoredDocument, writtenAt: Long = System.currentTimeMillis()): File {
        val before = store().backups().toSet()
        store().save("page", replaced)
        // the name of a backup has the time in it
        Thread.sleep(2)
        store().keepAside("page")
        return (store().backups() - before).single().also { it.setLastModified(writtenAt) }
    }

    private fun offered(current: StoredDocument): List<KeptText> = store().run {
        save("page", current)
        scanUnsynced()
        keptTexts("page")
    }

    @Test
    fun `a text that never reached the server is offered, and its backup stays`() {
        val writtenAt = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(20)
        val backup = replace(copy("start\nold line\nlost line\n"), writtenAt)
        val content = backup.readText()

        val kept = offered(copy("start\nold line\nother line\n")).single()

        assertEquals("start\nold line\nlost line\n", kept.text)
        assertEquals("wiki:443", kept.origin)
        assertEquals(writtenAt / 1000, kept.typedAt!! / 1000)
        assertFalse(kept.ofDamagedCopy)
        assertEquals(content, backup.readText())
        assertEquals(writtenAt / 1000, backup.lastModified() / 1000, "it is kept as long as before")
    }

    @Test
    fun `the stored time of the edit counts more than that of the file`() {
        replace(copy("start\nold line\nlost line\n", lastEditAt = 7))
        assertEquals(7, offered(copy("start\nother\n")).single().typedAt)
    }

    @Test
    fun `it is offered once, also after it was discarded, and the backup outlives that`() {
        val backup = replace(copy("start\nlost line\n"))
        assertEquals(1, offered(copy("start\nother\n")).size)
        store().discardKeptTexts("page")
        assertTrue(backup.exists())

        store().scanUnsynced()
        assertEquals(emptyList(), store().keptTexts("page"))
    }

    @Test
    fun `a backup that is too old now is offered before it goes`() {
        val backup = replace(copy("start\nlost line\n"), System.currentTimeMillis() - TimeUnit.DAYS.toMillis(200))
        assertEquals(1, offered(copy("start\nother\n")).size)
        assertFalse(backup.exists())
    }

    @Test
    fun `only the user's own missing lines count`() {
        // the line is in the page
        assertNull(copy("start\nmine\n").lostText(copy("mine\nstart\nother\n")))
        // someone removed a line that was there before the edits
        assertNull(copy("start\nold line\n\n").lostText(copy("start\n")))
        // the edit only deleted something
        assertNull(copy("start\n").lostText(copy("start\nold line\nother\n")))
        assertEquals(setOf("mine"), copy("start\nold line\nmine\n").lostText(copy("start\n"))!!.lines)
    }

    @Test
    fun `an edit the current copy has is not lost, whatever became of it since`() {
        val replaced = copy("start\nmine\n")
        val later = AutomergeTextDocument.load(replaced.documentState, "02".repeat(16).hexToBytes()).use { document ->
            document.applyLocalText("start\n")
            StoredDocument(document.save(), "02".repeat(16), "e1", serverHeads, document.headsHex, formerActors = listOf(actor))
        }
        assertNull(replaced.lostText(later))

        // both have the first edit, only the second one is lost
        val lost = copy("start\nmine\n", "start\nmine\nsecond\n").lostText(copy("start\nmine\n", "start\nother\n"))
        assertEquals(setOf("second"), lost!!.lines)
    }

    @Test
    fun `a copy is judged only when it can be`() {
        val current = copy("start\nother\n")
        assertNull(copy("start\nmine\n", epoch = "e0").lostText(current), "an older epoch: a rebase may have brought it here")
        assertNull(copy("start\nmine\n", by = "03".repeat(16)).lostText(current), "another actor: nothing stopped a merge")
        assertNull(copy("start\nmine\n", knownHeads = emptyList()).lostText(current))
        assertNull(copy("start\nmine\n", knownHeads = listOf("ab".repeat(32))).lostText(current))
        assertNull(copy().lostText(current), "nothing unsent")
        val newActor = copy("start\nother\n", by = "03".repeat(16), formerActors = listOf(actor))
        assertEquals(setOf("mine"), copy("start\nmine\n").lostText(newActor)!!.lines)
    }

    @Test
    fun `of several backups only those with other lost lines are offered`() {
        val now = System.currentTimeMillis()
        replace(copy("start\none\n"), now - 3000)
        replace(copy("start\none\ntwo\n"), now - 2000)
        replace(copy("start\nthree\n"), now - 1000)
        assertEquals(listOf("start\nthree\n", "start\none\ntwo\n"), offered(copy("start\nother\n")).map { it.text })
    }

    @Test
    fun `a text the app told of already is not offered again`() {
        replace(copy("start\nmine\n"))
        store().keepText(KeptText("page", "start\nmine\n", keptAt = 1))
        assertNull(offered(copy("start\nother\n")).single().typedAt)
    }

    /** nothing can read [file] until this ends */
    private fun whileUnreadable(file: File, block: () -> Unit) {
        val content = file.readText()
        val modified = file.lastModified()
        file.delete()
        file.mkdirs()
        file.setLastModified(modified)
        block()
        file.delete()
        file.writeText(content)
        file.setLastModified(modified)
    }

    @Test
    fun `a dismissed text does not come back while another backup can't be read, which is offered later`() {
        val old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(200)
        val unreadable = replace(copy("start\nsecond\n"), old)
        replace(copy("start\nlost line\n"))
        whileUnreadable(unreadable) {
            assertEquals(listOf("start\nlost line\n"), offered(copy("start\nother\n")).map { it.text })
            store().discardKeptTexts("page")
            repeat(2) {
                store().scanUnsynced()
                assertEquals(emptyList(), store().keptTexts("page"))
            }
            assertTrue(unreadable.exists(), "nobody has looked at it")
        }

        store().scanUnsynced()
        assertEquals("start\nsecond\n", store().keptTexts("page").single().text)
        assertFalse(unreadable.exists())
        store().discardKeptTexts("page")
        store().scanUnsynced()
        assertEquals(emptyList(), store().keptTexts("page"))
    }

    @Test
    fun `a backup read later is not offered for lines the user was told of already`() {
        val earlier = replace(copy("start\none\n"), System.currentTimeMillis() - 5000)
        replace(copy("start\none\ntwo\n"))
        whileUnreadable(earlier) {
            assertEquals(1, offered(copy("start\nother\n")).size)
            store().discardKeptTexts("page")
        }
        store().scanUnsynced()
        assertEquals(emptyList(), store().keptTexts("page"))
    }

    @Test
    fun `a page whose copy can't be read is looked at later, without the others`() {
        val old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(200)
        val backup = replace(copy("start\nlost line\n"), old)
        store().save("page", copy("start\nother\n"))
        store().save("second", copy("start\nsecond line\n"))
        store().keepAside("second")
        store().save("second", copy("start\nother\n"))
        whileUnreadable(File(directory, "page.json")) {
            store().scanUnsynced()
            assertEquals(1, store().keptTexts("second").size)
            store().discardKeptTexts("second")
            assertTrue(backup.exists())
        }

        store().scanUnsynced()
        assertEquals("start\nlost line\n", store().keptTexts("page").single().text)
        assertEquals(emptyList(), store().keptTexts("second"))
        assertFalse(backup.exists())
    }

    @Test
    fun `an old backup stays until its text could be stored`() {
        val backup = replace(copy("start\nlost line\n"), System.currentTimeMillis() - TimeUnit.DAYS.toMillis(200))
        store().save("page", copy("start\nother\n"))
        // nothing can be written there
        val kept = File(directory, "kept").also { it.writeText("") }
        store().scanUnsynced()
        assertTrue(backup.exists())

        kept.delete()
        store().scanUnsynced()
        assertEquals(1, store().keptTexts("page").size)
        assertFalse(backup.exists())
    }

    @Test
    fun `an old backup stays while it is not known whether it was looked at`() {
        val backup = replace(copy("start\nlost line\n"), System.currentTimeMillis() - TimeUnit.DAYS.toMillis(200))
        store().save("page", copy("start\nother\n"))
        File(directory, "kept/lost-texts-offered").mkdirs()
        store().scanUnsynced()
        assertTrue(backup.exists())
    }

    @Test
    fun `a backup made after the first look is not looked at`() {
        offered(copy("start\nother\n"))
        replace(copy("start\nlost line\n"))
        assertEquals(emptyList(), offered(copy("start\nother\n")), "the app tells of it by itself now")
    }

    @Test
    fun `a backup made after the first look is not looked at either while an earlier one can't be read`() {
        val unreadable = replace(copy("start\nsecond\n"))
        whileUnreadable(unreadable) {
            offered(copy("start\nother\n"))
            replace(copy("start\nlost line\n"))
            assertEquals(emptyList(), offered(copy("start\nother\n")))
        }
    }

    @Test
    fun `a damaged backup and one without a page don't stop the others`() {
        replace(copy("start\nmine\n"))
        File(directory, "replaced/broken-1.json").writeText("{ no copy")
        store().save("gone", copy("start\nmine\n"))
        store().keepAside("gone")
        assertEquals(1, offered(copy("start\nother\n")).size)
        assertEquals(emptyList(), store().keptTexts("gone"))
        assertTrue(File(directory, "kept/lost-texts-offered").exists())
    }
}
