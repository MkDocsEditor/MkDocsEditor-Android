package de.markusressel.mkdocseditor.feature.uploads

import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.SendStagedFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadCompletion
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadTarget
import de.markusressel.mkdocsrestclient.reservation.ReservationContentAnswer
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import de.markusressel.mkdocsrestclient.reservation.ReservationResultModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalStdlibApi::class)
class SendStagedFilesTest {

    private val owner = UploadOwner("wiki:443", "anna")
    private val store = FakeStagedUploadStore()
    private val api = FakeReservationApi()
    private val completed = mutableListOf<Pair<String, ResourceModel?>>()
    private var now = 0L
    private var completes = true
    private val created = mutableListOf<Boolean>()

    private val completion = UploadCompletion { upload, resource, justCreated ->
        created += justCreated
        completed += upload.reservationId to resource
        if (completes) store.remove(upload.reservationId)
        completes
    }

    @AfterEach
    fun cleanUp() {
        store.close()
    }

    private var selected = true
    private val target: UploadTarget = UploadTarget(owner, store, api, completion, isSelected = { selected })

    private fun sender(scope: CoroutineScope, maxRunMs: Long = 60_000) = SendStagedFiles(
        registrations = PendingRegistrations(
            { target }, scope, device = { null }, clock = { now }, io = scope.coroutineContext[CoroutineDispatcher]!!,
        ),
        clock = { now },
        chunkBytes = 4,
        maxRunMs = maxRunMs,
    )

    private fun stage(id: String, bytes: Int = 10, mimeType: String = "image/png", createdAt: Long = 0): StagedUpload =
        store.add(
            StagedUpload(reservationId = id, owner = owner, path = id, sha256 = "", size = 0, mimeType = mimeType, createdAt = createdAt),
            content = ByteArray(bytes) { it.toByte() },
        )

