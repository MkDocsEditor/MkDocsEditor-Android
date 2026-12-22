package de.markusressel.mkdocseditor.feature.filebrowser.domain

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.HttpException
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.doc
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.section
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DeleteItemUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DeleteOutcome
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.OwnFiles
import de.markusressel.mkdocseditor.feature.uploads.data.KeptVersion
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceTarget
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.data.replacesOf
import de.markusressel.mkdocseditor.feature.uploads.domain.ChangedOnServer
import de.markusressel.mkdocsrestclient.DummyMkDocsRestClient
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.SignedOutException
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import de.markusressel.mkdocsrestclient.reference.ItemRefModel
import de.markusressel.mkdocsrestclient.resource.ConditionalDeleteAnswer
import kotlinx.coroutines.test.runTest
import java.io.IOException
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

    private var staged = emptyList<StagedUpload>()
    private var conditionalAnswer: Result<ConditionalDeleteAnswer, FuelError> = Result.success(ConditionalDeleteAnswer.Deleted)
    private val conditional = mutableListOf<Pair<String, String>>()
    private val queuedVersions = mutableListOf<Pair<String?, ChangedOnServer?>>()
    private val discarded = mutableListOf<String>()

    private val client = object : IMkDocsRestClient by DummyMkDocsRestClient() {
        override suspend fun deleteResource(id: String) = answer
        override suspend fun deleteResourceIf(id: String, sha256: String): Result<ConditionalDeleteAnswer, FuelError> {
            conditional += id to sha256
            assertTrue(discarded.isEmpty(), "the new version is given up only after the delete")
            return conditionalAnswer
        }
        override suspend fun deleteSection(id: String, force: Boolean) = answer
    }

    private val ownFiles = object : OwnFiles {
        override suspend fun stagedReplacesOf(resourceId: String) = staged.replacesOf(resourceId)
        override suspend fun queueDelete(
            resource: ResourceData, path: String, seen: List<BacklinkModel>?, knownSha256: String?, changed: ChangedOnServer?,
        ) {
            if (!queueWorks) throw IOException("disk full")
            assertTrue(discarded.isEmpty(), "the new version is given up only after the delete is queued")
            queued += Triple(resource.id, path, seen)
            queuedVersions += knownSha256 to changed
        }
        override suspend fun discard(reservationId: String) { discarded += reservationId }
    }
    private var queueWorks = true

    private val useCase = DeleteItemUseCase(
        wiki = { DeleteItemUseCase.Wiki(client = client, ownFiles = ownFiles, storedPathOf = { "garten/${it.name}" }) },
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

    private fun stageReplace() {
        staged = listOf(
            StagedUpload(
                reservationId = "new", owner = UploadOwner("wiki:443", "anna"), path = "garten/x.jpg", sha256 = "mine", size = 2,
                mimeType = "image/jpeg", replace = ReplaceTarget("r1", "base"),
            )
        )
    }

    @Test
    fun `a file with a staged new version goes only as the version that one replaces, then the new version is given up`() = runTest {
        for (gone in listOf(ConditionalDeleteAnswer.Deleted, ConditionalDeleteAnswer.Gone)) {
            conditional.clear()
            discarded.clear()
            stageReplace()
            conditionalAnswer = Result.success(gone)

            assertEquals(DeleteOutcome.Deleted, useCase(resource(), force = false, seen = seen))

            assertEquals(listOf("r1" to "base"), conditional)
            assertEquals(listOf("new"), discarded)
            assertTrue(queued.isEmpty())
        }
    }

    @Test
    fun `without a connection, the delete is queued with the base of the staged version`() = runTest {
        stageReplace()
        conditionalAnswer = Result.error(noResponse)

        assertEquals(DeleteOutcome.Queued, useCase(resource(), force = false, seen = null))

        assertEquals(listOf<Pair<String?, ChangedOnServer?>>("base" to null), queuedVersions)
        assertEquals(null, queued.single().third, "links that were never checked stay unknown")
        assertEquals(listOf("new"), discarded)
    }

    @Test
    fun `the delete of a replaced file whose account signed out waits for the sign-in`() = runTest {
        stageReplace()
        conditionalAnswer = Result.error(FuelError.wrap(SignedOutException()))

        assertEquals(DeleteOutcome.QueuedUntilSignIn, useCase(resource(), force = false, seen = null))

        assertEquals(listOf<Pair<String?, ChangedOnServer?>>("base" to null), queuedVersions)
        assertEquals(listOf("new"), discarded)
    }

    @Test
    fun `a file someone else changed waits for the user`() = runTest {
        stageReplace()
        conditionalAnswer = Result.success(ConditionalDeleteAnswer.Changed("theirs"))

        assertEquals(DeleteOutcome.Changed, useCase(resource(), force = false, seen = seen))

        assertEquals(listOf<Pair<String?, ChangedOnServer?>>("base" to ChangedOnServer("theirs")), queuedVersions)
        assertEquals(listOf("new"), discarded)
    }

    @Test
    fun `a delete that fails keeps the staged version`() = runTest {
        stageReplace()
        conditionalAnswer = Result.success(ConditionalDeleteAnswer.Failed(403))
        assertEquals(403, assertFailsWith<FuelError> { useCase(resource(), force = false) }.response.statusCode)

        conditionalAnswer = Result.error(noResponse)
        queueWorks = false
        assertFailsWith<IOException> { useCase(resource(), force = false) }

        assertTrue(discarded.isEmpty())
    }

    @Test
    fun `a new version that already goes next to the file has nothing to do with its delete`() = runTest {
        stageReplace()
        staged = staged.map { it.copy(keptBoth = KeptVersion("r1", "garten/x.jpg", "theirs", 1, 1)) }

        assertEquals(DeleteOutcome.Deleted, useCase(resource(), force = false, seen = seen))

        assertTrue(conditional.isEmpty(), "the version on screen is the one of the server")
        assertTrue(discarded.isEmpty(), "the user's own version still goes to the server")
    }

    @Test
    fun `the pages of a folder are known as deleted here before the server answers, and not when it refuses`() = runTest {
        val inner = section("s2", "inner", documents = listOf(doc("p2", "b")))
        val folder = WikiItem.Section(section("s1", "outer", subsections = listOf(inner), documents = listOf(doc("p1", "a"))))
        val calls = mutableListOf<String>()
        val delete = DeleteItemUseCase(wiki = {
            DeleteItemUseCase.Wiki(
                client = client, ownFiles = ownFiles, storedPathOf = { null },
                onDeleting = { calls += "deleting ${it.sorted()}" }, onNotDeleted = { calls += "kept ${it.sorted()}" },
            )
        })

        assertEquals(DeleteOutcome.Deleted, delete(folder, force = false))
        assertEquals(listOf("deleting [p1, p2]"), calls)

        answer = Result.error(noResponse)
        assertFailsWith<FuelError> { delete(folder, force = false) }
        assertEquals(listOf("deleting [p1, p2]", "deleting [p1, p2]", "kept [p1, p2]"), calls)
    }
}
