package de.markusressel.mkdocseditor.feature.editor.domain

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.storage.ResourceFiles
import de.markusressel.mkdocseditor.storage.ResourceVariant
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** The preview shows the kept still of a large image whose original is not on the device */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class PreviewFileCacheTest {

    private val root: File = Files.createTempDirectory("kept").toFile()
    private val files = ResourceFiles(root, { null }, { 1_000 })
    private val downloaded = mutableListOf<String>()

    private val cache = PreviewFileCache(
        download = { resource ->
            downloaded += resource.id
            files.write(resource.id, resource.modtime, ResourceVariant.Original(resource.name), "original".toByteArray(), shown = 1)!!.toPath()
        },
        currentFiles = { files },
    )

    private fun image(id: String) = ResourceData(entityId = 0, id = id, name = "$id.jpg", filesize = 20_000_000, modtime = Date(5), isOfflineAvailable = false)

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `the kept still stands in for a large image, without a download`() = runTest {
        files.write("big", Date(5), ResourceVariant.Still(ResourceVariant.THUMBNAIL_PX), "still".toByteArray(), shown = null)

        assertContentEquals("still".toByteArray(), cache.get(image("big")))
        assertEquals(emptyList(), downloaded)
    }

    @Test
    fun `the original wins over the still once it is kept`() = runTest {
        files.write("big", Date(5), ResourceVariant.Still(ResourceVariant.THUMBNAIL_PX), "still".toByteArray(), shown = null)
        files.write("big", Date(5), ResourceVariant.Original("big.jpg"), "kept original".toByteArray(), shown = 1)

        cache.get(image("big"))

        assertEquals(listOf("big"), downloaded, "the original, which the download returns as kept")
    }

    @Test
    fun `without a still the original is downloaded`() = runTest {
        assertContentEquals("original".toByteArray(), cache.get(image("plain")))
        assertEquals(listOf("plain"), downloaded)
    }
}
