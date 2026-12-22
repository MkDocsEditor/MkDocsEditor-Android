package de.markusressel.mkdocseditor.feature.filebrowser.domain

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DownloadResourceUseCase
import de.markusressel.mkdocseditor.storage.ResourceFiles
import de.markusressel.mkdocseditor.storage.ResourceVariant
import de.markusressel.mkdocsrestclient.DummyMkDocsRestClient
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DownloadResourceUseCaseTest {

    private val root: File = Files.createTempDirectory("kept").toFile()
    private val files = ResourceFiles(root, { null }, { 1_000 })
    private val downloads = mutableListOf<String>()
    private var offline = false

    private val client = object : IMkDocsRestClient by DummyMkDocsRestClient() {
        override suspend fun downloadResourceTo(id: String, target: File, onProgress: (Long, Long) -> Unit): Result<File, FuelError> {
            if (offline) return Result.error(FuelError.wrap(IOException("offline")))
            downloads += id
            target.writeBytes("server $id".toByteArray())
            return Result.success(target)
        }

        override suspend fun downloadResource(id: String, onProgress: (Long, Long) -> Unit): Result<ByteArray, FuelError> =
            error("the whole file in memory")
    }

    private val useCase = DownloadResourceUseCase({ DownloadResourceUseCase.Source(client, files) }, { 1_000 })

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `a kept version is used without a download`() = runTest {
        files.write("a", Date(5), ResourceVariant.Original("a.png"), "kept".toByteArray(), shown = 1)

        val path = useCase("a", "a.png", Date(5))

        assertContentEquals("kept".toByteArray(), path.toFile().readBytes())
        assertEquals(emptyList(), downloads)
    }

    @Test
    fun `a download goes into a file and is kept as shown`() = runTest {
        val path = useCase("a", "a.png", Date(5))

        assertContentEquals("server a".toByteArray(), path.toFile().readBytes())
        assertTrue(files.has("a", Date(5), ResourceVariant.Original("a.png")))
        assertEquals(emptyList(), File(root, ".incoming").listFiles().orEmpty().toList())
    }

    @Test
    fun `never a still, a large image kept only as a still is downloaded in full`() = runTest {
        files.write("big", Date(5), ResourceVariant.Still(ResourceVariant.THUMBNAIL_PX), "still".toByteArray(), shown = null)

        val path = useCase("big", "big.jpg", Date(5))

        assertEquals(listOf("big"), downloads)
        assertContentEquals("server big".toByteArray(), path.toFile().readBytes())
    }

    @Test
    fun `offline without a kept version it fails`() = runTest {
        offline = true

        assertFailsWith<FuelError> { useCase("a", "a.png", Date(5)) }
        assertEquals(emptyList(), File(root, ".incoming").listFiles().orEmpty().toList())
    }
}
