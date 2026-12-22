package de.markusressel.mkdocseditor.feature.model

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.fuel.core.requests.DefaultBody
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.model.domain.LoadServerModelUseCase
import de.markusressel.mkdocseditor.feature.model.domain.ServerModel
import de.markusressel.mkdocseditor.feature.model.domain.isModel
import de.markusressel.mkdocseditor.feature.model.domain.isOpenScad
import de.markusressel.mkdocseditor.feature.model.data.ModelFiles
import de.markusressel.mkdocseditor.feature.model.domain.MAX_MODEL_BYTES
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.Preview
import de.markusressel.mkdocseditor.feature.resource.ui.previewOf
import de.markusressel.mkdocsrestclient.CachedDownload
import de.markusressel.mkdocsrestclient.DummyMkDocsRestClient
import de.markusressel.mkdocsrestclient.ResponseTooLargeException
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import org.junit.jupiter.api.io.TempDir
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoadServerModelUseCaseTest {

    private var answer: Result<ByteArray, FuelError> = Result.success(ByteArray(0))
    private val requested = mutableListOf<String>()
    private val sentEtags = mutableListOf<String?>()

    /** the server answers 304 to this ETag */
    private var currentEtag: String? = null

    private val client = object : IMkDocsRestClient by DummyMkDocsRestClient() {
        override suspend fun getResourceModel(id: String, maxBytes: Long, cached: CachedDownload?): Result<CachedDownload, FuelError> {
            requested += id
            sentEtags += cached?.etag
            if (cached != null && cached.etag == currentEtag) return Result.success(cached)
            return answer.fold({ Result.success(CachedDownload(it, currentEtag)) }, { Result.error(it) })
        }
    }
    @TempDir
    lateinit var dir: File

    private val loadModel by lazy { LoadServerModelUseCase({ "1/anna" to client }, ModelFiles(dir)) }

    private val stl = """
        solid test
          facet normal 0 0 1
            outer loop
              vertex 0 0 0
              vertex 1 0 0
              vertex 0 1 0
            endloop
          endfacet
        endsolid test
    """.trimIndent().toByteArray()

    private fun httpError(status: Int, body: String) = Result.error(
        FuelError.wrap(
            RuntimeException("HTTP $status"),
            Response(
                url = URL("http://localhost/resource/r1/model/"),
                statusCode = status,
                body = DefaultBody.from({ ByteArrayInputStream(body.toByteArray()) }, { body.length.toLong() }),
            ),
        )
    )

    @Test
    fun `the rendered model is read as STL`() = runTest {
        answer = Result.success(stl)
        val model = assertIs<ServerModel.Loaded>(loadModel("r1"))
        assertEquals(1, model.mesh.triangleCount)
        assertEquals(listOf("r1"), requested)
    }

    @Test
    fun `a failed render shows the message of OpenSCAD, other errors do not`() = runTest {
        answer = httpError(
            422,
            """{"name": "Unprocessable Entity", "code": "model_render_failed", "message": "ERROR: Parser error in file \"halter.scad\", line 3: syntax error\n", "details": {}}""",
        )
        assertEquals(ServerModel.RenderFailed("ERROR: Parser error in file \"halter.scad\", line 3: syntax error"), loadModel("r1"))

        // a body that is not JSON shows as it is
        answer = httpError(422, "ERROR: Parser error in file \"halter.scad\", line 3: syntax error\n")
        assertEquals(ServerModel.RenderFailed("ERROR: Parser error in file \"halter.scad\", line 3: syntax error"), loadModel("r1"))

        answer = httpError(404, """{"name": "Not Found", "code": "not-found", "message": "not found"}""")
        assertEquals(ServerModel.Unavailable, loadModel("r1"))

        answer = httpError(500, "internal error")
        assertEquals(ServerModel.Failed, loadModel("r1"))

        answer = Result.success("not a model".toByteArray())
        assertEquals(ServerModel.Failed, loadModel("r1"))
    }

    @Test
    fun `a model opened again is only checked with the server, and offline the last one shows`() = runTest {
        currentEtag = "\"v1\""
        answer = Result.success(stl)
        assertIs<ServerModel.Loaded>(loadModel("r1"))
        answer = Result.success("not a model".toByteArray())
        // 304: the copy from before
        assertIs<ServerModel.Loaded>(loadModel("r1"))
        assertEquals(listOf(null, "\"v1\""), sentEtags)
        // after process death too
        assertIs<ServerModel.Loaded>(LoadServerModelUseCase({ "1/anna" to client }, ModelFiles(dir))("r1"))
        assertEquals(listOf(null, "\"v1\"", "\"v1\""), sentEtags)

        currentEtag = "\"v2\""
        answer = Result.error(FuelError.wrap(IOException("offline")))
        assertIs<ServerModel.Loaded>(loadModel("r1"))

        // an answer of the server replaces it
        answer = httpError(422, "ERROR")
        assertEquals(ServerModel.RenderFailed("ERROR"), loadModel("r1"))
        answer = Result.error(FuelError.wrap(IOException("offline")))
        assertEquals(ServerModel.Failed, loadModel("r1"))
    }

    @Test
    fun `a model too large for the memory, and a page of a proxy as the message`() = runTest {
        answer = Result.error(FuelError.wrap(ResponseTooLargeException(MAX_MODEL_BYTES)))
        assertEquals(ServerModel.TooLarge, loadModel("r1"))

        answer = httpError(422, "<html>" + "x".repeat(100_000))
        val message = assertIs<ServerModel.RenderFailed>(loadModel("r1")).message
        assertTrue(message.length <= 4001 && message.endsWith("…"))
    }

    @Test
    fun `a model the server does not render shows the source, the others their state`() {
        assertNull(previewOf(ServerModel.Unavailable))
        assertEquals(Preview.TooLarge, previewOf(ServerModel.TooLarge))
        assertEquals(Preview.Failed, previewOf(ServerModel.Failed))
        assertEquals(Preview.RenderFailed("ERROR"), previewOf(ServerModel.RenderFailed("ERROR")))
    }

    @Test
    fun `OpenSCAD files are models too`() {
        assertTrue(isModel("halter.scad") && isOpenScad("Halter.SCAD") && !isOpenScad("halter.stl"))
    }
}