    @Test
    fun `a file whose completion could not be told apart yet is tried again, and the others go`() = runTest {
        stage("a", createdAt = 1)
        stage("b", createdAt = 2)
        completes = false

        assertEquals(SendStagedFiles.Result.TryAgainLater, sender(backgroundScope)(target))

        assertEquals(listOf("a", "b"), completed.map { it.first }, "each once in a run")
        assertEquals(1, store.get("a")!!.failures)

        completes = true
        // the server answers any chunk of a file it finished with the file
        api.onChunk = { id, _, _ -> ReservationContentAnswer.Done(api.resource(id, 10)) }
        now += StagedUpload.FIRST_RETRY_DELAY_MS
        created.clear()
        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(target))
        assertNull(store.get("a"))
        assertEquals(listOf(false, false), created, "a repeated answer may name a newer version")
    }

    @Test
    fun `a file is registered, sent in chunks, and dropped when the server has it`() = runTest {
        stage("a")

        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(target))

        assertEquals(listOf(0L to 4L, 4L to 4L, 8L to 2L), api.chunks.map { it.second to it.third })
        assertEquals("a", completed.single().first)
        assertNull(store.get("a"))
        assertTrue(store.directory.listFiles().orEmpty().isEmpty(), "the staged bytes are gone")
    }

    @Test
    fun `a file discarded while a chunk is on its way sends no more, and the other files still go`() = runTest {
        stage("a")
        stage("b")
        api.onChunk = { id, offset, _ ->
            if (id == "a" && offset == 0L) store.remove("a")
            null
        }

        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(target))

        assertEquals(listOf(0L), api.chunks.filter { it.first == "a" }.map { it.second })
        assertNull(store.get("a"))
        assertEquals(listOf("b"), completed.map { it.first })
    }

    @Test
    fun `sending resumes where the server is`() = runTest {
        stage("a")
        api.received["a"] = 8

        sender(backgroundScope)(target)

        assertEquals(listOf(8L to 2L), api.chunks.map { it.second to it.third })
    }

    @Test
    fun `images go first, then the oldest`() = runTest {
        stage("old.pdf", mimeType = "application/pdf", createdAt = 1)
        stage("new.png", createdAt = 3)
        stage("old.png", createdAt = 2)

        sender(backgroundScope)(target)

        assertEquals(listOf("old.png", "new.png", "old.pdf"), completed.map { it.first })
    }

    @Test
    fun `without a connection the file stays, and the next run goes on where the server is`() = runTest {
        stage("a")
        api.onChunk = { _, offset, _ ->
            if (offset == 4L) {
                api.unreachable = true
                null
            } else null
        }

        assertEquals(SendStagedFiles.Result.TryAgainLater, sender(backgroundScope)(target))
        assertEquals(4, store.get("a")!!.received)

        api.unreachable = false
        api.onChunk = null
        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(target))
        assertNull(store.get("a"))
    }

    @Test
    fun `a chunk at the wrong offset goes on from the server's`() = runTest {
        stage("a")
        // the server got a chunk whose answer was lost
        store.update("a") { it.copy(state = StagedState.Registered, received = 0) }
        api.received["a"] = 4

        sender(backgroundScope)(target)

        assertEquals(listOf(0L, 4L, 8L), api.chunks.map { it.second })
        assertEquals("a", completed.single().first)
    }

    @Test
    fun `a hash mismatch starts again from zero, three times at most`() = runTest {
        stage("a")
        api.onChunk = { id, offset, length ->
            if (offset + length >= 10) {
                api.received[id] = 0
                ReservationContentAnswer.HashMismatch
            } else null
        }

        sender(backgroundScope)(target)

        assertEquals(4, api.chunks.count { it.second == 0L }, "the first try and three more")
        val rejected = store.get("a")!!
        assertEquals(StagedState.Rejected, rejected.state)
        assertEquals("hash-mismatch", rejected.reason)
        assertTrue(store.bytesOf(rejected).isFile, "a rejected file keeps its bytes")
    }

    @Test
    fun `a reservation the server lost registers again with the same id`() = runTest {
        stage("a")
        var lost = true
        api.onChunk = { _, _, _ ->
            if (lost) {
                lost = false
                ReservationContentAnswer.Refused(404, "not-found", null, null)
            } else null
        }

        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(target))

        assertEquals(listOf("a", "a"), api.registrations.flatten().map { it.reservationId })
        assertNull(store.get("a"))
    }

    @Test
    fun `a registration the server rejected, expired or cancelled meanwhile registers again`() = runTest {
        stage("a")
        var expired = true
        api.onChunk = { _, _, _ ->
            if (expired) {
                expired = false
                ReservationContentAnswer.Refused(409, "conflict", "state", "the registration expired")
            } else null
        }

        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(target))

        assertEquals(2, api.registrations.size)
        assertNull(store.get("a"))
    }

    @Test
    fun `a file that left the tree right after it was done is dropped all the same`() = runTest {
        stage("a")
        api.onChunk = { id, _, _ ->
            ReservationContentAnswer.Done(resource = null, result = ReservationResultModel(id, ReservationState.DONE, path = "a", id = "id-a"))
        }

        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(target))

        assertEquals(listOf<Pair<String, ResourceModel?>>("a" to null), completed)
        assertNull(store.get("a"))
    }

    @Test
    fun `a folder that became a file rejects the upload`() = runTest {
        stage("a")
        api.onChunk = { _, _, _ -> ReservationContentAnswer.Refused(409, "conflict", "parent-is-file", "a folder is a file now") }

        sender(backgroundScope)(target)

        assertEquals("parent-is-file", store.get("a")!!.reason)
    }

    @Test
    fun `a file the server has no room for now registers again at a later run, the others go on`() = runTest {
        stage("full")
        stage("fits")
        var full = true
        api.register = { item ->
            if (item.reservationId == "full" && full) {
                ReservationResultModel(item.reservationId, ReservationState.REJECTED, reason = ReservationReason.QUOTA, message = "full")
            } else {
                ReservationResultModel(item.reservationId, ReservationState.REGISTERED, path = item.path, id = "id", received = 0)
            }
        }

        assertEquals(SendStagedFiles.Result.TryAgainLater, sender(backgroundScope)(target))
        assertEquals(listOf("fits"), completed.map { it.first })
        assertEquals(StagedState.Rejected, store.get("full")!!.state)

        full = false
        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(target))
        assertEquals(listOf("fits", "full"), completed.map { it.first })
    }

    @Test
    fun `a file the server refuses for good is rejected and keeps its bytes`() = runTest {
        stage("a")
        api.onChunk = { _, _, _ -> ReservationContentAnswer.Refused(413, "too-large", null, "too large") }

        sender(backgroundScope)(target)

        assertEquals("too-large", store.get("a")!!.reason)
        assertEquals(StagedState.Rejected, store.get("a")!!.state)
    }

    @Test
    fun `a run stops in time, and the next one resumes`() = runTest {
        stage("a")
        api.onChunk = { _, _, _ ->
            now += 30_000
            null
        }

        // a new run starts at once, a retry would wait longer each time
        assertEquals(SendStagedFiles.Result.GoOn, sender(backgroundScope, maxRunMs = 60_000)(target))
        assertEquals(8, store.get("a")!!.received)

        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope, maxRunMs = 60_000)(target))
        assertEquals(listOf(0L, 4L, 8L), api.chunks.map { it.second })
    }

    @Test
    fun `a staged file is never dropped without the server's answer, also when a file appears at its path`() = runTest {
        stage("a")
        // someone else's file appeared at the path meanwhile: the server reserves another name
        api.register = { item ->
            ReservationResultModel(item.reservationId, ReservationState.REGISTERED, path = "a-2", id = "id-a-2", renamed = true, received = 0)
        }
        // and a server that says it has every byte without finishing the file
        api.onChunk = { _, offset, _ -> if (offset == 8L) ReservationContentAnswer.Received(10) else null }

        assertEquals(SendStagedFiles.Result.TryAgainLater, sender(backgroundScope)(target))

        assertTrue(completed.isEmpty())
        val upload = store.get("a")!!
        assertEquals("a-2", upload.finalPath)
        assertEquals(StagedState.Registered, upload.state)
        assertTrue(store.bytesOf(upload).isFile)
    }

    @Test
    fun `a server error for one file does not stall the others, the file waits and goes later`() = runTest {
        stage("bad", createdAt = 1)
        stage("good", createdAt = 2)
        api.chunkFailure = { id, _ -> if (id == "bad") 500 else null }

        assertEquals(SendStagedFiles.Result.TryAgainLater, sender(backgroundScope)(target))
        assertEquals(listOf("good"), completed.map { it.first })
        val bad = store.get("bad")!!
        assertEquals(StagedState.Registered, bad.state)
        assertEquals(1, bad.failures)

        // before its time the next run leaves it alone
        val chunks = api.chunks.size
        api.chunkFailure = null
        assertEquals(SendStagedFiles.Result.TryAgainLater, sender(backgroundScope)(target))
        assertEquals(chunks, api.chunks.size)

        now = bad.retryAt
        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(target))
        assertEquals(listOf("good", "bad"), completed.map { it.first })
    }

    @Test
    fun `a server that is down or busy ends the run and costs no file a failure`() = runTest {
        stage("a", createdAt = 1)
        stage("b", createdAt = 2)
        listOf(502, 503, 504, 408, 429).forEach { status ->
            api.chunkFailure = { _, _ -> status }

            assertEquals(SendStagedFiles.Result.TryAgainLater, sender(backgroundScope)(target))
        }

        assertEquals(setOf("a"), api.chunks.map { it.first }.toSet(), "the run ended at the first file each time")
        assertTrue(store.all.all { it.failures == 0 && it.retryAt == 0L })
    }

    @Test
    fun `a registration the server answers as down sends nothing`() = runTest {
        stage("registered")
        store.update("registered") { it.copy(state = StagedState.Registered) }
        stage("new")
        api.registrationFailure = { 502 }

        assertEquals(SendStagedFiles.Result.TryAgainLater, sender(backgroundScope)(target))

        assertTrue(api.chunks.isEmpty())
        assertEquals(0, store.get("new")!!.failures)
    }

    @Test
    fun `a file the server answers wrongly, or at a wrong offset again and again, waits behind the others`() = runTest {
        stage("full", createdAt = 1)
        stage("wandering", createdAt = 2)
        stage("good", createdAt = 3)
        api.onChunk = { id, _, _ ->
            when (id) {
                "full" -> ReservationContentAnswer.Received(10)
                "wandering" -> ReservationContentAnswer.WrongOffset(4).also { api.received[id] = 8 }
                else -> null
            }
        }

        sender(backgroundScope)(target)

        assertEquals(listOf("good"), completed.map { it.first })
        assertEquals(1, store.get("full")!!.failures)
        assertEquals(1, store.get("wandering")!!.failures)
    }

    @Test
    fun `a registration the server fails with an error still lets the registered files go`() = runTest {
        stage("registered")
        store.update("registered") { it.copy(state = StagedState.Registered) }
        stage("new")
        api.registrationFailure = { 500 }

        assertEquals(SendStagedFiles.Result.TryAgainLater, sender(backgroundScope)(target))

        assertEquals(listOf("registered"), completed.map { it.first })
        assertEquals(StagedState.Staged, store.get("new")!!.state)
    }

    @Test
    fun `without an answer to the registration nothing is sent`() = runTest {
        stage("registered")
        store.update("registered") { it.copy(state = StagedState.Registered) }
        stage("new")
        api.registrationFailure = { 0 }

        assertEquals(SendStagedFiles.Result.TryAgainLater, sender(backgroundScope)(target))

        assertTrue(api.chunks.isEmpty())
    }

    @Test
    fun `a 403 to a chunk of a file registered earlier ends the run and rejects nothing, like one to a registration`() = runTest {
        stage("a")
        stage("b")
        store.update("a") { it.copy(state = StagedState.Registered) }
        store.update("b") { it.copy(state = StagedState.Registered) }
        api.onChunk = { _, _, _ -> ReservationContentAnswer.Refused(403, "forbidden", null, "read only") }

        assertEquals(SendStagedFiles.Result.TryAgainLater, sender(backgroundScope)(target))

        assertEquals(1, api.chunks.size)
        assertTrue(store.all.all { it.state == StagedState.Registered && it.reason == null && it.failures == 0 })
    }

    @Test
    fun `a 403 to a chunk of a file registered in the same run is about the file, the others still go`() = runTest {
        stage("a", createdAt = 1)
        stage("b", createdAt = 2)
        api.onChunk = { id, _, _ -> if (id == "a") ReservationContentAnswer.Refused(403, "forbidden", null, "no") else null }

        sender(backgroundScope)(target)

        assertEquals(1, store.get("a")!!.failures)
        assertEquals(listOf("b"), completed.map { it.first })
    }

    @Test
    fun `a reservation of another account registers again under a new id`() = runTest {
        stage("a")
        store.update("a") { it.copy(state = StagedState.Registered) }
        api.onChunk = { id, _, _ ->
            if (id == "a") ReservationContentAnswer.Refused(403, "forbidden", ReservationReason.FOREIGN_RESERVATION, null) else null
        }

        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(target))

        assertNull(store.get("a"))
        val again = completed.single().first
        assertTrue(again != "a", "a new reservation id")
    }

    @Test
    fun `a file whose bytes changed under the same id during a chunk is not sent on with the old ones`() = runTest {
        stage("a")
        api.onChunk = { id, offset, _ ->
            if (id == "a" && offset == 0L) store.update("a") { it.copy(sha256 = "other") }
            null
        }

        sender(backgroundScope)(target)

        assertEquals(listOf(0L), api.chunks.filter { it.first == "a" }.map { it.second })
        assertTrue(completed.isEmpty())
    }

    @Test
    fun `a file the server has all bytes of but did not finish gets its last byte again`() = runTest {
        stage("a")
        store.update("a") { it.copy(state = StagedState.Registered, received = 10) }
        api.received["a"] = 9

        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(target))

        assertEquals(listOf(9L to 1L), api.chunks.map { it.second to it.third })
        assertEquals("a", completed.single().first)
    }

    @Test
    fun `a done answer about bytes the file no longer has does not drop the new ones`() = runTest {
        stage("a")
        api.onChunk = { id, offset, _ ->
            if (offset == 8L) {
                // staged again with other bytes while the last chunk was on its way
                store.update(id) { it.copy(sha256 = "other").restaged() }
                ReservationContentAnswer.Done(FakeReservationApi().resource(id, 10))
            } else null
        }

        sender(backgroundScope)(target)

        assertTrue(completed.isEmpty())
        assertEquals("other", store.get("a")!!.sha256)
    }

    @Test
    fun `a run out of time without progress tries again later`() = runTest {
        stage("a")
        now = 0
        val sender = sender(backgroundScope, maxRunMs = 0)

        assertEquals(SendStagedFiles.Result.TryAgainLater, sender(target))
    }

    @Test
    fun `another wiki selected meanwhile does not wait for the rest of the file, which stays`() = runTest {
        stage("a")
        api.onChunk = { _, _, _ ->
            selected = false
            null
        }

        assertEquals(SendStagedFiles.Result.GoOn, sender(backgroundScope)(target))

        assertEquals(listOf(0L), api.chunks.map { it.second })
        assertEquals(4, store.get("a")!!.received)

        selected = true
        api.onChunk = { _, _, _ -> null }
        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(target))
        assertEquals(listOf(0L, 4L, 8L), api.chunks.map { it.second })
    }

    @Test
    fun `the files of another account are not sent`() = runTest {
        stage("a")

        assertEquals(SendStagedFiles.Result.Finished, sender(backgroundScope)(UploadTarget(UploadOwner("wiki:443", "bob"), store, api, completion)))

        assertTrue(api.registrations.isEmpty())
        assertTrue(api.chunks.isEmpty())
    }
}
