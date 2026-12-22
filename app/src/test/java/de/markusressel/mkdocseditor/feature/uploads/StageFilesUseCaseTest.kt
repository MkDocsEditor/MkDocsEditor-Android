package de.markusressel.mkdocseditor.feature.uploads

import android.app.Application
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.common.data.TransferProgress
import de.markusressel.mkdocseditor.feature.editor.domain.UploadSource
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.LinkSource
import de.markusressel.mkdocseditor.feature.uploads.domain.StageFilesUseCase
import de.markusressel.mkdocseditor.feature.uploads.domain.StageResult
import de.markusressel.mkdocseditor.feature.uploads.domain.StageTarget
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadTarget
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class StageFilesUseCaseTest {

    private val owner = UploadOwner("wiki:443", "anna")
    private val store = FakeStagedUploadStore()
    private val cleanedUp = mutableListOf<Uri>()
    private var failOn: String? = null
    private var cancelOn: String? = null
    private var reserved: Set<String>? = emptySet()
    private var stagedCalls = 0
    private var stored: CopyLineage? = null
    private var limit: Long? = null
    private val reportedSizes = mutableMapOf<String, Long>()
    @Volatile
    private var ids = 0

    /** copying the file with this name takes that long */
    private val waitFor = ConcurrentHashMap<String, CountDownLatch>()

    private val source = object : UploadSource {
        override fun name(uri: Uri) = uri.lastPathSegment!!

        override fun open(uri: Uri): InputStream {
            val name = uri.lastPathSegment!!
            if (name == failOn) throw IOException("disk full")
            waitFor[name]?.await(20, TimeUnit.SECONDS)
            if (name == cancelOn) throw CancellationException("cancelled")
            if (name.startsWith("empty")) return ByteArray(0).inputStream()
            return name.toByteArray().inputStream()
        }

        override fun mimeType(uri: Uri): String? = null

        override fun size(uri: Uri): Long? = reportedSizes[uri.lastPathSegment!!]

        override fun onStaged(uri: Uri) {
            cleanedUp += uri
        }
    }

    private fun useCase(widths: Map<String, Int> = emptyMap()) = StageFilesUseCase(
        source = source,
        reservedPaths = { reserved },
        onStaged = { stagedCalls++ },
        imageWidth = { widths[String(it)] },
        shrink = { _, bytes -> bytes },
        // like UUIDs, whose first 4 characters are hex digits
        newReservationId = { "3fa${ids++}0000-0000-4000-8000-000000000000" },
    )

    private val wiki = StageFilesUseCase.Wiki(
        uploads = UploadTarget(owner, store, FakeReservationApi(), { _, _, _ -> true }),
        lineageOf = { documentId -> stored.takeIf { documentId == "page-id" } },
        maxUploadBytes = { limit },
    )
    private val page = LinkSource("page-id", "garten/beete.md", CopyLineage("actor-1", "epoch-1"))
    private val target = StageTarget("garten/bilder", namesInFolder = listOf("a.png"), page = page)

    @After
    fun cleanUp() {
        store.close()
    }

    private fun uris(vararg names: String) = names.map { Uri.parse("content://files/$it") }

    @Test
    fun `an image becomes an image link relative to the page, with the alt text, and is staged`() = runTest {
        val result = useCase()(wiki, target, uris("beet.png"), altText = " My photo ")

        assertEquals(listOf("![My photo](bilder/beet.png)"), result.snippets)
        assertNull(result.failure)
        val staged = store.all.single()
        assertEquals("garten/bilder/beet.png", staged.path)
        assertEquals(StagedState.Staged, staged.state)
        assertEquals(owner, staged.owner)
        assertEquals("image/png", staged.mimeType)
        assertEquals("beet.png".length.toLong(), staged.size)
        assertTrue(store.bytesOf(staged).isFile)
        assertEquals(1, stagedCalls)
    }

    @Test
    fun `files added while others are still copied get other names, also once those are done`() = runBlocking<Unit> {
        val stageFiles = useCase()
        val rose = CountDownLatch(1)
        val tulip = CountDownLatch(1)
        waitFor["Rose.png"] = rose
        waitFor["Tulip.png"] = tulip

        val first = async(Dispatchers.IO) { stageFiles(wiki, target, uris("Beet.png", "Rose.png")) }
        // it read the store before the first one is done, and chooses its second name after that
        val chosen = CountDownLatch(1)
        val second = async(Dispatchers.IO) {
            chosen.await(20, TimeUnit.SECONDS)
            stageFiles(wiki, target, uris("Tulip.png", "beet.png", "Rose.png"))
        }
        while (ids < 2) delay(5)
        chosen.countDown()
        while (ids < 3) delay(5)
        rose.countDown()
        first.await()
        tulip.countDown()
        val links = first.await().snippets + second.await().snippets

        assertEquals(5, links.toSet().size)
        assertEquals(5, store.all.map { it.path.lowercase() }.toSet().size)
        assertTrue(store.all.any { it.path == "garten/bilder/Beet.png" })
    }

    @Test
    fun `a name is free again after an add failed or was cancelled, and in another folder all the time`() = runBlocking<Unit> {
        val stageFiles = useCase()
        failOn = "Rose.png"
        cancelOn = "Tulip.png"
        assertNotNull(stageFiles(wiki, target.copy(folderPath = "failed"), uris("Rose.png")).failure)
        assertFailsWith<CancellationException> { stageFiles(wiki, target, uris("Beet.png", "Tulip.png")) }
        failOn = null
        assertEquals(listOf("![Rose](../failed/Rose.png)"), stageFiles(wiki, target.copy(folderPath = "failed"), uris("Rose.png")).snippets)

        val slow = CountDownLatch(1)
        waitFor["Slow.png"] = slow
        val running = async(Dispatchers.IO) { stageFiles(wiki, target.copy(folderPath = "other"), uris("Beet.png", "Slow.png")) }
        while (ids < 6) delay(5)
        assertEquals(listOf("![Beet](bilder/Beet.png)"), stageFiles(wiki, target, uris("Beet.png")).snippets)
        slow.countDown()
        assertEquals(2, running.await().snippets.size)
    }

    @Test
    fun `the link of the page is registered with the actor of its copy`() = runTest {
        useCase()(wiki, target, uris("beet.png"))

        assertEquals(
            listOf(LinkingPage("page-id", "actor-1", "garten/beete.md", "bilder/beet.png")),
            store.all.single().documents,
        )
    }

    @Test
    fun `the link is registered with the next actor of the editor and that of the stored copy`() = runTest {
        // the editor types with a new actor, or saved the copy of a new history a moment ago
        stored = CopyLineage("stored", "epoch-1")

        useCase()(wiki, target, uris("beet.png"))

        assertEquals(listOf("actor-1", "stored"), store.all.single().documents.map { it.actorId })
    }

    @Test
    fun `a page without a local copy registers no link, the file is staged anyway`() = runTest {
        useCase()(wiki, target.copy(page = page.copy(lineage = null)), uris("beet.png"))

        assertTrue(store.all.single().documents.isEmpty())
    }

    @Test
    fun `offline, every name gets 4 hex digits of its reservation id`() = runTest {
        reserved = null

        val result = useCase()(wiki, target, uris("beet.png"))

        assertEquals(listOf("![beet-3fa0](bilder/beet-3fa0.png)"), result.snippets)
    }

    @Test
    fun `generic names and camera names get the digits online too`() = runTest {
        val result = useCase()(wiki, target, uris("image.png", "IMG_20261221_101010.jpg", "PXL_1234.jpg", "Garten.jpg"))

        assertEquals(
            listOf("image-3fa0.png", "IMG_20261221_101010-3fa1.jpg", "PXL_1234-3fa2.jpg", "Garten.jpg"),
            store.all.map { it.path.substringAfterLast('/') },
        )
    }

    @Test
    fun `a name taken in the tree, by an own staged file or by another upload gets the digits`() = runTest {
        reserved = setOf("garten/bilder/theirs.png", "elsewhere/beet.png")
        useCase()(wiki, target, uris("mine.png"))

        useCase()(wiki, target, uris("a.png", "mine.png", "theirs.png", "beet.png"))

        assertEquals(
            listOf("mine.png", "a-3fa1.png", "mine-3fa2.png", "theirs-3fa3.png", "beet.png"),
            store.all.map { it.path.substringAfterLast('/') },
        )
    }

    @Test
    fun `other files become plain links named after the file`() = runTest {
        assertEquals(listOf("[Plan.pdf](bilder/Plan.pdf)"), useCase()(wiki, target, uris("Plan.pdf")).snippets)
        assertEquals("application/pdf", store.all.single().mimeType)
    }

    @Test
    fun `the same bytes staged twice are stored once`() = runTest {
        useCase()(wiki, target, uris("Plan.pdf"))
        useCase()(wiki, target.copy(folderPath = "other"), uris("Plan.pdf"))

        assertEquals(2, store.all.size)
        assertEquals(1, store.all.map { it.sha256 }.distinct().size)
        assertEquals(1, store.directory.listFiles().orEmpty().size)
    }

    @Test
    fun `the alt text only applies to a single file`() = runTest {
        val result = useCase()(wiki, target, uris("Beet.png", "Rose.png"), "photo")
        assertEquals(listOf("![Beet](bilder/Beet.png)", "![Rose](bilder/Rose.png)"), result.snippets)
    }

    @Test
    fun `a failure keeps the files before it, and the failed file is not cleaned up`() = runTest {
        failOn = "Rose.png"
        val uris = uris("Beet.png", "Rose.png", "Tulpe.png")

        val result = useCase()(wiki, target, uris, "")

        assertEquals(listOf("![Beet](bilder/Beet.png)"), result.snippets)
        assertEquals(R.string.unknown_error, result.failure)
        assertEquals(listOf(uris[0]), cleanedUp)
        assertEquals(1, store.all.size)
    }

    @Test
    fun `cancelling ends staging, and no file is added without its link`() = runTest {
        cancelOn = "Rose.png"
        val uris = uris("Beet.png", "Rose.png")

        assertFailsWith<CancellationException> { useCase()(wiki, target, uris, "") }

        assertTrue(store.all.isEmpty())
        assertTrue(store.directory.listFiles().orEmpty().isEmpty(), "the copies are dropped")
        assertTrue(cleanedUp.isEmpty())
        assertEquals(0, stagedCalls)
    }

    @Test
    fun `no file is added before all are copied`() = runTest {
        val added = mutableListOf<Int>()
        useCase()(wiki, target, uris("Beet.png", "Rose.png", "Tulpe.png"), onProgress = { added += store.all.size })

        assertEquals(listOf(0), added.distinct())
        assertEquals(3, store.all.size)
    }

    @Test
    fun `a cancel while the files are added comes too late, all are added and get their links`() = runTest {
        val job = Job()
        var result: StageResult? = null
        val wiki = StageFilesUseCase.Wiki(uploads = wiki.uploads, currentIdOf = { job.cancel(); it }, lineageOf = { stored })
        launch(job) { result = useCase()(wiki, target, uris("Beet.png", "Rose.png")) }.join()

        assertEquals(2, store.all.size)
        assertEquals(1, stagedCalls)
        assertEquals(listOf("![Beet](bilder/Beet.png)", "![Rose](bilder/Rose.png)"), result?.snippets)
    }

    @Test
    fun `a page that got another id while the files were copied is registered with that`() = runTest {
        var id = "page-id"
        val wiki = StageFilesUseCase.Wiki(uploads = wiki.uploads, currentIdOf = { id })

        useCase()(wiki, target, uris("Beet.png"), onProgress = { id = "new-id" })

        assertEquals("new-id", store.all.single().documents.single().id)
    }

    @Test
    fun `when one file can't be added, those before it stay with their links`() = runTest {
        var asked = 0
        val wiki = StageFilesUseCase.Wiki(uploads = wiki.uploads, currentIdOf = { if (++asked == 2) throw IOException("disk full") else it })

        val result = useCase()(wiki, target, uris("Beet.png", "Rose.png", "Tulpe.png"))

        assertEquals(listOf("![Beet](bilder/Beet.png)"), result.snippets)
        assertEquals(R.string.unknown_error, result.failure)
        assertEquals(1, store.all.size)
        assertEquals(1, store.directory.listFiles().orEmpty().size, "the copies of the others are dropped")
    }

    @Test
    fun `each file reports how far copying it is`() = runTest {
        val reported = mutableListOf<TransferProgress>()
        useCase()(wiki, target, uris("Beet.png", "Plan.pdf"), "", onProgress = { reported += it })

        assertEquals(listOf("Beet.png", "Plan.pdf"), reported.map { it.name }.distinct())
        assertEquals(1f, reported.last().fraction)
        assertTrue(reported.all { it.upload })
    }

    @Test
    fun `an image wider than the limit gets the width, a smaller one or another file not`() = runTest {
        // the content is the file name, and the widths of these images are known
        val sized = useCase(widths = mapOf("wide.png" to 3000, "small.png" to 200))

        val result = sized(wiki, target, uris("wide.png", "small.png", "unknown.svg", "c.pdf"), "", maxWidth = 640)

        assertEquals(
            listOf("![wide](bilder/wide.png){ width=\"640\" }", "![small](bilder/small.png)", "![unknown](bilder/unknown.svg){ width=\"640\" }", "[c.pdf](bilder/c.pdf)"),
            result.snippets,
        )
    }

    @Test
    fun `an empty file is not staged, the server takes none`() = runTest {
        val result = useCase()(wiki, target, uris("Beet.png", "empty.txt"))

        assertEquals(R.string.upload_empty_file, result.failure)
        assertEquals(listOf("garten/bilder/Beet.png"), store.all.map { it.path })
        assertEquals(1, store.directory.listFiles().orEmpty().size)
    }

    @Test
    fun `the link is registered with the actor of the stored copy, also before the editor has its copy`() = runTest {
        stored = CopyLineage("stored-actor", "stored-epoch")

        useCase()(wiki, target.copy(page = page.copy(lineage = null)), uris("beet.png"))

        assertEquals("stored-actor", store.all.single().documents.single().actorId)
    }

    @Test
    fun `a file larger than the server takes is refused before it is copied`() = runTest {
        limit = 5
        reportedSizes["Plan.pdf"] = 1_000_000

        val result = useCase()(wiki, target, uris("Plan.pdf", "Beet.png"))

        assertEquals(R.string.upload_too_large, result.failure)
        assertTrue(store.all.isEmpty())
        assertTrue(store.directory.listFiles().orEmpty().isEmpty(), "nothing was copied")
    }

    @Test
    fun `a file that says nothing about its size is checked after copying`() = runTest {
        limit = 5

        val result = useCase()(wiki, target, uris("Plan.pdf"))

        assertEquals(R.string.upload_too_large, result.failure)
        assertTrue(store.directory.listFiles().orEmpty().isEmpty(), "the copy is dropped")
    }

    @Test
    fun `a cancel while a file is added leaves no copy behind`() = runTest {
        store.failAdd = CancellationException("cancelled")

        assertFailsWith<CancellationException> { useCase()(wiki, target, uris("Plan.pdf")) }

        assertTrue(store.directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `without a page the files are staged without links`() = runTest {
        val result = useCase()(wiki, StageTarget("", emptyList()), uris("Plan.pdf"))

        assertEquals("Plan.pdf", store.all.single().path)
        assertTrue(store.all.single().documents.isEmpty())
        assertNull(result.failure)
    }
}
