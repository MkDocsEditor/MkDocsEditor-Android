package de.markusressel.mkdocseditor.feature.uploads

import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceTarget
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.CompleteStagedUpload
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompleteStagedUploadTest {

    private val store = FakeStagedUploadStore()
    private val keptFiles = mutableListOf<String>()
    private val keptPreviews = mutableListOf<Pair<String, Int>>()
    private var failKeeping = false
    private val replaced = mutableListOf<Pair<String, String?>>()
    private var outcomeKnown = true
    private val sent = mutableListOf<Pair<String, Long>>()

    /** what happens to the files right after one was noted as sent */
    private var onSent: () -> Unit = {}

    private val completion = CompleteStagedUpload(
        store = store,
        keepFile = { id, _, _, file ->
            if (failKeeping) throw java.io.IOException("disk full")
            keptFiles += id
            assertTrue(file.isFile, "the bytes are still there while they are kept")
        },
        keepPreview = { id, _, bytes -> keptPreviews += id to bytes.size },
        onReplaced = { upload, resource -> replaced += upload.reservationId to resource?.id; outcomeKnown },
        onSent = {
            sent += it.reservationId to it.revision
            onSent()
        },
    )

    @AfterEach
    fun cleanUp() {
        store.close()
    }

    private fun stage(id: String, mimeType: String): StagedUpload = store.add(
        StagedUpload(reservationId = id, owner = UploadOwner("wiki:443", "anna"), path = id, sha256 = "", size = 0, mimeType = mimeType),
        content = ByteArray(10),
    )

    private fun resource(id: String) = ResourceModel(type = "resource", id = id, name = "$id.bin", filesize = 10, modtime = Date(0))

    @Test
    fun `an image is kept for the preview under its final id, then the staged copy goes`() = runTest {
        val upload = stage("a", "image/png")

        completion.complete(upload, resource("id-a"), justCreated = true)

        assertEquals(listOf("id-a"), keptFiles)
        assertEquals(listOf("id-a" to 10), keptPreviews)
        assertNull(store.get("a"))
        assertTrue(store.directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `another file or a large image is not kept, the caches have no budget yet`() = runTest {
        completion.complete(stage("video", "video/mp4"), resource("id-video"), justCreated = true)
        val large = stage("large", "image/jpeg")
        completion.complete(store.update("large") { it.copy(size = 7L * 1024 * 1024) }!!, resource("id-large"), justCreated = true)

        assertTrue(keptFiles.isEmpty())
        assertTrue(keptPreviews.isEmpty())
        assertNull(store.get("video"))
        assertNull(store.get(large.reservationId))
    }

    @Test
    fun `without a resource, or when keeping fails, the file is done all the same`() = runTest {
        completion.complete(stage("gone", "image/png"), null, justCreated = true)
        failKeeping = true
        completion.complete(stage("full", "image/png"), resource("id-full"), justCreated = true)

        assertNull(store.get("gone"))
        assertNull(store.get("full"))
    }

    @Test
    fun `a file that was there before may be another version by now, and is not kept`() = runTest {
        completion.complete(stage("a", "image/png"), resource("id-a"), justCreated = false)

        assertTrue(keptFiles.isEmpty())
        assertTrue(keptPreviews.isEmpty())
        assertNull(store.get("a"))
    }

    @Test
    fun `a replace stays staged until it is known what became of the file`() = runTest {
        stage("a", "image/png")
        val upload = store.update("a") { it.copy(replace = ReplaceTarget("r1", "base")) }!!
        outcomeKnown = false

        assertFalse(completion.complete(upload, resource("id-a"), justCreated = true))
        assertTrue(store.bytesOf(store.get("a")!!).isFile)

        outcomeKnown = true
        assertTrue(completion.complete(upload, resource("id-a"), justCreated = true))
        assertNull(store.get("a"))
        assertEquals(listOf<Pair<String, String?>>("a" to "id-a", "a" to "id-a"), replaced)
    }

    @Test
    fun `a file staged again right before it goes is noted once more, a replace never`() = runTest {
        val photo = stage("photo", "image/jpeg")
        onSent = { store.update("photo") { it.restaged() } }

        completion.complete(photo, resource = null, justCreated = false)

        assertEquals(listOf("photo" to 0L, "photo" to 1L), sent)
        assertNull(store.get("photo"))

        sent.clear()
        val linked = stage("linked", "image/jpeg")
        onSent = { store.update("linked") { it.copy(addedLinks = listOf(LinkingPage("page", "actor-2", "index.md", "linked"))) } }
        completion.complete(linked, resource = null, justCreated = false)
        assertEquals(listOf("linked" to 0L, "linked" to 0L), sent, "a link another page got meanwhile")

        sent.clear()
        val replace = stage("new", "image/jpeg").copy(replace = ReplaceTarget("r1", "b"))
        store.update("new") { replace.restaged() }
        completion.complete(replace, resource = null, justCreated = false)
        assertTrue(sent.isEmpty())
    }
}
