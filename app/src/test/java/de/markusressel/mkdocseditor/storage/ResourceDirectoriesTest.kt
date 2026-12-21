package de.markusressel.mkdocseditor.storage

import java.io.File
import java.nio.file.Files
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ResourceDirectoriesTest {

    private val filesDir: File = Files.createTempDirectory("files").toFile()
    private val directories = ResourceDirectories(filesDir, existing = "")

    @AfterTest
    fun cleanUp() {
        filesDir.deleteRecursively()
    }

    @Test
    fun `the existing storage and the other scopes have their own directories`() {
        assertEquals(File(filesDir, "resource-files"), directories.of(""))
        assertEquals(File(filesDir, "resource-files-s1"), directories.of("s1"))
    }

    @Test
    fun `the start drops the folder of all servers together and the files of unused scopes`() {
        val legacy = File(filesDir, "resources/123/a.png").apply { parentFile!!.mkdirs(); writeText("x") }
        val used = File(directories.of("s1"), "a@1/a.png").apply { parentFile!!.mkdirs(); writeText("x") }
        val existing = File(directories.of(""), "b@1/b.png").apply { parentFile!!.mkdirs(); writeText("x") }
        val unused = File(directories.of("s2"), "c@1/c.png").apply { parentFile!!.mkdirs(); writeText("x") }

        directories.deleteUnused(setOf("", "s1"))

        assertFalse(legacy.exists())
        assertTrue(used.exists())
        assertTrue(existing.exists())
        assertFalse(unused.exists())
        assertFalse(directories.of("s2").exists())
    }

    @Test
    fun `the start drops downloads a kill interrupted, not those of this start`() {
        val now = 10L * 24 * 60 * 60_000
        val stale = File(directories.of("s1"), ".incoming/old").apply { parentFile!!.mkdirs(); writeText("x"); setLastModified(now - 25 * 60 * 60_000) }
        val fresh = File(directories.of("s1"), ".incoming/new").apply { writeText("x"); setLastModified(now - 60_000) }

        directories.deleteUnused(setOf("s1"), now)

        assertFalse(stale.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun `a removed server's files are gone, also those of a download that ends afterwards`() {
        val files = ResourceFiles(directories.of("s3"), { null })
        files.write("a", Date(1), ResourceVariant.Original("a.png"), ByteArray(3), shown = 1)
        val download = files.incoming().apply { writeBytes(ByteArray(3)) }

        directories.forget("s3")
        files.moveIn("b", Date(1), ResourceVariant.Original("b.png"), download, shown = 1)

        assertFalse(directories.of("s3").exists())
    }
}
