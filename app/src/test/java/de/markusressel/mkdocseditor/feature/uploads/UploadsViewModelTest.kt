package de.markusressel.mkdocseditor.feature.uploads

import android.net.Uri
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingSource
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNotice
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNoticeKind
import de.markusressel.mkdocseditor.feature.uploads.data.ServerVersion
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.NoticeDetails
import de.markusressel.mkdocseditor.feature.uploads.domain.OtherAccountFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.VersionDetails
import de.markusressel.mkdocseditor.feature.uploads.ui.FileExporter
import de.markusressel.mkdocseditor.feature.uploads.ui.UploadsViewModel
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import kotlinx.coroutines.CompletableDeferred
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
import de.markusressel.mkdocseditor.feature.uploads.data.PageKind
import de.markusressel.mkdocseditor.feature.uploads.data.PageState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.domain.DiscardOutcome
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadsBadge
import de.markusressel.mkdocseditor.feature.uploads.domain.uploadsBadgeOf
import de.markusressel.mkdocseditor.feature.uploads.ui.compose.LocalPageAction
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
        var useMineFails: Int? = null
        override suspend fun useMine(notice: ReplaceNotice, confirmedPages: List<String>): Int? {
            calls += "use ${notice.id} $confirmedPages"
            return useMineFails
        }
        override suspend fun discardMine(notice: ReplaceNotice, confirmedPages: List<String>): Int? {
            calls += "discard ${notice.id} $confirmedPages"
            return R.string.replace_notice_newer
        }
        override suspend fun deleteAgain(notice: ReplaceNotice): Int? {
            calls += "delete again ${notice.id}"
            return null
        }
        override suspend fun dismissNotice(notice: ReplaceNotice) { calls += "dismiss ${notice.id}" }
    }

    private fun viewModel(
        files: List<StagedUpload>,
        actions: UploadsViewModel.Actions = RecordingActions(),
        exporter: FileExporter = FileExporter { _, _ -> },
        deletes: List<QueuedDelete> = emptyList(),
        notices: List<ReplaceNotice> = emptyList(),
        details: suspend (ReplaceNotice) -> NoticeDetails = { NoticeDetails() },
    ) = UploadsViewModel(MutableStateFlow(files), MutableStateFlow(emptyList()), MutableStateFlow(deletes), MutableStateFlow(notices), details, actions, { File(it.sha256) }, exporter)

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

    @Test
    fun `a notice shows at once, its pages follow and count as confirmed`() = runTest {
        val mine = ServerVersion("m", "garten/beet-2.jpg", "a", 1, 1)
        val notice = ReplaceNotice(7, owner, ReplaceNoticeKind.KeptBoth, "garten/beet.jpg", mine, other = mine.copy(id = "o", path = "garten/beet.jpg"))
        val loaded = CompletableDeferred<NoticeDetails>()
        val actions = RecordingActions()
        val viewModel = viewModel(emptyList(), actions, notices = listOf(notice), details = { loaded.await() })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.notices.collect {} }
        val messages = mutableListOf<Int>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.messages.collect { messages += it } }

        assertEquals(null, viewModel.notices.value.single().details)
        viewModel.discardMine(viewModel.notices.value.single())

        loaded.complete(NoticeDetails(mine = VersionDetails(listOf(LinkingSource("p1", "p1.md")))))
        actions.useMineFails = R.string.replace_needs_connection
        val shown = viewModel.notices.value.single()
        viewModel.useMine(shown)
        viewModel.deleteAgain(shown)
        viewModel.dismissNotice(shown)

        assertEquals(listOf("discard 7 []", "use 7 [p1]", "delete again 7", "dismiss 7"), actions.calls)
        assertEquals(listOf(R.string.replace_notice_newer, R.string.replace_needs_connection), messages)
    }

    private class RecordingPageActions : UploadsViewModel.PageActions {
        val calls = mutableListOf<String>()
        var outcome: DiscardOutcome = DiscardOutcome.Discarded
        override suspend fun retry(id: String) { calls += "retry $id" }
        override suspend fun discard(id: String): DiscardOutcome {
            calls += "discard $id"
            return outcome
        }
        override suspend fun share(page: StagedPage) = throw IOException("no space")
        override suspend fun onNoticeSeen(id: String) { calls += "seen $id" }
        override suspend fun otherPageOf(page: StagedPage): String? = "other"
    }

    private fun page(id: String, state: PageState, createdAt: Long, reason: String? = null, renamed: Boolean = false) =
        StagedPage(id, owner, PageKind.Page, "garten/$id.md", state, reason, renamedNotice = renamed, createdAt = createdAt)

    @Test
    fun `pages the user has to decide on come first, and pages the server has are gone`() = runTest {
        val actions = RecordingPageActions()
        val pages = listOf(
            page("waiting", PageState.Staged, 1),
            page("done", PageState.Done, 2),
            page("refused", PageState.Rejected, 3, ReservationReason.TOO_LARGE),
            page("renamed", PageState.Done, 4, renamed = true),
            page("deleted", PageState.Rejected, 5, ReservationReason.PAGE_DELETED),
        )
        val viewModel = UploadsViewModel(
            MutableStateFlow(emptyList()), MutableStateFlow(emptyList()), MutableStateFlow(emptyList()), MutableStateFlow(emptyList()),
            { NoticeDetails() }, RecordingActions(), { File(it.sha256) }, { _, _ -> }, MutableStateFlow(pages), actions,
        )
        val messages = mutableListOf<Int>()
        val opened = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.pages.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.messages.collect { messages += it } }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.pagesToOpen.collect { opened += it } }

        assertEquals(listOf("refused", "renamed", "deleted", "waiting"), viewModel.pages.value.map { it.id })
        val badge = uploadsBadgeOf(emptyList(), pages = viewModel.pages.value)
        assertEquals(UploadsBadge(count = 4, failed = 3), badge)

        viewModel.onPageAction(pages[2], LocalPageAction.TryAgain)
        viewModel.onPageAction(pages[3], LocalPageAction.OpenOther)
        viewModel.onPageAction(pages[3], LocalPageAction.KeepBoth)
        viewModel.onPageAction(pages[2], LocalPageAction.Share)
        actions.outcome = DiscardOutcome.NeedsConnection
        viewModel.onPageAction(pages[0], LocalPageAction.Discard)

        assertEquals(listOf("retry refused", "seen renamed", "discard waiting"), actions.calls)
        assertEquals(listOf("other"), opened)
        assertEquals(listOf(R.string.local_page_share_failed, R.string.local_page_discard_needs_connection), messages)
    }
}
