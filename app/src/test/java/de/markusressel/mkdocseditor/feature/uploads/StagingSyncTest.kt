package de.markusressel.mkdocseditor.feature.uploads

import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.CurrentOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.OwnStagedFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.StagingListener
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadTarget
import de.markusressel.mkdocseditor.feature.uploads.domain.stagingGate
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** how document sessions and the screens reach the staged files: the gate, the page listener, the own files */
@OptIn(ExperimentalCoroutinesApi::class)
class StagingSyncTest {

    private val anna = UploadOwner("wiki:443", "anna")
    private val store = FakeStagedUploadStore()
    private val api = FakeReservationApi()
    private val target = UploadTarget(anna, store, api, { _, _, _ -> true })

    @AfterEach
    fun cleanUp() {
        store.close()
    }

    private fun stage(id: String, owner: UploadOwner = anna, state: StagedState = StagedState.Staged): StagedUpload = store.add(
        StagedUpload(
            reservationId = id, owner = owner, path = "$id.png", sha256 = "", size = 0, mimeType = "image/png", state = state,
            documents = listOf(LinkingPage("page", "actor-1", "index.md", "$id.png")),
        ),
        content = id.toByteArray(),
    )

    private fun TestScope.registrations() = PendingRegistrations(
        { target }, backgroundScope, device = { null }, io = UnconfinedTestDispatcher(testScheduler),
    )

    @Test
    fun `the gate registers the staged files of a signed in owner before the page connects`() = runTest {
        stage("a")

        stagingGate({ CurrentOwner(anna, maySend = true) }, registrations()).awaitOpen()

        assertEquals(listOf("a"), api.registrations.single().map { it.reservationId })
        assertEquals(StagedState.Registered, store.get("a")!!.state)
    }

    @Test
    fun `signed out as another account, the gate opens without a registration`() = runTest {
        stage("a")

        stagingGate({ CurrentOwner(anna, maySend = false) }, registrations()).awaitOpen()

        assertTrue(api.registrations.isEmpty())
    }

    private fun TestScope.listener(
        onNewLineage: (CopyLineage, String?) -> Boolean = { lineage, _ -> store.onLineageChanged(anna, "page", lineage) },
        onRestaged: () -> Unit = {},
    ): StagingListener {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        return StagingListener(
            listener = object : AutomergeDocumentSyncManager.Listener {},
            documentId = "page",
            onNewLineage = onNewLineage,
            onNewActor = { lineage -> store.onActorAdded(anna, "page", lineage.actorId) },
            onRestaged = onRestaged,
            scope = CoroutineScope(backgroundScope.coroutineContext + dispatcher),
            io = dispatcher,
        )
    }

    @Test
    fun `a new lineage of the page registers the owner's files again, then the gate waits for them`() = runTest {
        stage("mine", state = StagedState.Registered)
        stage("theirs", owner = UploadOwner("other:443", "anna"), state = StagedState.Registered)
        var restaged = 0

        listener { restaged++ }.onLineageChanged(CopyLineage("actor-2", "e2"))

        assertEquals(StagedState.Staged, store.get("mine")!!.state)
        assertEquals("actor-2", store.get("mine")!!.documents.single().actorId)
        assertEquals(StagedState.Registered, store.get("theirs")!!.state)
        assertEquals(1, restaged)
    }

    @Test
    fun `a new actor of the page registers the owner's files with both, and only once`() = runTest {
        stage("mine", state = StagedState.Registered)
        stage("rejected", state = StagedState.Rejected)
        val before = store.get("mine")!!.documents.single()
        var restaged = 0
        val listener = listener { restaged++ }

        listener.onActorAdded(CopyLineage("actor-2", "e1", keepsHistory = true))
        assertEquals(StagedState.Staged, store.get("mine")!!.state)
        assertEquals(listOf(before, before.copy(actorId = "actor-2")), store.get("mine")!!.documents)
        assertEquals(StagedState.Rejected, store.get("rejected")!!.state)
        assertEquals(2, store.get("rejected")!!.documents.size)
        assertEquals(1, restaged)

        store.update("mine") { it.copy(state = StagedState.Registered) }
        listener.onActorAdded(CopyLineage("actor-2", "e1", keepsHistory = true))
        assertEquals(StagedState.Registered, store.get("mine")!!.state, "known already")

        // the server had other changes of the same actor: the text of the first actor is still in the page
        listener.onLineageChanged(CopyLineage("actor-3", "e1", keepsHistory = true))
        assertEquals(listOf(before.actorId, "actor-2", "actor-3"), store.get("mine")!!.documents.map { it.actorId })
        listener.onLineageChanged(CopyLineage("actor-4", "e2"))
        assertEquals(setOf("actor-4"), store.get("mine")!!.documents.map { it.actorId }.toSet())
    }

