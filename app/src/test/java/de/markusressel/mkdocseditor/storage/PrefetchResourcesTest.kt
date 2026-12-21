package de.markusressel.mkdocseditor.storage

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.result.Result
import de.markusressel.mkdocsrestclient.reference.LinkedResourceModel
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import java.net.URL
import java.nio.file.Files
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrefetchResourcesTest {

    private val root: File = Files.createTempDirectory("prefetch").toFile()
    private var now = 1_000_000L
    private val files = ResourceFiles(root, { null }, { now })

    private val originals = mutableListOf<String>()
    private val stills = mutableListOf<Pair<String, Int>>()
    private val failing = mutableSetOf<String>()
    private val short = mutableSetOf<String>()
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
            downloadOriginal = { resource, target ->
                if (resource.id in failing) throw IOException("offline")
                originals += resource.id
                target.writeBytes(ByteArray(resource.filesize.toInt() - if (resource.id in short) 1 else 0))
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
    fun `a file that changed on the server since the list is not kept, and is no failure`() = runTest {
        short += "cut"
        short += "cut-2"
        short += "cut-3"

        val outcome = prefetch().run(listOf(image("cut"), image("cut-2"), image("cut-3"), image("whole")))

        assertEquals(PrefetchOutcome.Complete, outcome, "three in a row would stop a run of failures")
        assertFalse(files.has("cut", Date(1), ResourceVariant.Original("cut.jpg")))
        assertTrue(files.has("whole", Date(1), ResourceVariant.Original("whole.jpg")))
        assertEquals(listOf("whole"), root.listFiles()!!.filter { !it.name.startsWith(".") }.map { it.name.substringBefore("@") })
    }

    @Test
    fun `with all kinds also the other files`() = runTest {
        prefetch(allKinds = true).run(listOf(LinkedResourceModel(id = "pdf", name = "p.pdf", filesize = 50, modtime = Date(1), kind = "pdf")))

        assertEquals(listOf("pdf"), originals)
    }

    @Test
    fun `files on the device already are not downloaded again`() = runTest {
        files.write("small", Date(1), ResourceVariant.Original("small.jpg"), ByteArray(100), shown = now)

        prefetch().run(listOf(image("small")))

        assertEquals(emptyList(), originals)
    }

    @Test
    fun `the files of newer pages fill the budget, older files nobody looked at make room`() = runTest {
        files.write("unrelated", Date(1), ResourceVariant.Original("u.jpg"), ByteArray(100), shown = now)

        val outcome = prefetch(ResourceBudget(250, prefetch = true)).run(listOf(image("newest"), image("newer"), image("old")))

        assertEquals(PrefetchOutcome.Full, outcome)
        assertEquals(listOf("newest", "newer"), originals)
        assertFalse(files.has("unrelated", Date(1), ResourceVariant.Original("u.jpg")))
        assertTrue(files.totalBytes() <= 250)
    }

    @Test
    fun `a file larger than the whole budget is left out, the others still come`() = runTest {
        val outcome = prefetch(ResourceBudget(250, prefetch = true), allKinds = true).run(
            listOf(LinkedResourceModel(id = "video", name = "v.mp4", filesize = 1000, modtime = Date(1), kind = "video"), image("after"))
        )

        assertEquals(PrefetchOutcome.Complete, outcome)
        assertEquals(listOf("after"), originals)
    }

    @Test
    fun `prefetched files do not count as shown, so a file the user looked at stays longer`() = runTest {
        files.write("viewed", Date(1), ResourceVariant.Original("viewed.jpg"), ByteArray(100), shown = now)
        now += 60 * 60_000
        prefetch().run(listOf(image("prefetched")))

        files.evict(100)

        assertTrue(files.has("viewed", Date(1), ResourceVariant.Original("viewed.jpg")))
        assertFalse(files.has("prefetched", Date(1), ResourceVariant.Original("prefetched.jpg")))
    }

    @Test
    fun `nothing is left behind of a failed download`() = runTest {
        failing += "a"
        prefetch().run(listOf(image("a")))

        assertEquals(emptyList(), File(root, ".incoming").listFiles().orEmpty().toList())
    }

    @Test
    fun `a run reads the list of the server, and skips without one`() = runTest {
        val on = ResourceBudget(null, prefetch = true)
        var ran: List<LinkedResourceModel>? = null
        val run: suspend (List<LinkedResourceModel>) -> PrefetchOutcome = { ran = it; PrefetchOutcome.Complete }

        assertEquals(PrefetchOutcome.Complete, prefetchFrom(on, { Result.success(listOf(image("a"))) }, run))
        assertEquals(listOf("a"), ran?.map { it.id })

        for (status in listOf(401, 403, 404)) {
            assertEquals(PrefetchOutcome.Skipped, prefetchFrom(on, { Result.error(httpError(status)) }, run), "HTTP $status")
        }
        assertEquals(PrefetchOutcome.Skipped, prefetchFrom(ResourceBudget(1, prefetch = false), { error("not asked") }, run))
        assertFailsWith<FuelError> { prefetchFrom(on, { Result.error(httpError(500)) }, run) }
    }

    private fun httpError(status: Int) =
        FuelError.wrap(RuntimeException("HTTP $status"), Response(url = URL("http://localhost/"), statusCode = status))

    @Test
    fun `a smaller budget drops files at the start`() = runTest {
        files.write("a", Date(1), ResourceVariant.Original("a.jpg"), ByteArray(100), shown = now)
        files.write("b", Date(1), ResourceVariant.Original("b.jpg"), ByteArray(100), shown = now)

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
