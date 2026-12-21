package de.markusressel.mkdocseditor.storage

import de.markusressel.mkdocsrestclient.reference.LinkedResourceModel
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrefetchResourcesTest {

    private val root: File = Files.createTempDirectory("prefetch").toFile()
    private var now = 1_000_000L
    private val files = ResourceFiles(root, { null }, { now })

    private val originals = mutableListOf<String>()
    private val stills = mutableListOf<Pair<String, Int>>()
    private val failing = mutableSetOf<String>()
    private var selected = true

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun prefetch(budget: ResourceBudget = ResourceBudget(null, prefetch = true), allKinds: Boolean = false) =
        PrefetchResources(
            files = files,
            budget = budget,
            allKinds = allKinds,
            downloadOriginal = { resource ->
                if (resource.id in failing) throw IOException("offline")
                originals += resource.id
                ByteArray(resource.filesize.toInt())
            },
            downloadStill = { resource, size ->
                if (resource.id in failing) throw IOException("offline")
                stills += resource.id to size
                ByteArray(10)
            },
            stillSelected = { selected },
        )

    private fun image(id: String, size: Long = 100, thumbnail: Boolean = true) =
        LinkedResourceModel(id = id, name = "$id.jpg", filesize = size, modtime = Date(1), kind = "image", thumbnail = thumbnail)

    @Test
    fun `images up to 10 MB as they are, larger ones and models as stills, other files not`() = runTest {
        val outcome = prefetch().run(
            listOf(
                image("small"),
                image("large", size = 10_000_001),
                image("large-without-still", size = 10_000_001, thumbnail = false),
                LinkedResourceModel(id = "model", name = "m.stl", filesize = 50, modtime = Date(1), kind = "other", thumbnail = true, model = true),
                LinkedResourceModel(id = "pdf", name = "p.pdf", filesize = 50, modtime = Date(1), kind = "pdf"),
            )
        )

        assertEquals(PrefetchOutcome.Complete, outcome)
        assertEquals(listOf("small"), originals)
        assertEquals(listOf("large" to 1024, "model" to 256), stills)
        assertTrue(files.has("large", Date(1), ResourceVariant.Still(1024)))
    }

    @Test
    fun `with all kinds also the other files`() = runTest {
        prefetch(allKinds = true).run(listOf(LinkedResourceModel(id = "pdf", name = "p.pdf", filesize = 50, modtime = Date(1), kind = "pdf")))

        assertEquals(listOf("pdf"), originals)
    }

    @Test
    fun `files on the device already are not downloaded again`() = runTest {
        files.write("small", Date(1), ResourceVariant.Original("small.jpg"), ByteArray(100))

        prefetch().run(listOf(image("small")))

        assertEquals(emptyList(), originals)
    }

    @Test
    fun `the files of newer pages fill the budget, older files nobody looked at make room`() = runTest {
        files.write("unrelated", Date(1), ResourceVariant.Original("u.jpg"), ByteArray(100))

        val outcome = prefetch(ResourceBudget(250, prefetch = true)).run(listOf(image("newest"), image("newer"), image("old")))

        assertEquals(PrefetchOutcome.Full, outcome)
        assertEquals(listOf("newest", "newer"), originals)
        assertFalse(files.has("unrelated", Date(1), ResourceVariant.Original("u.jpg")))
        assertTrue(files.totalBytes() <= 250)
    }

    @Test
    fun `a smaller budget drops files at the start`() = runTest {
        files.write("a", Date(1), ResourceVariant.Original("a.jpg"), ByteArray(100))
        files.write("b", Date(1), ResourceVariant.Original("b.jpg"), ByteArray(100))

        prefetch(ResourceBudget(150, prefetch = true)).run(emptyList())

        assertEquals(100, files.totalBytes())
    }

    @Test
    fun `nothing happens while prefetch is off`() = runTest {
        assertEquals(PrefetchOutcome.Skipped, prefetch(ResourceBudget(250, prefetch = false)).run(listOf(image("a"))))
        assertEquals(emptyList(), originals)
    }

    @Test
    fun `a failed file does not stop the others, three in a row do`() = runTest {
        failing += "a"
        assertEquals(PrefetchOutcome.SomeFailed, prefetch().run(listOf(image("a"), image("b"))))
        assertEquals(listOf("b"), originals)

        failing += setOf("c", "d", "e")
        assertEquals(PrefetchOutcome.SomeFailed, prefetch().run(listOf(image("c"), image("d"), image("e"), image("f"))))
        assertFalse("f" in originals, "offline the rest would fail too")
    }

    @Test
    fun `another server or account selected meanwhile ends the run`() = runTest {
        selected = false

        assertEquals(PrefetchOutcome.Skipped, prefetch().run(listOf(image("a"))))
        assertFalse(files.has("a", Date(1), ResourceVariant.Original("a.jpg")))
    }
}
