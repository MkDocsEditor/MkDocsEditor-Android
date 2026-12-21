package de.markusressel.mkdocseditor.feature.uploads

import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.RegistrationOutcome
import de.markusressel.mkdocsrestclient.reservation.ReservationResultModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PendingRegistrationsTest {

    private val owner = UploadOwner("wiki:443", "anna")
    private val store = FakeStagedUploadStore()
    private val api = FakeReservationApi()
    private val completed = mutableListOf<Pair<StagedUpload, ResourceModel?>>()

    @AfterEach
    fun cleanUp() {
        store.close()
    }

    private fun gate(scope: CoroutineScope) = PendingRegistrations(
        store = store,
        api = api,
        completion = { upload, resource ->
            completed += upload to resource
            store.remove(upload.reservationId)
        },
        scope = scope,
        device = { "Pixel 8" },
    )

    private fun stage(id: String, owner: UploadOwner = this.owner, path: String = "bilder/$id.jpg"): StagedUpload =
        store.add(
            StagedUpload(
                reservationId = id, owner = owner, path = path, sha256 = "", size = 0, mimeType = "image/jpeg",
                documents = listOf(LinkingPage("page", "e1", "actor-1", "garten/beete.md", "../$path")),
                createdAt = id.hashCode().toLong(),
            ),
            content = id.toByteArray(),
        )

    @Test
    fun `with nothing staged the gate opens at once, without a request`() = runTest {
        gate(backgroundScope).awaitRegistered(owner)
        assertTrue(api.registrations.isEmpty())
    }

    @Test
    fun `staged files are registered first, and keep the final path and id`() = runTest {
        stage("a")
        api.register = { item ->
            ReservationResultModel(item.reservationId, ReservationState.REGISTERED, path = "bilder/a-2.jpg", id = "4471", renamed = true, received = 1)
        }

        gate(backgroundScope).awaitRegistered(owner)

        val item = api.registrations.single().single()
        assertEquals("actor-1", item.documents?.single()?.actorId)
        val registered = store.get("a")!!
        assertEquals(StagedState.Registered, registered.state)
        assertEquals("bilder/a-2.jpg", registered.finalPath)
        assertEquals("4471", registered.finalId)
        assertEquals(1, registered.received)
    }

    @Test
    fun `whoever comes first registers, the others wait for the same answer`() = runTest {
        stage("a")
        val answer = CompletableDeferred<Unit>()
        api.register = { item ->
            answer.await()
            ReservationResultModel(item.reservationId, ReservationState.REGISTERED, path = item.path, id = "1")
        }
        val gate = gate(backgroundScope)

        val waiting = List(3) { async { gate.awaitRegistered(owner) } }
        advanceUntilIdle()
        answer.complete(Unit)
        waiting.awaitAll()

        assertEquals(1, api.registrations.size)
    }

    @Test
    fun `only the files of the owner are registered`() = runTest {
        stage("mine")
        stage("theirs", owner = UploadOwner("wiki:443", "bob"))

        gate(backgroundScope).awaitRegistered(owner)

        assertEquals(listOf("mine"), api.registrations.single().map { it.reservationId })
        assertEquals(StagedState.Staged, store.get("theirs")!!.state)
    }

    @Test
    fun `a file the server has already is done and dropped`() = runTest {
        stage("a")
        api.register = { item -> ReservationResultModel(item.reservationId, ReservationState.DONE, path = item.path, id = "1", resource = api.resource("a", 1)) }

        gate(backgroundScope).awaitRegistered(owner)

        assertEquals("a", completed.single().first.reservationId)
        assertNull(store.get("a"))
    }

    @Test
    fun `a rejected file keeps the reason, one rejected with its page registers again with it`() = runTest {
        stage("big")
        stage("orphan")
        api.register = { item ->
            val reason = if (item.reservationId == "big") "too-large" else "page-rejected"
            ReservationResultModel(item.reservationId, ReservationState.REJECTED, reason = reason, message = "no")
        }

        gate(backgroundScope).awaitRegistered(owner)

        assertEquals(StagedState.Rejected, store.get("big")!!.state)
        assertEquals("too-large", store.get("big")!!.reason)
        assertEquals(StagedState.Staged, store.get("orphan")!!.state)
    }

    @Test
    fun `without an answer the gate opens after 10 seconds, and stays open until a reset`() = runTest {
        stage("a")
        val never = CompletableDeferred<Unit>()
        api.register = { never.await(); error("unreachable") }
        val gate = gate(backgroundScope)

        gate.awaitRegistered(owner)
        assertEquals(PendingRegistrations.GATE_TIMEOUT_MS, currentTime)

        // later connects do not wait again for a server that does not answer
        gate.awaitRegistered(owner)
        assertEquals(PendingRegistrations.GATE_TIMEOUT_MS, currentTime)

        // a network change: the gate waits again (and joins the registration that still runs)
        gate.reset()
        gate.awaitRegistered(owner)
        assertEquals(2 * PendingRegistrations.GATE_TIMEOUT_MS, currentTime)
        assertEquals(1, api.registrations.size)
    }

    @Test
    fun `after an error the gate stays open until a registration works`() = runTest {
        stage("a")
        api.registrationFailure = { 0 }
        val gate = gate(backgroundScope)

        gate.awaitRegistered(owner)
        gate.awaitRegistered(owner)
        assertEquals(1, api.registrations.size)

        api.registrationFailure = null
        assertEquals(RegistrationOutcome.Registered, gate.registerNow(owner))
        stage("b")
        gate.awaitRegistered(owner)
        assertEquals(3, api.registrations.size)
        assertEquals(StagedState.Registered, store.get("b")!!.state)
    }

    @Test
    fun `a change during the registration keeps the file staged for the next one`() = runTest {
        stage("a")
        api.register = { item ->
            // the page got a new actor while the request was on its way
            store.onLineageChanged("page", CopyLineage("actor-2", "e2"))
            ReservationResultModel(item.reservationId, ReservationState.REGISTERED, path = item.path, id = "1")
        }

        gate(backgroundScope).awaitRegistered(owner)

        val upload = store.get("a")!!
        assertEquals(StagedState.Staged, upload.state)
        assertEquals("1", upload.finalId)
        assertEquals("actor-2", upload.documents.single().actorId)
    }

    @Test
    fun `a new actor of a page stages its files again, a rejected one only takes the actor`() = runTest {
        stage("a")
        stage("b")
        gate(backgroundScope).awaitRegistered(owner)
        store.update("b") { it.copy(state = StagedState.Rejected, reason = "too-large") }

        assertTrue(store.onLineageChanged("page", CopyLineage("actor-2", "e2")))

        assertEquals(StagedState.Staged, store.get("a")!!.state)
        assertEquals(StagedState.Rejected, store.get("b")!!.state)
        assertEquals("actor-2", store.get("b")!!.documents.single().actorId)
    }

    @Test
    fun `a file rejected for a conflict does not keep the others from the server`() = runTest {
        stage("good")
        stage("foreign")
        stage("changed")
        api.register = { item ->
            when (item.reservationId) {
                "good" -> ReservationResultModel(item.reservationId, ReservationState.REGISTERED, path = item.path, id = "id", received = 0)
                else -> ReservationResultModel(item.reservationId, ReservationState.REJECTED, reason = item.reservationId.let {
                    if (it == "foreign") "foreign-reservation" else "changed"
                }, message = "no")
            }
        }

        gate(backgroundScope).awaitRegistered(owner)

        assertEquals(1, api.registrations.size, "one call for all files")
        assertEquals(StagedState.Registered, store.get("good")!!.state)
        assertEquals("foreign-reservation", store.get("foreign")!!.reason)
        assertEquals("changed", store.get("changed")!!.reason)
        assertTrue(listOf("foreign", "changed").all { store.get(it)!!.state == StagedState.Rejected })
    }

    @Test
    fun `a malformed file refuses the whole call, then only itself`() = runTest {
        stage("good")
        stage("bad")
        api.registrationFailure = { items -> if (items.any { it.reservationId == "bad" }) 400 else null }

        gate(backgroundScope).awaitRegistered(owner)

        assertEquals(StagedState.Registered, store.get("good")!!.state)
        assertEquals(StagedState.Rejected, store.get("bad")!!.state)
        assertEquals(PendingRegistrations.REASON_REFUSED, store.get("bad")!!.reason)
    }

    @Test
    fun `a conflict of the whole call rejects nothing, the files register at the next try`() = runTest {
        stage("a")
        api.registrationFailure = { 409 }

        assertIs<RegistrationOutcome.Failed>(gate(backgroundScope).registerNow(owner))

        assertEquals(1, api.registrations.size)
        assertEquals(StagedState.Staged, store.get("a")!!.state)
    }

    @Test
    fun `a refused session is signed out`() = runTest {
        stage("a")
        api.registrationFailure = { 401 }

        assertIs<RegistrationOutcome.SignedOut>(gate(backgroundScope).registerNow(owner))
        assertEquals(StagedState.Staged, store.get("a")!!.state)
    }

    @Test
    fun `at most 100 files go into one registration`() = runTest {
        repeat(150) { stage("f$it") }

        gate(backgroundScope).registerNow(owner)

        assertEquals(listOf(100, 50), api.registrations.map { it.size })
        assertTrue(store.all.all { it.state == StagedState.Registered })
    }
}
