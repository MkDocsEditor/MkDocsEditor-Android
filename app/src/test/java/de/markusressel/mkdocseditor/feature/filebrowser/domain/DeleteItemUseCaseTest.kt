package de.markusressel.mkdocseditor.feature.filebrowser.domain

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.HttpException
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DeleteItemUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DeleteOutcome
import de.markusressel.mkdocsrestclient.DummyMkDocsRestClient
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.SignedOutException
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import de.markusressel.mkdocsrestclient.reference.ItemRefModel
import kotlinx.coroutines.test.runTest
import java.net.ConnectException
import java.net.URL
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DeleteItemUseCaseTest {

    private var answer: Result<String, FuelError> = Result.success("")
    private val queued = mutableListOf<Triple<String, String, List<BacklinkModel>?>>()

    private val client = object : IMkDocsRestClient by DummyMkDocsRestClient() {
        override suspend fun deleteResource(id: String) = answer
        override suspend fun deleteSection(id: String, force: Boolean) = answer
    }

    private val useCase = DeleteItemUseCase(
        wiki = {
            DeleteItemUseCase.Wiki(
                client = client,
                deleteQueue = { resource, path, seen -> queued += Triple(resource.id, path, seen) },
                storedPathOf = { "garten/${it.name}" },
            )
        },
    )

    private val noResponse: FuelError = FuelError.wrap(ConnectException("offline"))

    private fun resource(pending: Boolean = false) = WikiItem.Resource(
        ResourceData(
            entityId = 0, id = "r1", name = "x.jpg", filesize = 1, modtime = Date(1), isOfflineAvailable = false,
            pending = if (pending) de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile(
                reservationId = "res", path = "garten/x.jpg", own = true,
                state = de.markusressel.mkdocseditor.feature.uploads.domain.PendingState.entries.first(), size = 1, received = 0, mimeType = null,
            ) else null,
        )
    )

    private val seen = listOf(
        BacklinkModel(
            source = ItemRefModel("document", "p1", "p1.md", "p1"), kind = "image", line = 1, column = 1, destination = "x.jpg",
            anchor = "", target = ItemRefModel("resource", "r1", "x.jpg", "x.jpg"),
        )
    )

    @Test
    fun `a file without a connection is queued, with its path and the pages shown`() = runTest {
        answer = Result.error(noResponse)

        assertEquals(DeleteOutcome.Queued, useCase(resource(), force = false, seen = seen))

        assertEquals(listOf<Triple<String, String, List<BacklinkModel>?>>(Triple("r1", "garten/x.jpg", seen)), queued)
    }

    @Test
    fun `a file whose account signed out is queued, and does not count as offline`() = runTest {
        answer = Result.error(FuelError.wrap(SignedOutException()))

        assertEquals(DeleteOutcome.QueuedUntilSignIn, useCase(resource(), force = false, seen = seen))

        assertEquals("r1", queued.single().first)
    }

    @Test
    fun `folders and pages are not queued, nor answers of the server`() = runTest {
        answer = Result.error(noResponse)
        val folder = WikiItem.Section(SectionData(entityId = 0, id = "s1", name = "garten", subsections = emptyList(), documents = emptyList(), resources = emptyList()))
        assertSame(noResponse, assertFailsWith<FuelError> { useCase(folder, force = false) })

        val error = FuelError.wrap(HttpException(500, "boom"), Response(url = URL("http://localhost/"), statusCode = 500))
        answer = Result.error(error)
        assertSame(error, assertFailsWith<FuelError> { useCase(resource(), force = false) })

        assertTrue(queued.isEmpty())
    }

    @Test
    fun `a file not on the server yet fails, and is not queued`() = runTest {
        answer = Result.error(noResponse)
        assertFailsWith<FuelError> { useCase(resource(pending = true), force = false) }
        assertTrue(queued.isEmpty())
    }
}
