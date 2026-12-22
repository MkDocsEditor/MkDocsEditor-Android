package de.markusressel.mkdocseditor.feature.filebrowser.domain

import de.markusressel.mkdocseditor.R
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.fuel.core.requests.DefaultBody
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.doc
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.section
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.MoveItemUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.MoveOutcome
import de.markusressel.mkdocsrestclient.DummyMkDocsRestClient
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.reference.ItemType
import de.markusressel.mkdocsrestclient.reference.MoveRequestModel
import de.markusressel.mkdocsrestclient.reference.MoveResultModel
import de.markusressel.mkdocsrestclient.reference.MovedItemModel
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayInputStream
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class MoveItemUseCaseTest {

    private fun client(answer: (MoveRequestModel) -> Result<MoveResultModel, FuelError>, requests: MutableList<MoveRequestModel>) =
        object : IMkDocsRestClient by DummyMkDocsRestClient() {
            override suspend fun move(request: MoveRequestModel): Result<MoveResultModel, FuelError> {
                requests += request
                return answer(request)
            }
        }

    private fun useCase(client: IMkDocsRestClient) = MoveItemUseCase(client = { client })

    private fun result(dryRun: Boolean) = MoveResultModel(
        dryRun = dryRun,
        type = ItemType.SECTION,
        id = "s-a",
        oldPath = "a",
        newPath = "b/a",
        moved = listOf(
            MovedItemModel(ItemType.SECTION, "s-a", "a", "b/a"),
            MovedItemModel(ItemType.DOCUMENT, "d-1", "a/one.md", "b/a/one.md"),
        ),
        documents = emptyList(),
        config = emptyList(),
    )

    private val item = WikiItem.Section(section("s-a", "a", documents = listOf(doc("d-1", "one"), doc("d-2", "two"))))

    @Test
    fun `a move sends the request and answers what moved`() = runTest {
        val requests = mutableListOf<MoveRequestModel>()
        val useCase = useCase(client({ Result.success(result(it.dryRun)) }, requests))

        val outcome = useCase(item, parentId = "s-b", name = null, dryRun = true)

        assertIs<MoveOutcome.Done>(outcome)
        assertEquals(listOf(MoveRequestModel(type = "section", id = "s-a", parent = "s-b", name = null, dryRun = true)), requests)
    }

    private fun fuelError(status: Int, body: String) = FuelError.wrap(
        RuntimeException("HTTP $status"),
        Response(
            url = URL("http://localhost/move/"),
            statusCode = status,
            body = DefaultBody.from({ ByteArrayInputStream(body.toByteArray()) }, { body.length.toLong() }),
        ),
    )

    @Test
    fun `errors carry the status and the reason of the backend`() = runTest {
        val error = fuelError(409, """{"code":"conflict","message":"b/a exists","details":{"reason":"exists","path":"b/a"}}""")
        val useCase = useCase(client({ Result.error(error) }, mutableListOf()))

        val outcome = useCase(item, parentId = "s-b", name = null, dryRun = true)

        assertEquals(MoveOutcome.Failed(409, "exists", "b/a exists", path = "b/a"), outcome)
    }

    @Test
    fun `a path a file on its way holds is told apart from a taken one`() {
        val reserved = MoveItemUseCase.failure(
            fuelError(409, """{"code":"conflict","message":"b/a is reserved","details":{"reason":"exists","path":"b/a","reserved":true}}"""),
        )
        assertEquals(MoveOutcome.Failed.RESERVED, reserved.reason)
        assertEquals("b/a", reserved.path)

        // an item is there: the backend leaves `reserved` out
        val taken = MoveItemUseCase.failure(
            fuelError(409, """{"code":"conflict","message":"b/a exists","details":{"reason":"exists","path":"b/a"}}"""),
        )
        assertEquals(MoveOutcome.Failed.EXISTS, taken.reason)
    }

    @Test
    fun `errors without a JSON body do not show the raw text`() {
        val failed = MoveItemUseCase.failure(fuelError(502, "Bad Gateway"))
        assertEquals(502, failed.status)
        assertNull(failed.reason)
        assertEquals("", failed.message)
        assertEquals(R.string.error_server, failed.fallback)
    }

    @Test
    fun `an older backend without the endpoint is recognised`() {
        // the default 404 of the web framework has no error code
        assertEquals(MoveOutcome.Failed.UNSUPPORTED, MoveItemUseCase.failure(fuelError(404, """{"message":"Not Found"}""")).reason)
        // a 404 of the backend itself (unknown id) has one
        assertNull(MoveItemUseCase.failure(fuelError(404, """{"code":"not-found","message":"No item with id '1' found"}""")).reason)
    }
}
