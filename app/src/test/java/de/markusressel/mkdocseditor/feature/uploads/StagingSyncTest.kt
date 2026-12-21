package de.markusressel.mkdocseditor.feature.uploads

import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.CurrentOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.OwnStagedFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.StagingListener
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

    @AfterEach
    fun cleanUp() {
        store.close()
    }

    private fun stage(id: String, owner: UploadOwner = anna, state: StagedState = StagedState.Staged): StagedUpload = store.add(
        StagedUpload(
            reservationId = id, owner = owner, path = "$id.png", sha256 = "", size = 0, mimeType = "image/png", state = state,
            documents = listOf(LinkingPage("page", "e1", "actor-1", "index.md", "$id.png")),
        ),
        content = id.toByteArray(),
    )

    private fun TestScope.registrations() = PendingRegistrations(
        store, api, { _, _ -> }, backgroundScope, device = { null }, io = UnconfinedTestDispatcher(testScheduler),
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

    private fun TestScope.listener(onRestaged: () -> Unit = {}): StagingListener {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        return StagingListener(
            listener = object : AutomergeDocumentSyncManager.Listener {},
            documentId = "page",
            owner = { anna },
            store = store,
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
    fun `a move of the page follows to its new id, and a new lineage after it finds the files`() = runTest {
        stage("mine")
        stage("theirs", owner = UploadOwner("wiki:443", "bob"))
        val listener = listener()

        listener.onDocumentRenamed("page", "moved")
        listener.onLineageChanged(CopyLineage("actor-2", "e2"))

        assertEquals(LinkingPage("moved", "e2", "actor-2", "index.md", "mine.png"), store.get("mine")!!.documents.single())
        assertEquals("page", store.get("theirs")!!.documents.single().id)
    }

    @Test
    fun `the own files are those of the server and account, a retry registers anew and a discard drops the bytes`() = runTest {
        stage("rejected", state = StagedState.Rejected)
        store.update("rejected") { it.copy(reason = "too-large", failures = 3, retryAt = 99) }
        stage("bobs", owner = UploadOwner("wiki:443", "bob"))
        var restaged = 0
        val files = OwnStagedFiles(store, { anna }, { restaged++ })

        assertEquals(listOf("rejected"), files.files.first().map { it.reservationId })

        files.retry("rejected")
        val retried = store.get("rejected")!!
        assertEquals(StagedState.Staged, retried.state)
        assertNull(retried.reason)
        assertEquals(0, retried.failures)
        assertEquals(1, restaged)

        files.discard("rejected")
        assertNull(store.get("rejected"))
        assertEquals(1, store.directory.listFiles().orEmpty().size, "only bob's bytes are left")
    }
}
