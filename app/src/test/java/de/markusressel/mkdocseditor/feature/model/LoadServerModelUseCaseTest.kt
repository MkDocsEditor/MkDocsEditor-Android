package de.markusressel.mkdocseditor.feature.model

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.fuel.core.requests.DefaultBody
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.model.domain.LoadServerModelUseCase
import de.markusressel.mkdocseditor.feature.model.domain.ServerModel
import de.markusressel.mkdocseditor.feature.model.domain.isModel
import de.markusressel.mkdocseditor.feature.model.domain.isOpenScad
import de.markusressel.mkdocsrestclient.DummyMkDocsRestClient
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayInputStream
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LoadServerModelUseCaseTest {

    private var answer: Result<ByteArray, FuelError> = Result.success(ByteArray(0))
    private val requested = mutableListOf<String>()

    private val client = object : IMkDocsRestClient by DummyMkDocsRestClient() {
        override suspend fun getResourceModel(id: String): Result<ByteArray, FuelError> = answer.also { requested += id }
    }
    private val loadModel = LoadServerModelUseCase(client)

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
    fun `OpenSCAD files are models too`() {
        assertTrue(isModel("halter.scad") && isOpenScad("Halter.SCAD") && !isOpenScad("halter.stl"))
    }
}
