package de.markusressel.mkdocseditor.feature.uploads

import android.net.Uri
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.OtherAccountFiles
import de.markusressel.mkdocseditor.feature.uploads.ui.FileExporter
import de.markusressel.mkdocseditor.feature.uploads.ui.UploadsViewModel
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteState
import kotlin.test.assertEquals

/** Robolectric for the [Uri] of the save dialog */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class UploadsViewModelTest {

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private val owner = UploadOwner("wiki:443", "anna")

    private fun upload(id: String, createdAt: Long, state: StagedState = StagedState.Staged, reason: String? = null) = StagedUpload(
        reservationId = id, owner = owner, path = "garten/$id.jpg", sha256 = id, size = 1, mimeType = "image/jpeg",
        state = state, reason = reason, createdAt = createdAt,
    )

    private class RecordingActions : UploadsViewModel.Actions {
        val calls = mutableListOf<String>()
        override suspend fun retry(reservationId: String) { calls += "retry $reservationId" }
        override suspend fun tryNow(reservationId: String) { calls += "now $reservationId" }
        override suspend fun discard(reservationId: String) { calls += "discard $reservationId" }
        override suspend fun discardOtherAccount(files: OtherAccountFiles) { calls += "discard all of ${files.account}" }
        override suspend fun deleteAnyway(delete: QueuedDelete) { calls += "delete anyway ${delete.id}" }
        override suspend fun keep(delete: QueuedDelete) { calls += "keep ${delete.id}" }
    }

    private fun viewModel(
        files: List<StagedUpload>,
        actions: UploadsViewModel.Actions = RecordingActions(),
        exporter: FileExporter = FileExporter { _, _ -> },
        deletes: List<QueuedDelete> = emptyList(),
    ) = UploadsViewModel(MutableStateFlow(files), MutableStateFlow(emptyList()), MutableStateFlow(deletes), actions, { File(it.sha256) }, exporter)

    private fun queuedDelete(id: Long, createdAt: Long, state: QueuedDeleteState = QueuedDeleteState.Queued) = QueuedDelete(
        id = id, owner = owner, resourceId = "r$id", path = "garten/$id.jpg", name = "$id.jpg", sha256 = null,
        modtime = java.util.Date(1), filesize = 1, seenPages = null, state = state, createdAt = createdAt,
    )

    @Test
    fun `deletes kept on the server come first, and the buttons reach the actions`() = runTest {
        val actions = RecordingActions()
        val viewModel = viewModel(
            emptyList(), actions = actions,
            deletes = listOf(queuedDelete(1, createdAt = 1), queuedDelete(2, createdAt = 2, state = QueuedDeleteState.Changed)),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.deletes.collect {} }

        assertEquals(listOf(2L, 1L), viewModel.deletes.value.map { it.id })

        viewModel.deleteAnyway(viewModel.deletes.value.first())
        viewModel.keep(viewModel.deletes.value.last())
        assertEquals(listOf("delete anyway 2", "keep 1"), actions.calls)
    }

    @Test
    fun `files that need a decision come first, each group the oldest first`() = runTest {
        val viewModel = viewModel(
            listOf(
                upload("new", createdAt = 3),
                upload("rejected", createdAt = 2, state = StagedState.Rejected, reason = ReservationReason.TOO_LARGE),
                upload("old", createdAt = 1),
                // put off by the server for now: it does not need the user
                upload("busy", createdAt = 0, state = StagedState.Rejected, reason = ReservationReason.QUOTA),
            )
        )

        val shown = viewModel.uploads.filterNotNull().first()

        assertEquals(listOf("rejected", "busy", "old", "new"), shown.map { it.reservationId })
    }

    @Test
    fun `the buttons act on the file they belong to`() = runTest {
        val actions = RecordingActions()
        val viewModel = viewModel(listOf(upload("a", 0)), actions)

        viewModel.retry("a")
        viewModel.tryNow("a")
        viewModel.discard("a")
        viewModel.discardOtherAccount(OtherAccountFiles(1, "wiki:443", "ben", count = 2, waiting = 2))

        assertEquals(listOf("retry a", "now a", "discard a", "discard all of ben"), actions.calls)
    }

    @Test
    fun `saving elsewhere copies the staged bytes and says whether that worked`() = runTest {
        val copied = mutableListOf<String>()
        var fail = false
        val viewModel = viewModel(
            listOf(upload("a", 0)),
            exporter = { source, _ -> if (fail) throw IOException("full") else copied += source.name },
        )
        val messages = mutableListOf<Int>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uploads.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.messages.collect { messages += it } }
        val target = Uri.parse("content://downloads/a.jpg")

        viewModel.saveElsewhere("a", target)
        fail = true
        viewModel.saveElsewhere("a", target)

        assertEquals(listOf("a"), copied)
        assertEquals(listOf(R.string.uploads_saved, R.string.uploads_save_failed), messages)
    }
}
