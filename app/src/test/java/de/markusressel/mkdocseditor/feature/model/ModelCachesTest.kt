package de.markusressel.mkdocseditor.feature.model

import de.markusressel.mkdocseditor.feature.model.data.BoundedCache
import de.markusressel.mkdocseditor.feature.model.data.ModelFiles
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ModelCachesTest {

    @TempDir
    lateinit var dir: File

    @Test
    fun `the stills stay within their bytes, the oldest used goes first, and one too large is not kept`() {
        val cache = BoundedCache<String, ByteArray>(maxBytes = 10) { it.size.toLong() }
        cache["a"] = ByteArray(4)
        cache["b"] = ByteArray(4)
        cache["a"]
        cache["c"] = ByteArray(4)
        assertNull(cache["b"])
        assertEquals(4, cache["a"]?.size)
        assertEquals(4, cache["c"]?.size)

        cache["huge"] = ByteArray(11)
        assertNull(cache["huge"])
        // replacing an entry frees its bytes
        cache["a"] = ByteArray(7)
        assertEquals(7, cache["a"]?.size)
        assertNull(cache["c"])
    }

    @Test
    fun `models are stored with their ETag, at most five, and not without an ETag`() {
        val files = ModelFiles(dir)
        files.write("res/1", byteArrayOf(1, 2), "\"v1\"")
        assertEquals("\"v1\"", files.etag("res/1"))
        assertContentEquals(byteArrayOf(1, 2), files.read("res/1"))

        files.write("res/1", byteArrayOf(3), etag = null)
        assertNull(files.etag("res/1"))
        assertNull(files.read("res/1"))

        (1..6).forEach { i ->
            files.write("m$i", byteArrayOf(i.toByte()), "\"$i\"")
            File(dir, "m$i.stl").setLastModified(i * 10_000L)
        }
        assertNull(files.etag("m1"))
        assertEquals("\"6\"", files.etag("m6"))
        assertEquals(5, dir.listFiles { f -> f.name.endsWith(".stl") }!!.size)
    }
}
