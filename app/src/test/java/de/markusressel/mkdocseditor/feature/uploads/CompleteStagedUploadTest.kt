package de.markusressel.mkdocseditor.feature.uploads

import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.CompleteStagedUpload
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompleteStagedUploadTest {

    private val store = FakeStagedUploadStore()
    private val keptFiles = mutableListOf<String>()
    private val keptPreviews = mutableListOf<Pair<String, Int>>()
    private var failKeeping = false

    private val completion = CompleteStagedUpload(
        store = store,
        keepFile = { id, _, _, file ->
            if (failKeeping) throw java.io.IOException("disk full")
            keptFiles += id
            assertTrue(file.isFile, "the bytes are still there while they are kept")
        },
        keepPreview = { id, _, bytes -> keptPreviews += id to bytes.size },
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

        completion.complete(upload, resource("id-a"))

        assertEquals(listOf("id-a"), keptFiles)
        assertEquals(listOf("id-a" to 10), keptPreviews)
        assertNull(store.get("a"))
        assertTrue(store.directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `another file or a large image is not kept, the caches have no budget yet`() = runTest {
        completion.complete(stage("video", "video/mp4"), resource("id-video"))
        val large = stage("large", "image/jpeg")
        completion.complete(store.update("large") { it.copy(size = 7L * 1024 * 1024) }!!, resource("id-large"))

        assertTrue(keptFiles.isEmpty())
        assertTrue(keptPreviews.isEmpty())
        assertNull(store.get("video"))
        assertNull(store.get(large.reservationId))
    }

    @Test
    fun `without a resource, or when keeping fails, the file is done all the same`() = runTest {
        completion.complete(stage("gone", "image/png"), null)
        failKeeping = true
        completion.complete(stage("full", "image/png"), resource("id-full"))

        assertNull(store.get("gone"))
        assertNull(store.get("full"))
    }
}
