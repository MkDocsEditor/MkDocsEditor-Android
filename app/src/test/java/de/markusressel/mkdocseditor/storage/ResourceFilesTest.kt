package de.markusressel.mkdocseditor.storage

import java.io.File
import java.nio.file.Files
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResourceFilesTest {

    private val root: File = Files.createTempDirectory("resource-files").toFile()
    private var now = 1_000_000L
    private var budget: Long? = null
    private val files = ResourceFiles(root, { budget }, { now })

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun original(name: String) = ResourceVariant.Original(name)

    @Test
    fun `a version is kept under its id and modification time, and a new version drops the old one`() {
        files.write("a", Date(1), original("a.png"), byteArrayOf(1), shown = now)
        assertTrue(files.has("a", Date(1), original("a.png")))
        assertEquals(File(root, "a@1/a.png"), files.file("a", Date(1), original("a.png")))

        files.write("a", Date(2), original("a.png"), byteArrayOf(2), shown = now)

        assertFalse(files.has("a", Date(1), original("a.png")), "the old version would pass for the new one")
        assertTrue(files.has("a", Date(2), original("a.png")))
    }

    @Test
    fun `a file renamed on the server stays kept, under its new name`() {
        files.write("a", Date(1), ResourceVariant.Still(256), byteArrayOf(9), shown = now)
        files.write("a", Date(1), original("a.png"), byteArrayOf(1), shown = now)

        assertTrue(files.has("a", Date(1), original("b.png")))
        assertTrue(File(root, "a@1/a.png").exists(), "looking does not take it away from an app that reads it")

        assertEquals(listOf<Byte>(1), files.file("a", Date(1), original("b.png")).readBytes().toList())
        assertFalse(File(root, "a@1/a.png").exists())
        assertTrue(files.has("a", Date(1), ResourceVariant.Still(256)))
        assertFalse(files.has("a", Date(2), original("b.png")), "another version has other bytes")
    }

    @Test
    fun `an id that is the start of another one does not drop its files`() {
        files.write("12", Date(1), original("x"), byteArrayOf(1), shown = now)
        files.write("123", Date(1), original("y"), byteArrayOf(1), shown = now)
        files.write("12", Date(2), original("x"), byteArrayOf(1), shown = now)

        assertTrue(files.has("123", Date(1), original("y")))
    }

    @Test
    fun `a still of a large image is kept next to where the original would be`() {
        val still = ResourceVariant.Still(ResourceVariant.THUMBNAIL_PX)
        files.write("big", Date(5), still, byteArrayOf(1, 2), shown = now)

        assertEquals(File(root, "big@5/thumb-1024"), files.file("big", Date(5), still))
        assertFalse(files.has("big", Date(5), original("big.jpg")))
    }

    @Test
    fun `above the budget the files shown least recently go first`() {
        files.write("old", Date(1), original("o"), ByteArray(40), shown = now)
        now += 10 * 60_000
        files.write("shown", Date(1), original("s"), ByteArray(40), shown = now)
        now += 10 * 60_000
        files.write("new", Date(1), original("n"), ByteArray(40), shown = now)
        now += 10 * 60_000
        files.markShown("old", Date(1))

        budget = 120
        files.write("next", Date(1), original("x"), ByteArray(40), shown = now)

        assertTrue(files.has("old", Date(1), original("o")), "shown just now")
        assertFalse(files.has("shown", Date(1), original("s")), "not shown since it was kept")
        assertTrue(files.has("new", Date(1), original("n")))
        assertTrue(files.has("next", Date(1), original("x")))
        assertEquals(120, files.totalBytes())
    }

    @Test
    fun `among files never shown, those of the pages changed longest ago go first`() {
        files.write("shown", Date(1), original("s"), ByteArray(40), shown = now)
        val incoming = { size: Int -> files.incoming().also { it.writeBytes(ByteArray(size)) } }
        files.moveIn("recent", Date(1), original("r"), incoming(40), shown = null, linkedAt = 3_000)
        files.moveIn("stale", Date(1), original("t"), incoming(40), shown = null, linkedAt = 1_000)
        files.moveIn("unknown", Date(1), original("u"), incoming(40), shown = null)

        assertTrue(files.evict(80))

        assertTrue(files.has("shown", Date(1), original("s")))
        assertTrue(files.has("recent", Date(1), original("r")))
        assertFalse(files.has("stale", Date(1), original("t")))
        assertFalse(files.has("unknown", Date(1), original("u")))
        assertEquals(80, files.totalBytes(), "the noted times do not count")
    }

    @Test
    fun `files to keep stay while making room, even above the budget`() {
        files.write("a", Date(1), original("a"), ByteArray(60), shown = now)
        now += 10 * 60_000
        files.write("b", Date(1), original("b"), ByteArray(60), shown = now)

        assertFalse(files.evict(50, keep = setOf(ResourceFiles.keyOf("a", Date(1)))))

        assertTrue(files.has("a", Date(1), original("a")))
        assertFalse(files.has("b", Date(1), original("b")))
    }

    @Test
    fun `showing a file again and again writes its time only every few minutes`() {
        files.write("a", Date(1), original("a"), ByteArray(10), shown = now)
        now += 1_000
        files.write("b", Date(1), original("b"), ByteArray(10), shown = now)
        now += 60_000
        files.markShown("a", Date(1))
        now += 60_000
        files.markShown("b", Date(1))

        // both were shown within a few minutes of being kept: neither time moved, so the first kept goes first
        assertTrue(files.evict(10))
        assertFalse(files.has("a", Date(1), original("a")))
        assertTrue(files.has("b", Date(1), original("b")))
    }

    @Test
    fun `the time a file was shown does not count as its size`() {
        files.write("a", Date(1), original("a"), ByteArray(10), shown = now)
        now += 10 * 60_000
        files.markShown("a", Date(1))

        assertEquals(10, files.totalBytes())
    }

    @Test
    fun `the total follows writes, new versions and evictions without reading the disk again`() {
        files.write("a", Date(1), original("a"), ByteArray(10), shown = now)
        assertEquals(10, files.totalBytes())
        files.write("a", Date(2), original("a"), ByteArray(30), shown = now)
        assertEquals(30, files.totalBytes())
        files.write("b", Date(1), original("b"), ByteArray(5), shown = now)
        files.evict(5, keep = setOf(ResourceFiles.keyOf("b", Date(1))))
        assertEquals(5, files.totalBytes())
        assertEquals(5, ResourceFiles(root, { null }).totalBytes(), "as on the disk")
    }

    @Test
    fun `a removed directory takes no more files`() {
        val incoming = files.incoming().apply { writeBytes(ByteArray(3)) }
        ResourceFiles.remove(root)

        assertEquals(null, files.moveIn("late", Date(1), original("l"), incoming, shown = now))
        assertFalse(root.exists(), "a download that ended after the server was removed")
    }

    @Test
    fun `a file deleted on the server is dropped in every form, and no longer counts`() {
        files.write("gone", Date(1), original("g.jpg"), ByteArray(10), shown = now)
        files.write("gone", Date(1), ResourceVariant.Still(ResourceVariant.THUMBNAIL_PX), ByteArray(5), shown = now)
        files.write("gone-too", Date(1), original("t.jpg"), ByteArray(7), shown = now)
        assertEquals(22, files.totalBytes())
        // a download that began before the delete
        val late = files.incoming().apply { writeBytes(ByteArray(10)) }
        now += 1_000

        files.drop("gone")

        assertFalse(files.has("gone", Date(1), original("g.jpg")))
        assertTrue(files.has("gone-too", Date(1), original("t.jpg")), "an id that starts the same stays")
        assertEquals(7, files.totalBytes())

        assertNull(files.moveIn("gone", Date(1), original("g.jpg"), late, shown = now), "a download that ends afterwards")
        assertFalse(files.has("gone", Date(1), original("g.jpg")))
        assertFalse(late.exists())
        assertFalse(files.isRemoved, "only the file is gone, not the directory")
    }

    @Test
    fun `after a delete, a download whose start is unknown is refused`() {
        files.drop("gone")
        val elsewhere = Files.createTempFile(root.toPath(), "elsewhere", null).toFile().apply { writeBytes(ByteArray(3)) }

        assertNull(files.moveIn("gone", Date(1), original("g.jpg"), elsewhere, shown = now))
    }

    @Test
    fun `a file brought back after its delete is kept again`() {
        files.write("back", Date(1), original("b.jpg"), ByteArray(10), shown = now)
        files.drop("back")

        // a revert or an undo gives the file its id again (docs/stable-ids.md)
        now += 1_000
        assertNotNull(files.write("back", Date(2), original("b.jpg"), ByteArray(10), shown = now))
        assertTrue(files.has("back", Date(2), original("b.jpg")))
    }

    @Test
    fun `clearing drops everything`() {
        files.write("a", Date(1), original("a"), ByteArray(10), shown = now)
        files.clear()

        assertEquals(0, files.totalBytes())
        assertFalse(files.has("a", Date(1), original("a")))
    }

    @Test
    fun `the budget setting`() {
        assertEquals(ResourceBudget(250_000_000, prefetch = true), ResourceBudget.of("250"))
        assertEquals(ResourceBudget.DEFAULT, ResourceBudget.of("1000"))
        assertEquals(ResourceBudget(5_000_000_000, prefetch = true), ResourceBudget.of("5000"))
        assertEquals(ResourceBudget(null, prefetch = true), ResourceBudget.of("unlimited"))
        assertEquals(ResourceBudget(ResourceBudget.OFF_BYTES, prefetch = false), ResourceBudget.of("off"))
        assertEquals(ResourceBudget.DEFAULT, ResourceBudget.of("garbage"))
    }
}
