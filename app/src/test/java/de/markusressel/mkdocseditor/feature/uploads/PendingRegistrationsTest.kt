package de.markusressel.mkdocseditor.feature.uploads

import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import de.markusressel.mkdocsrestclient.reservation.KeptBothModel
import de.markusressel.mkdocsrestclient.history.HistoryAuthorModel
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceTarget
import de.markusressel.mkdocseditor.feature.uploads.data.KeptVersion
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.RegistrationOutcome
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadTarget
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

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStdlibApi::class)
class PendingRegistrationsTest {

    private val owner = UploadOwner("wiki:443", "anna")
    private val store = FakeStagedUploadStore()
    private val api = FakeReservationApi()
    private val completed = mutableListOf<Pair<StagedUpload, ResourceModel?>>()

    @AfterEach
    fun cleanUp() {
        store.close()
    }

    private fun targetOf(owner: UploadOwner) = UploadTarget(owner, store, api, completion = { upload, resource, _ ->
        completed += upload to resource
        store.remove(upload.reservationId)
        true
    })

    private fun gate(scope: CoroutineScope) = PendingRegistrations(
        targetOf = ::targetOf,
        scope = scope,
        device = { "Pixel 8" },
        io = scope.coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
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
    fun `a malformed file is rejected with the field the server names`() = runTest {
        stage("a")
        api.register = { item ->
            ReservationResultModel(item.reservationId, ReservationState.REJECTED, reason = "invalid", message = "bad", field = "size")
        }

        gate(backgroundScope).awaitRegistered(owner)

        assertEquals(StagedState.Rejected, store.get("a")!!.state)
        assertEquals("invalid", store.get("a")!!.reason)
        assertEquals("size", store.get("a")!!.message)
    }

    @Test
    fun `a malformed file without a field keeps no message, the server's text is only logged`() = runTest {
        stage("a")
        api.register = { item -> ReservationResultModel(item.reservationId, ReservationState.REJECTED, reason = "invalid", message = "bad") }

        gate(backgroundScope).awaitRegistered(owner)

        assertEquals("invalid", store.get("a")!!.reason)
        assertNull(store.get("a")!!.message)
    }

    @Test
    fun `the results of a mixed call apply by their order, also one that does not name its file`() = runTest {
        stage("ok")
        stage("bad")
        stage("big")
        api.register = { item ->
            when (item.reservationId) {
                // the server could not read the id of a malformed item
                "bad" -> ReservationResultModel("", ReservationState.REJECTED, reason = "invalid", field = "reservationId")
                "big" -> ReservationResultModel(item.reservationId, ReservationState.REJECTED, reason = "too-large")
                else -> ReservationResultModel(item.reservationId, ReservationState.REGISTERED, path = item.path, id = "id", received = 0)
            }
        }

        gate(backgroundScope).awaitRegistered(owner)

        assertEquals(StagedState.Registered, store.get("ok")!!.state)
        assertEquals(StagedState.Rejected, store.get("bad")!!.state)
        assertEquals("invalid", store.get("bad")!!.reason)
        assertEquals("reservationId", store.get("bad")!!.message)
        assertEquals("too-large", store.get("big")!!.reason)
        assertEquals(1, api.registrations.size, "one call")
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
        assertEquals(RegistrationOutcome.Registered, gate.registerNow(targetOf(owner)))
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
            store.onLineageChanged(owner, "page", CopyLineage("actor-2", "e2"))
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

        assertTrue(store.onLineageChanged(owner, "page", CopyLineage("actor-2", "e2")))

        assertEquals(StagedState.Staged, store.get("a")!!.state)
        assertEquals(StagedState.Rejected, store.get("b")!!.state)
        assertEquals("actor-2", store.get("b")!!.documents.single().actorId)
    }

    @Test
    fun `a file rejected because its page was not found registers again with the page's new lineage`() = runTest {
        stage("a")
        store.update("a") { it.copy(state = StagedState.Rejected, reason = "page-deleted", failures = 2, retryAt = 99) }

        assertTrue(store.onLineageChanged(owner, "page", CopyLineage("actor-2", "e2")))

        val upload = store.get("a")!!
        assertEquals(StagedState.Staged, upload.state)
        assertNull(upload.reason)
        assertEquals(0, upload.failures)
        assertEquals(LinkingPage("page", "e2", "actor-2", "garten/beete.md", "../bilder/a.jpg"), upload.documents.single())
    }

    @Test
    fun `the same page id on another server or of another account leaves those files alone`() = runTest {
        stage("mine")
        stage("other-server", owner = UploadOwner("other:443", "anna"))
        stage("other-account", owner = UploadOwner("wiki:443", "bob"))

        store.onLineageChanged(owner, "page", CopyLineage("actor-2", "e2"))
        store.onDocumentRenamed(owner, "page", "moved")

        assertEquals("moved", store.get("mine")!!.documents.single().id)
        listOf("other-server", "other-account").forEach { id ->
            assertEquals(LinkingPage("page", "e1", "actor-1", "garten/beete.md", "../bilder/$id.jpg"), store.get(id)!!.documents.single())
            assertEquals(StagedState.Staged, store.get(id)!!.state)
            assertEquals(0, store.get(id)!!.revision)
        }
    }

    @Test
    fun `a file without a result waits like after an error, and the gate does not wait for it meanwhile`() = runTest {
        stage("a")
        stage("lost")
        var now = 1_000L
        api.dropResults = setOf("lost")
        val gate = PendingRegistrations({ UploadTarget(it, store, api, { _, _, _ -> true }) }, backgroundScope, device = { null }, clock = { now }, io = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!)

        gate.awaitRegistered(owner)

        val lost = store.get("lost")!!
        assertEquals(StagedState.Staged, lost.state)
        assertEquals(1, lost.failures)
        assertEquals(1_000L + StagedUpload.FIRST_RETRY_DELAY_MS, lost.retryAt)
        gate.awaitRegistered(owner)
        assertEquals(1, api.registrations.size, "no request before its time")

        now = lost.retryAt
        api.dropResults = emptySet()
        gate.awaitRegistered(owner)
        assertEquals(listOf("lost"), api.registrations.last().map { it.reservationId })
        assertEquals(StagedState.Registered, store.get("lost")!!.state)
        assertEquals(0, store.get("lost")!!.failures)
    }

    @Test
    fun `a done answer about bytes the file no longer has does not drop it`() = runTest {
        stage("a")
        api.register = { item ->
            // staged again with other bytes while the request was on its way
            store.update(item.reservationId) { it.copy(sha256 = "other", revision = it.revision + 1) }
            ReservationResultModel(item.reservationId, ReservationState.DONE, path = item.path, id = "1")
        }

        gate(backgroundScope).awaitRegistered(owner)

        assertTrue(completed.isEmpty())
        assertEquals("other", store.get("a")!!.sha256)
    }

    @Test
    fun `a server that is down, or no answer, fails the registration without charging a file`() = runTest {
        stage("a")
        listOf(0, 502, 503, 504, 408, 429).forEach { status ->
            api.registrationFailure = { status }
            assertEquals(false, assertIs<RegistrationOutcome.Failed>(gate(backgroundScope).registerNow(targetOf(owner))).answered)
        }
        assertEquals(0, store.get("a")!!.failures)
    }

    @Test
    fun `a server error for a batch halves it until the file that causes it waits alone`() = runTest {
        listOf("a", "b", "bad", "c").forEach { stage(it) }
        api.registrationFailure = { items -> if (items.any { it.reservationId == "bad" }) 500 else null }

        assertIs<RegistrationOutcome.Registered>(gate(backgroundScope).registerNow(targetOf(owner)))

        assertTrue(listOf("a", "b", "c").all { store.get(it)!!.state == StagedState.Registered })
        val bad = store.get("bad")!!
        assertEquals(StagedState.Staged, bad.state)
        assertEquals(1, bad.failures)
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

        assertIs<RegistrationOutcome.Failed>(gate(backgroundScope).registerNow(targetOf(owner)))

        assertEquals(1, api.registrations.size)
        assertEquals(StagedState.Staged, store.get("a")!!.state)
    }

    @Test
    fun `a refused session is signed out`() = runTest {
        stage("a")
        api.registrationFailure = { 401 }

        assertIs<RegistrationOutcome.SignedOut>(gate(backgroundScope).registerNow(targetOf(owner)))
        assertEquals(StagedState.Staged, store.get("a")!!.state)
    }

    @Test
    fun `at most 100 files go into one registration`() = runTest {
        repeat(150) { stage("f$it") }

        gate(backgroundScope).registerNow(targetOf(owner))

        assertEquals(listOf(100, 50), api.registrations.map { it.size })
        assertTrue(store.all.all { it.state == StagedState.Registered })
    }

    @Test
    fun `a replace names the version it replaces, and learns that both versions are kept`() = runTest {
        stage("a")
        store.update("a") { it.copy(replace = ReplaceTarget("r1", "base"), documents = emptyList()) }
        val kept = KeptBothModel("r1", "bilder/a.jpg", "theirs", 5, java.util.Date(6), HistoryAuthorModel(name = "bob", email = "", displayName = "Bob"))
        api.register = { item ->
            ReservationResultModel(item.reservationId, ReservationState.REGISTERED, path = "bilder/a-2.jpg", id = "2", keptBoth = kept)
        }

        gate(backgroundScope).awaitRegistered(owner)

        val item = api.registrations.single().single()
        assertEquals("replace", item.mode)
        assertEquals("base", item.base?.sha256)
        assertEquals("bilder/a.jpg", item.path)
        val upload = store.get("a")!!
        assertEquals(KeptVersion("r1", "bilder/a.jpg", "theirs", 5, 6, "Bob"), upload.keptBoth)
        assertEquals(false, upload.replacesInPlace)
    }

    @Test
    fun `a file the server could not store for now registers again later on its own`() = runTest {
        stage("a")
        api.register = { ReservationResultModel(it.reservationId, ReservationState.REJECTED, reason = ReservationReason.INTERNAL) }

        gate(backgroundScope).awaitRegistered(owner)

        val upload = store.get("a")!!
        assertEquals(StagedState.Staged, upload.state)
        assertEquals(1, upload.failures)
        assertEquals(false, upload.needsUser)
    }
}