    @Test
    fun `the text that came with a new lineage goes along, once`() = runTest {
        val seen = mutableListOf<Pair<String, String?>>()
        val listener = listener(onNewLineage = { lineage, text -> seen += lineage.actorId to text; false })

        listener.onTextReplaced("rebased")
        listener.onLineageChanged(CopyLineage("actor-2", "e2"))
        listener.onLineageChanged(CopyLineage("actor-2", "e3"))

        assertEquals(listOf<Pair<String, String?>>("actor-2" to "rebased", "actor-2" to null), seen)
    }

    @Test
    fun `the own files are those of the server and account, a retry registers anew and a discard drops the bytes`() = runTest {
        stage("rejected", state = StagedState.Rejected)
        store.update("rejected") { it.copy(reason = "too-large", failures = 3, retryAt = 99) }
        stage("bobs", owner = UploadOwner("wiki:443", "bob"))
        var restaged = 0
        val files = OwnStagedFiles(store, { anna }, { restaged++ }, { target })

        assertEquals(listOf("rejected"), files.files.first().map { it.reservationId })

        files.retry("rejected")
        val retried = store.get("rejected")!!
        assertEquals(StagedState.Staged, retried.state)
        assertNull(retried.reason)
        assertEquals(0, retried.failures)
        assertEquals(1, restaged)

        assertTrue(api.cancelled.isEmpty(), "the same reservation registers again")

        files.discard("rejected")
        assertNull(store.get("rejected"))
        assertEquals(1, store.directory.listFiles().orEmpty().size, "only bob's bytes are left")
        assertEquals(listOf("rejected"), api.cancelled, "the server no longer counts it")
    }

    @Test
    fun `try now makes a file due after an error, without registering it anew`() = runTest {
        stage("waiting", state = StagedState.Registered)
        store.update("waiting") { it.copy(failures = 2, retryAt = Long.MAX_VALUE, received = 4) }
        var restaged = 0

        OwnStagedFiles(store, { anna }, { restaged++ }, { target }).tryNow("waiting")

        val due = store.get("waiting")!!
        assertEquals(StagedState.Registered, due.state)
        assertEquals(0, due.failures)
        assertTrue(due.isDue(0))
        assertEquals(4, due.received)
        assertEquals(1, restaged)
    }

    @Test
    fun `a discard offline drops the file all the same`() = runTest {
        stage("rejected", state = StagedState.Rejected)
        api.cancelUnreachable = true

        OwnStagedFiles(store, { anna }, { }, { target }).discard("rejected")

        assertNull(store.get("rejected"))
    }

    @Test
    fun `a file rejected for its reservation id tries again under a new one, an own old one is given up`() = runTest {
        stage("changed", state = StagedState.Rejected)
        store.update("changed") { it.copy(reason = "changed", finalPath = "old.png", received = 4) }
        stage("foreign", state = StagedState.Rejected)
        store.update("foreign") { it.copy(reason = "foreign-reservation") }
        var ids = 0
        val files = OwnStagedFiles(store, { anna }, { }, { target }, newReservationId = { "new-${ids++}" })

        files.retry("changed")
        files.retry("foreign")

        assertNull(store.get("changed"))
        assertNull(store.get("foreign"))
        val renewed = store.get("new-0")!!
        assertEquals(StagedState.Staged, renewed.state)
        assertNull(renewed.finalPath)
        assertEquals(0, renewed.received)
        assertEquals(StagedState.Staged, store.get("new-1")!!.state)
        assertEquals(listOf("changed"), api.cancelled, "a reservation of another account is not ours to cancel")
    }
}
