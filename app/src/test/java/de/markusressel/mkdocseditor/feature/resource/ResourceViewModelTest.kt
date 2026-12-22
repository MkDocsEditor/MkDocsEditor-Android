package de.markusressel.mkdocseditor.feature.resource

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.auth.backendConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.ServerEvents
import de.markusressel.mkdocseditor.feature.editor.domain.UploadSource
import de.markusressel.mkdocseditor.feature.editor.domain.WikiTreeHolder
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DeleteItemUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DownloadResourceUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.GetBacklinksUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.LaunchOpenInIntentUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.LaunchSendFileIntentUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.LoadWikiTreeUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.OwnFiles
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.ShareFileUseCase
import de.markusressel.mkdocseditor.feature.model.data.ModelFiles
import de.markusressel.mkdocseditor.feature.model.domain.LoadServerModelUseCase
import de.markusressel.mkdocseditor.feature.resource.domain.ResourceLookup
import de.markusressel.mkdocseditor.feature.resource.ui.FileWiki
import de.markusressel.mkdocseditor.feature.resource.ui.FileWikis
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.ResourceEvent
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.UiEvent
import de.markusressel.mkdocseditor.feature.uploads.FakeQueuedDeleteStore
import de.markusressel.mkdocseditor.feature.uploads.FakeReplaceNoticeStore
import de.markusressel.mkdocseditor.feature.uploads.FakeReservationApi
import de.markusressel.mkdocseditor.feature.uploads.FakeStagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceTarget
import de.markusressel.mkdocseditor.feature.uploads.data.StagedCopies
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.ChangedOnServer
import de.markusressel.mkdocseditor.feature.uploads.domain.HashedFile
import de.markusressel.mkdocseditor.feature.uploads.domain.QueuedDeleteApi
import de.markusressel.mkdocseditor.feature.uploads.domain.ReplaceFile
import de.markusressel.mkdocseditor.feature.uploads.domain.ReplaceWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.WikiRef
import de.markusressel.mkdocseditor.feature.uploads.domain.sha256Of
import de.markusressel.mkdocseditor.storage.ResourceFiles
import de.markusressel.mkdocsrestclient.DummyMkDocsRestClient
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import java.io.File
import java.nio.file.Files
import java.util.Date
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** Replacing a file from its page, while the file, the page or the app change under the file picker */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class ResourceViewModelTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val appScope = CoroutineScope(Dispatchers.IO + Job())
    private val anna = UploadOwner("wiki:443", "anna")
    private val store = FakeStagedUploadStore()
    private val directory: File = Files.createTempDirectory("resource-page").toFile()
    private val uri: Uri = Uri.parse("content://files/1")

    /** the tree on the server; null until it answers */
    private val tree = MutableStateFlow<SectionData?>(null)
    private val serverFile = MutableStateFlow(ResourceModel(type = "resource", id = "r1", name = "beet.jpg", path = "beet.jpg", filesize = 3, modtime = Date(5)))

    /** the files kept on the device by the time of their version */
    private val kept = mutableMapOf<Date, File>()

    /** what the user picked; reading it completes [opened], then waits for [copying] */
    private var content = "mine"
    private val opened = CompletableDeferred<Unit>()
    private var copying = CountDownLatch(0)

    private val server = object : QueuedDeleteApi {
        override suspend fun backlinks(resourceId: String) = error("not asked for")
        override suspend fun resource(resourceId: String) = Result.success(serverFile.value)
        override suspend fun sha256(resourceId: String) = Result.success(HashedFile("server", 3))
        override suspend fun deleteIf(resourceId: String, sha256: String) = error("not asked for")
    }

    private val wiki = ReplaceWiki(
        backend = backendConfig(1), owner = anna, store = store, deletes = FakeQueuedDeleteStore(), notices = FakeReplaceNoticeStore(), server = server,
        reservations = FakeReservationApi(), keptFile = { _, modtime, _ -> kept[modtime] },
    )

    /** what the user selected; a page keeps the one it opened in */
    private var selected = wiki

    private object NoFiles : OwnFiles {
        override suspend fun stagedReplacesOf(resourceId: String) = emptyList<StagedUpload>()
        override suspend fun queueDelete(
            resource: ResourceData, path: String, seen: List<BacklinkModel>?, knownSha256: String?, changed: ChangedOnServer?,
        ) = error("nothing is deleted")
        override suspend fun discard(reservationId: String) = error("nothing is staged")
    }

    private val replaceFile = ReplaceFile(
        source = object : UploadSource {
            override fun name(uri: Uri) = "IMG_1.jpg"
            override fun open(uri: Uri) = content.byteInputStream().also {
                opened.complete(Unit)
                copying.await()
            }
            override fun mimeType(uri: Uri): String? = null
            override fun onStaged(uri: Uri) = Unit
        },
        maxUploadBytes = { null },
        onStaged = {},
    )

    /**
     * What `Dispatchers.Main` hands on to. A test changes [target], and does not set `Dispatchers.Main` again: that
     * fails while a coroutine on another thread uses it.
     */
    private class MainDispatcher : CoroutineDispatcher() {
        @Volatile
        var target: CoroutineDispatcher = UnconfinedTestDispatcher()

        override fun isDispatchNeeded(context: CoroutineContext) = target.isDispatchNeeded(context)
        override fun dispatch(context: CoroutineContext, block: Runnable) = target.dispatch(context, block)
    }

    private val main = MainDispatcher()

    /** the open pages; their coroutines end with the test */
    private val models = ViewModelStore()
    private val pageJobs = mutableListOf<Job>()

    @Before
    fun setUp() = Dispatchers.setMain(main)

    @After
    fun tearDown() {
        copying.countDown()
        models.clear()
        appScope.cancel()
        // nothing may use Dispatchers.Main any more when it is reset; what waits for the thread of the app runs here
        runBlocking {
            withTimeout(20_000) {
                while (!(pageJobs + appScope.coroutineContext.job).all { it.isCompleted }) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(5)
                }
            }
        }
        Dispatchers.resetMain()
        store.close()
        directory.deleteRecursively()
    }

    private fun treeWith(modtime: Long) = SectionData(
        entityId = 0, id = "root", name = "", subsections = emptyList(), documents = emptyList(),
        resources = listOf(ResourceData(entityId = 0, id = "r1", name = "beet.jpg", filesize = 3, modtime = Date(modtime), isOfflineAvailable = false)),
    )

    private val load: suspend () -> SectionData = { tree.first { it != null }!! }

    /** the tree of the last page */
    private lateinit var holder: WikiTreeHolder

    private fun viewModel(savedState: SavedStateHandle = SavedStateHandle()): ResourceViewModel {
        val client = DummyMkDocsRestClient()
        return ResourceViewModel(
            context = context,
            wikiTreeHolder = WikiTreeHolder(cached = load, fresh = load).also { holder = it },
            serverEvents = ServerEvents(
                sessions = { flowOf(null) }, connector = { _, _ -> emptyFlow() }, appForeground = { flowOf(true) }, defaultNetwork = { emptyFlow() },
                clock = { 0 }, scope = appScope,
            ),
            downloadResourceUseCase = DownloadResourceUseCase({ DownloadResourceUseCase.Source(client, ResourceFiles(directory, { null })) }),
            shareFileUseCase = ShareFileUseCase(context, LaunchOpenInIntentUseCase(context), LaunchSendFileIntentUseCase(context)),
            getBacklinksUseCase = GetBacklinksUseCase(client),
            loadServerModelUseCase = LoadServerModelUseCase({ "1/anna" to client }, ModelFiles(directory)),
            loadWikiTreeUseCase = LoadWikiTreeUseCase(fresh = load, cached = load),
            wikis = FileWikis {
                FileWiki(
                    ref = WikiRef(1, "anna", "a", switches = 1),
                    client = client,
                    delete = DeleteItemUseCase.Wiki(client, NoFiles, storedPathOf = { null }),
                    replaces = selected,
                )
            },
            replaceFile = replaceFile,
            stagedCopies = StagedCopies(File(directory, "copies")),
            savedState = savedState,
            appScope = appScope,
        ).also {
            models.put("page ${pageJobs.size}", it)
            pageJobs += it.viewModelScope.coroutineContext.job
        }
    }

    private fun keep(modtime: Long, content: String) {
        kept[Date(modtime)] = File(directory, "kept-$modtime").apply { writeText(content) }
    }

    private fun hashOf(content: String) = sha256Of(content.byteInputStream())

    private suspend fun ResourceViewModel.showing(modtime: Long) =
        uiState.first { (it.lookup as? ResourceLookup.Found)?.resource?.modtime == Date(modtime) }

    private suspend fun staged(): StagedUpload = store.changes.first { it.isNotEmpty() }.single()

    /** the coroutines of the app run on their own threads here */
    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(20_000) { block() } }

    @Test
    fun `the version on the page at the tap is replaced, also when it changes while the picker is open`() = test {
        tree.value = treeWith(modtime = 5)
        keep(5, "seen")
        keep(6, "unseen")
        val page = viewModel().apply { initialize("r1") }
        page.showing(5)

        page.onUiEvent(UiEvent.ReplaceClicked)
        assertEquals(ResourceEvent.PickReplacement("image/jpeg"), page.events.first())
        tree.value = treeWith(modtime = 6)
        holder.refresh()
        page.showing(6)
        page.onUiEvent(UiEvent.ReplacementChosen(uri))

        assertEquals(ReplaceTarget("r1", hashOf("seen")), staged().replace)
    }

    @Test
    fun `a file that is not on the device is not replaced when it changed while the picker is open`() = test {
        tree.value = treeWith(modtime = 5)
        val page = viewModel().apply { initialize("r1") }
        page.showing(5)
        page.onUiEvent(UiEvent.ReplaceClicked)
        assertIs<ResourceEvent.PickReplacement>(page.events.first())

        // the page shows the new version by now, the user tapped "Replace" on the old one
        serverFile.value = serverFile.value.copy(modtime = Date(6))
        tree.value = treeWith(modtime = 6)
        holder.refresh()
        page.showing(6)
        page.onUiEvent(UiEvent.ReplacementChosen(uri))

        assertEquals(ResourceEvent.Toast(context.getString(R.string.replace_changed_meanwhile)), page.events.first())
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `the file picked after Android ended the app is used, before the tree is there`() = test {
        tree.value = treeWith(modtime = 5)
        keep(5, "seen")
        val saved = SavedStateHandle()
        val before = viewModel(saved).apply { initialize("r1") }
        before.showing(5)
        before.onUiEvent(UiEvent.ReplaceClicked)
        assertIs<ResourceEvent.PickReplacement>(before.events.first())

        tree.value = null
        val after = viewModel(SavedStateHandle.createHandle(saved.savedStateProvider().saveState(), null)).apply { initialize("r1") }
        assertEquals(ResourceLookup.Pending, after.uiState.value.lookup)
        after.onUiEvent(UiEvent.ReplacementChosen(uri))

        assertEquals(ReplaceTarget("r1", hashOf("seen")), staged().replace)
        assertEquals("beet.jpg", staged().path)
    }

    /** the page is left while the chosen file is copied */
    private suspend fun leaveWhileCopying() {
        val page = viewModel().apply { initialize("r1") }
        page.showing(5)
        copying = CountDownLatch(1)
        page.onUiEvent(UiEvent.ReplaceClicked)
        assertIs<ResourceEvent.PickReplacement>(page.events.first())
        page.onUiEvent(UiEvent.ReplacementChosen(uri))
        opened.await()
        models.clear()
        // a toast needs the thread of the app, not one of the tests
        main.target = Handler(Looper.getMainLooper()).asCoroutineDispatcher()
        copying.countDown()
    }

    @Test
    fun `leaving the page does not stop the copy of the chosen file`() = test {
        tree.value = treeWith(modtime = 5)

        leaveWhileCopying()

        assertEquals("server", staged().replace?.baseSha256)
    }

    @Test
    fun `an error shows also after the user left the page`() = test {
        tree.value = treeWith(modtime = 5)
        content = ""

        leaveWhileCopying()

        while (ShadowToast.getLatestToast() == null) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(10)
        }
        assertEquals(context.getString(R.string.upload_empty_file), ShadowToast.getTextOfLatestToast())
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `a page that stays open while another wiki is selected replaces the file in its own`() = test {
        tree.value = treeWith(modtime = 5)
        keep(5, "seen")
        val page = viewModel().apply { initialize("r1") }
        page.showing(5)
        val otherStore = FakeStagedUploadStore()
        selected = ReplaceWiki(
            backend = backendConfig(2), owner = UploadOwner("other:443", "anna"), store = otherStore, deletes = FakeQueuedDeleteStore(),
            notices = FakeReplaceNoticeStore(), server = server, reservations = FakeReservationApi(), keptFile = { _, _, _ -> null },
        )

        page.onUiEvent(UiEvent.ReplaceClicked)
        assertIs<ResourceEvent.PickReplacement>(page.events.first())
        page.onUiEvent(UiEvent.ReplacementChosen(uri))

        assertEquals(anna, staged().owner)
        assertTrue(otherStore.all.isEmpty())
        otherStore.close()
        assertEquals("beet.jpg", page.uiState.first { it.replacement != null }.replacement?.name)
    }
}
