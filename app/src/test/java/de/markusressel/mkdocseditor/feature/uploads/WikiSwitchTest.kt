package de.markusressel.mkdocseditor.feature.uploads

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.github.kittinunf.result.Result
import com.squareup.moshi.Moshi
import de.markusressel.kutepreferences.core.persistence.DefaultKutePreferenceDataProvider
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.auth.FakeAuthApi
import de.markusressel.mkdocseditor.auth.InMemoryTokenStore
import de.markusressel.mkdocseditor.auth.api.AuthApiFactory
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.auth.token.AuthSession
import de.markusressel.mkdocseditor.data.persistence.BackendAuthConfigPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.BackendConfigPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.BackendServerConfigPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.DocumentContentPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.DocumentLayoutPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.DocumentPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.QueuedDeletePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.ReplaceNoticePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.ResourcePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.SectionPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.StagedPagePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.StagedUploadPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.entity.DocumentEntity
import de.markusressel.mkdocseditor.data.persistence.entity.MyObjectBox
import de.markusressel.mkdocseditor.data.persistence.entity.SectionEntity
import de.markusressel.mkdocseditor.event.EventBusManager
import de.markusressel.mkdocseditor.feature.auth.FakeAuthBackends
import de.markusressel.mkdocseditor.feature.auth.common.data.DefaultAuthBackends
import de.markusressel.mkdocseditor.feature.auth.common.data.OwnAccounts
import de.markusressel.mkdocseditor.feature.auth.common.domain.ObserveProfileBadgeUseCase
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfigRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendServerConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.LoginHintStore
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.SyncStatusStore
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.BackendManager
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigFlowUseCase
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigUseCase
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.ServerEvents
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.TestHttpServer
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.createBoundRestClient
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.createSelectedBackendRestClient
import de.markusressel.mkdocseditor.feature.common.data.ServerFeatures
import de.markusressel.mkdocseditor.feature.dashboard.data.DashboardStore
import de.markusressel.mkdocseditor.feature.dashboard.data.FeedFilterStore
import de.markusressel.mkdocseditor.feature.dashboard.domain.FamilyPinPermission
import de.markusressel.mkdocseditor.feature.dashboard.domain.LoadDashboardUseCase
import de.markusressel.mkdocseditor.feature.dashboard.domain.LoadFeedUseCase
import de.markusressel.mkdocseditor.feature.dashboard.domain.LoadHomePageUseCase
import de.markusressel.mkdocseditor.feature.dashboard.domain.SetPinUseCase
import de.markusressel.mkdocseditor.feature.dashboard.ui.DashboardViewModel
import de.markusressel.mkdocseditor.feature.editor.domain.CopyOfPage
import de.markusressel.mkdocseditor.feature.editor.domain.EditorResources
import de.markusressel.mkdocseditor.feature.editor.domain.ExternalLinkOpener
import de.markusressel.mkdocseditor.feature.editor.domain.GetDocumentUseCase
import de.markusressel.mkdocseditor.feature.editor.domain.OpenDocuments
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewFileCache
import de.markusressel.mkdocseditor.feature.editor.domain.SyncedDocumentFactory
import de.markusressel.mkdocseditor.feature.editor.domain.TooLargeCopies
import de.markusressel.mkdocseditor.feature.editor.domain.UploadSource
import de.markusressel.mkdocseditor.feature.editor.domain.WikiTreeHolder
import de.markusressel.mkdocseditor.feature.filebrowser.data.DataFactory
import de.markusressel.mkdocseditor.feature.filebrowser.data.DataRepository
import de.markusressel.mkdocseditor.feature.filebrowser.data.DocumentData
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.LoadWikiTreeUseCase
import de.markusressel.mkdocseditor.feature.history.ui.HistoryViewModel
import de.markusressel.mkdocseditor.feature.main.data.MainNavigationRequests
import de.markusressel.mkdocseditor.feature.main.data.isLeft
import de.markusressel.mkdocseditor.feature.model.data.ModelCache
import de.markusressel.mkdocseditor.feature.model.domain.ModelStills
import de.markusressel.mkdocseditor.feature.notifications.data.NotificationPermission
import de.markusressel.mkdocseditor.feature.preferences.data.KutePreferencesHolder
import de.markusressel.mkdocseditor.feature.print.domain.PrintPageUseCase
import de.markusressel.mkdocseditor.feature.search.InMemoryKeyValues
import de.markusressel.mkdocseditor.feature.uploads.data.PageKind
import de.markusressel.mkdocseditor.feature.uploads.data.PageState
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteState
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceTarget
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPageStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.di.UploadsModule
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.feature.uploads.domain.LinkSource
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPages
import de.markusressel.mkdocseditor.feature.uploads.domain.ObserveUploadsBadgeUseCase
import de.markusressel.mkdocseditor.feature.uploads.domain.OtherAccountsFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.OwnLocalPages
import de.markusressel.mkdocseditor.feature.uploads.domain.OwnStagedFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.QueueDelete
import de.markusressel.mkdocseditor.feature.uploads.domain.QueuedDeleteActions
import de.markusressel.mkdocseditor.feature.uploads.domain.ReplaceNoticeActions
import de.markusressel.mkdocseditor.feature.uploads.domain.StageFilesUseCase
import de.markusressel.mkdocseditor.feature.uploads.domain.StageTarget
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadOwners
import de.markusressel.mkdocseditor.network.ChromeCustomTabManager
import de.markusressel.mkdocseditor.network.NetworkManager
import de.markusressel.mkdocseditor.service.DeleteWork
import de.markusressel.mkdocseditor.service.OfflineSyncWorker
import de.markusressel.mkdocseditor.service.PendingUploads
import de.markusressel.mkdocseditor.service.PrefetchResourcesWorker
import de.markusressel.mkdocseditor.service.StagedFilesScheduler
import de.markusressel.mkdocseditor.service.UnsyncedChangesScheduler
import de.markusressel.mkdocseditor.service.UnsyncedChangesWork
import de.markusressel.mkdocseditor.service.UploadUnsyncedChanges
import de.markusressel.mkdocseditor.service.UploadWork
import de.markusressel.mkdocseditor.storage.ResourceStore
import de.markusressel.mkdocseditor.storage.ResourceVariant
import de.markusressel.mkdocseditor.ui.IconHandler
import de.markusressel.mkdocseditor.ui.ThemeHelper
import de.markusressel.mkdocsrestclient.dashboard.DashboardSnapshotModel
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorModel
import de.markusressel.mkdocsrestclient.dashboard.FeedEntryModel
import de.markusressel.mkdocsrestclient.dashboard.FeedKind
import de.markusressel.mkdocsrestclient.dashboard.FeedPageModel
import de.markusressel.mkdocsrestclient.dashboard.PinModel
import de.markusressel.mkdocsrestclient.dashboard.PinsModel
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.FileDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.StoredDocument
import de.markusressel.mkdocsrestclient.sync.automerge.newStoredPage
import io.objectbox.BoxStore
import java.io.File
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mobilenativefoundation.store.store5.impl.extensions.fresh
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import timber.log.Timber

/**
 * The user selects another wiki, or another account, while deletes and uploads are on their way: with the databases and
 * the REST clients of the app, against two servers. Each database counts its records from 1.
 */
@RunWith(ObjectBoxRobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class WikiSwitchTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val serverA = TestHttpServer()
    private val serverB = TestHttpServer()
    private val tokens = InMemoryTokenStore()
    private val authRepository = AuthRepository(tokens, AuthApiFactory { FakeAuthApi() }, deviceName = "test")

    private lateinit var directory: File
    private lateinit var mainStore: BoxStore
    private lateinit var scope: WikiScope
    private lateinit var configs: BackendConfigRepository
    private lateinit var wikis: BoundWikis
    private lateinit var wikiA: BackendConfig
    private lateinit var wikiB: BackendConfig
    private var backgroundWork: CoroutineScope? = null

    @Before
    fun setUp() {
        directory = File(context.filesDir, "main-${UUID.randomUUID()}")
        mainStore = MyObjectBox.builder().directory(directory).build()
        scope = WikiScope(context, mainStore, authRepository)
        val servers = BackendServerConfigPersistenceManager(mainStore)
        val backends = BackendConfigPersistenceManager(mainStore, BackendAuthConfigPersistenceManager(mainStore), servers)
        configs = BackendConfigRepository(backends, servers, scope)
        wikiA = wiki("A", serverA)
        wikiB = wiki("B", serverB)
        signIn(wikiA, "anna")
        signIn(wikiB, "anna")
        wikis = BoundWikis(
            scope,
            { backend, session, account -> createBoundRestClient(backend, session, account, authRepository) },
            ResourceStore(scope) { error("no settings needed") },
            { PreviewFileCache(download = { error("no download") }, currentFiles = { error("no files") }) },
        )
        listOf(serverA, serverB).forEach { server -> server.answer = { answerOf(it) } }
    }

    @After
    fun tearDown() {
        serverA.stop()
        serverB.stop()
        backgroundWork?.cancel()
        mainStore.close()
    }

    private fun wiki(name: String, server: TestHttpServer): BackendConfig {
        val config = BackendConfig(
            name = name, description = "", isSelected = false,
            serverConfig = BackendServerConfig(domain = "127.0.0.1", port = server.port, useSsl = false),
        )
        return config.copy(id = configs.addOrUpdate(config))
    }

    private fun signIn(wiki: BackendConfig, account: String) =
        tokens.put(wiki.id, AuthSession(token = "$account-${wiki.name}", expiresAt = null, username = account))

    private fun answerOf(request: String): Pair<Int, String>? = when {
        "backlinks" in request -> 200 to """{"item":{"type":"resource","id":"r","path":"r.jpg","name":"r.jpg"},"backlinks":[]}"""
        request.startsWith("DELETE") -> 200 to ""
        else -> null
    }

    /**
     * runs [block] once, while [server] works on the first request that starts with [method]
     *
     * @param answer the answer to such requests, null for that of [answerOf]
     */
    private fun during(server: TestHttpServer, method: String, answer: Pair<Int, String>? = null, block: () -> Unit) {
        var done = false
        server.answer = { request ->
            val matches = request.startsWith(method)
            if (matches && !done) {
                done = true
                block()
            }
            answer.takeIf { matches } ?: answerOf(request)
        }
    }

    private fun current(): BoundWiki = runBlocking { assertNotNull(wikis.current()) }

    /** queues a delete in the selected wiki; @return the record */
    private fun queue(resourceId: String): QueuedDelete {
        val wiki = current()
        val delete = QueuedDelete(
            owner = wiki.owner, resourceId = resourceId, path = "$resourceId.jpg", name = "$resourceId.jpg", sha256 = "a".repeat(64),
            modtime = Date(5), filesize = 10, seenPages = emptyList(),
        )
        return delete.copy(id = wiki.deletes.store.add(delete))
    }

    private fun deletesOf(wiki: BackendConfig): List<String> {
        configs.selectBackendConfig(wiki)
        val current = current()
        return current.deletes.store.ofOwner(current.owner).map { it.resourceId }
    }

    /** a delete with id 1 in each wiki, A is selected */
    private fun queueInBoth() {
        configs.selectBackendConfig(wikiB)
        val inB = queue("in-b")
        configs.selectBackendConfig(wikiA)
        assertEquals(inB.id, queue("in-a").id, "each database counts from 1")
    }

    @Test
    fun `the answer to a delete of one wiki leaves the delete of the wiki selected meanwhile alone`() {
        queueInBoth()
        during(serverA, "DELETE") { configs.selectBackendConfig(wikiB) }

        runBlocking { UploadsModule.provideSendQueuedDeletes(wikis).run() }

        assertEquals(listOf("in-b"), deletesOf(wikiB))
        assertEquals(emptyList(), deletesOf(wikiA), "its answer arrived")
        assertTrue(serverB.received.isEmpty())
    }

    @Test
    fun `a delete whose links are checked goes to its own wiki after a switch`() {
        queueInBoth()
        during(serverA, "GET") { configs.selectBackendConfig(wikiB) }

        runBlocking { UploadsModule.provideSendQueuedDeletes(wikis).run() }

        assertTrue(serverB.received.isEmpty(), "B gets nothing of a run for A: ${serverB.received}")
        assertEquals(listOf("Bearer anna-A", "Bearer anna-A"), serverA.received.map { it.second })
        assertEquals(listOf("in-b"), deletesOf(wikiB))
        assertEquals(emptyList(), deletesOf(wikiA))
    }

    @Test
    fun `a delete never goes with the session of the account that signed in meanwhile`() {
        configs.selectBackendConfig(wikiA)
        queue("of-anna")
        during(serverA, "GET") {
            signIn(wikiA, "ben")
            scope.refresh()
            queue("of-ben")
        }

        runBlocking { UploadsModule.provideSendQueuedDeletes(wikis).run() }

        // Anna is signed out on this device now: nothing more is sent for her either
        assertEquals(listOf<String?>("Bearer anna-A"), serverA.received.map { it.second })
        assertEquals(listOf("of-ben"), deletesOf(wikiA))
        signIn(wikiA, "anna")
        assertEquals(listOf("of-anna"), deletesOf(wikiA))
    }

    @Test
    fun `a rejected session of the account before does not sign the new one out`() {
        configs.selectBackendConfig(wikiA)
        queue("of-anna")
        serverA.answer = {
            signIn(wikiA, "ben")
            401 to ""
        }

        runBlocking { UploadsModule.provideSendQueuedDeletes(wikis).run() }

        assertEquals("ben", authRepository.session(wikiA.id)?.username)
    }

    @Test
    fun `a delete that fails after a switch is queued in its own wiki`() {
        configs.selectBackendConfig(wikiB)
        configs.selectBackendConfig(wikiA)
        val queueDelete = QueueDelete(current())
        configs.selectBackendConfig(wikiB)

        val resource = ResourceData(entityId = 0, id = "r1", name = "x.jpg", filesize = 5, modtime = Date(5), isOfflineAvailable = false)
        runBlocking { queueDelete(resource, "x.jpg", null) }

        assertEquals(emptyList(), deletesOf(wikiB))
        assertEquals(listOf("r1"), deletesOf(wikiA))
    }

    private fun BoundWiki.stagedFiles(): List<StagedUpload> = uploads.store.ofOwner(owner)

    private fun stage(id: String): StagedUpload {
        val target = current().uploads
        val bytes = target.store.write(id.byteInputStream())
        val upload = StagedUpload(
            reservationId = id, owner = target.owner, path = "$id.png", sha256 = bytes.blob.sha256, size = bytes.blob.size, mimeType = "image/png",
        )
        target.store.add(upload, bytes)
        return upload
    }

    @Test
    fun `files read for a registration are registered in their own wiki after a switch`() {
        configs.selectBackendConfig(wikiA)
        stage("in-a")
        val answer = """{"results":[{"reservationId":"in-a","state":"registered","path":"in-a.png","id":"7"}]}"""
        serverA.answer = { 200 to answer }
        serverB.answer = { 200 to answer }
        val job = CoroutineScope(Dispatchers.IO + Job())
        val registrations = PendingRegistrations(
            targetOf = { wikis.of(it)?.uploads }, scope = job,
            // asked after the files were read, right before the request
            device = { configs.selectBackendConfig(wikiB); null },
        )

        val owner = current().owner
        runBlocking { withTimeout(10_000) { registrations.awaitRegistered(owner) } }
        job.cancel()

        assertTrue(serverB.received.isEmpty(), "B must not learn of files of A")
        assertEquals(1, serverA.received.size)
        assertNull(current().uploads.store.get("in-a"))
        configs.selectBackendConfig(wikiA)
        assertEquals(StagedState.Registered, current().uploads.store.get("in-a")!!.state)
    }

    @Test
    fun `the bytes of a file staged during a switch are in its own wiki`() {
        configs.selectBackendConfig(wikiA)
        val target = current().uploads
        val bytes = target.store.write("photo".byteInputStream())
        configs.selectBackendConfig(wikiB)
        val upload = StagedUpload(
            reservationId = "a", owner = target.owner, path = "a.png", sha256 = bytes.blob.sha256, size = bytes.blob.size, mimeType = "image/png",
        )

        target.store.add(upload, bytes)

        assertNull(current().uploads.store.get("a"))
        configs.selectBackendConfig(wikiA)
        assertEquals("photo", current().uploads.store.run { bytesOf(get("a")!!) }.readText())
    }

    private fun repository(): DataRepository {
        val database = scope.database
        val documents = DocumentPersistenceManager(database)
        val contents = DocumentContentPersistenceManager(database, documents)
        val resources = ResourcePersistenceManager(database)
        return DataRepository(
            SectionPersistenceManager(database, documents, contents, resources, DocumentLayoutPersistenceManager(database)), documents, resources,
            wikis, SyncStatusStore(context), DataFactory(ResourceStore(scope) { error("no settings needed") }),
        )
    }

    /** the tree of a wiki with one page: its id is the same in both, as ids come from the path */
    private fun tree(name: String) = """{"id":"root","name":"$name","subsections":[],"resources":[],"documents":[
        {"type":"document","id":"$PAGE","name":"index","filesize":1,"modtime":"2026-12-22T10:00:00Z"}]}"""

    /** both wikis with their tree on the device and no text yet, A is selected */
    private fun storeTrees() {
        val repository = repository()
        listOf(wikiB to serverB, wikiA to serverA).forEach { (wiki, server) ->
            server.answer = { request -> if (request.startsWith("GET /section/")) 200 to tree(wiki.name) else answerOf(request) }
            configs.selectBackendConfig(wiki)
            runBlocking { withTimeout(10_000) { repository.sectionStore.fresh("root") } }
            server.received.clear()
        }
    }

    /** the text of the page kept for offline use in [wiki], which is selected by this */
    private fun offlineTextIn(wiki: BackendConfig): String? {
        configs.selectBackendConfig(wiki)
        return current().pages.documents.findById(PAGE)?.content?.target?.text
    }

    private fun namesIn(wiki: BackendConfig): List<String?> {
        configs.selectBackendConfig(wiki)
        val sections = current().pages.sections
        return listOf(sections.findById("root")?.name) + sections.findById("root")!!.subsections.map { it.name }
    }

    @Test
    fun `the tree of the wiki before never replaces the one of the wiki selected meanwhile`() {
        storeTrees()
        during(serverA, "GET /section/", 200 to tree("A")) { configs.selectBackendConfig(wikiB) }
        val repository = repository()

        assertEquals("B", runBlocking { withTimeout(10_000) { repository.sectionStore.fresh("root") } }.name)

        assertEquals(1, serverA.received.size)
        assertEquals(1, serverB.received.size)
        assertEquals(listOf<String?>("A"), namesIn(wikiA))
        assertEquals(listOf<String?>("B"), namesIn(wikiB))
    }

    @Test
    fun `a page that opens in one wiki does not put its tree into the wiki selected meanwhile`() {
        storeTrees()
        val opened = current()
        runBlocking { opened.pages.saveText(PAGE, "text of A") }
        offlineTextIn(wikiB)
        runBlocking { current().pages.saveText(PAGE, "text of B") }

        val page = runBlocking { withTimeout(10_000) { GetDocumentUseCase(repository())(opened, PAGE) } }

        assertEquals("text of A", page.data?.content?.target?.text)
        assertTrue(serverB.received.isEmpty())
        assertEquals(listOf<String?>("B"), namesIn(wikiB))
        assertEquals("text of B", offlineTextIn(wikiB))
    }

    @Test
    fun `a page created in one wiki is stored and registered there after a switch`() {
        storeTrees()
        val inA = current()
        val folder = inA.localPages.create(PageKind.Folder, "folder of A", "root")
        configs.selectBackendConfig(wikiB)
        val page = inA.localPages.create(PageKind.Page, "page of A", folder)
        val job = CoroutineScope(Dispatchers.IO + Job())
        val answers = listOf(folder to "folder of A", page to "folder of A/page of A.md").joinToString(",") { (id, path) ->
            """{"reservationId":"$id","state":"done","path":"$path","id":"$id","epoch":"e1","heads":[]}"""
        }
        serverA.answer = { 200 to """{"results":[$answers]}""" }

        runBlocking { withTimeout(10_000) { PendingRegistrations({ inA.uploads }, job, device = { null }).registerNow(inA.uploads) } }
        job.cancel()

        assertTrue(serverB.received.isEmpty(), "B must not learn of pages of A")
        assertTrue(current().localPages.all().isEmpty())
        assertEquals(listOf<String?>("B"), namesIn(wikiB))
        assertEquals(listOf<String?>("A", "folder of A"), namesIn(wikiA))
        assertEquals(PageState.Done, current().localPages.get(page)?.state)
        assertNotNull(current().pages.documents.findById(page))
    }

    @Test
    fun `a page and folder created before the first sign-in go to the account, also for an editor that has the page open`() {
        tokens.remove(wikiB.id)
        val wiki = wiki("C", serverB)
        configs.selectBackendConfig(wiki)
        storeTree()
        val opened = current()
        assertTrue(opened.owner.isNobody)
        val folder = opened.localPages.create(PageKind.Folder, "folder", "root")
        val page = opened.localPages.create(PageKind.Page, "page", folder)
        val seen = CopyOnWriteArrayList<StagedPage?>()
        val job = CoroutineScope(Dispatchers.IO + Job())
        job.launch { opened.localPages.observe(page).collect { seen += it } }
        awaitOnMain("the page") { seen.isNotEmpty() }

        signIn(wiki, "anna")
        scope.refresh()
        val annas = current()
        annas.localPages.retry(page)
        awaitOnMain("the change of the owner") { seen.any { it?.owner?.account == "anna" } }
        job.cancel()

        assertFalse(null in seen, "the editor would take the page as given up")
        assertEquals(setOf(folder, page), annas.localPages.all().map { it.id }.toSet())
        assertTrue(annas.localPages.all().all { it.owner == annas.owner })
        // the editor closes after all: what it asks for concerns the page of the account
        opened.localPages.dropDiscarded(page)
        assertNotNull(annas.documents.load(page))
        // folders have no copy, so they count by their records
        val waiting = scope.waitingForSync(wiki.id, annas.owner.origin, "anna")
        assertEquals(1 to 1, waiting.pages to waiting.files)
    }

    private fun ownLocalPages(work: CoroutineScope) = OwnLocalPages(
        records(), UploadOwners(GetCurrentBackendConfigUseCase(BackendManager(configs)), authRepository, scope), wikis,
        PendingRegistrations({ null }, work, device = { null }),
        StagedFilesScheduler(
            store = current().uploads.store, owner = { null },
            work = object : UploadWork {
                override suspend fun request() = Unit
                override fun ensure() = Unit
                override fun requestAfter(delayMs: Long) = Unit
                override suspend fun endRun(id: UUID) = false
            },
            resetGate = {}, retriggers = emptyFlow(), reservationsChanged = emptyFlow(), listReservations = { Result.success(emptyList()) },
        ),
        OpenDocuments(), scope.documents,
    )

    /** the records of the selected wiki */
    private fun records() = StagedPageStore(StagedPagePersistenceManager(scope.database), Moshi.Builder().build())

    /** the app ended after the user gave a page up and before its copy was gone */
    private fun givenUpHalfway(): Pair<BoundWiki, String> {
        val wiki = current()
        val page = wiki.localPages.create(PageKind.Page, "page", "root")
        records().update(page) { it.copy(state = PageState.Discarded) }
        return wiki to page
    }

    @Test
    fun `the start finishes what was interrupted, also in a wiki selected later`() {
        storeTrees()
        configs.selectBackendConfig(wikiB)
        val (b, pageInB) = givenUpHalfway()
        configs.selectBackendConfig(wikiA)
        val (a, pageInA) = givenUpHalfway()
        val job = CoroutineScope(Dispatchers.IO + Job())
        try {
            ownLocalPages(job).start(job)
            awaitOnMain("the copy in A") { !a.documents.contains(pageInA) }
            assertTrue(b.documents.contains(pageInB))

            configs.selectBackendConfig(wikiB)
            awaitOnMain("the copy in B") { !b.documents.contains(pageInB) }
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `the upload of edits runs once the server has a deleted page again`() {
        storeTrees()
        val wiki = current()
        val copy = newStoredPage(PAGE, "text", wiki.owner.origin)
        val document = AutomergeTextDocument.load(copy.documentState)
        document.applyLocalText("text and mine")
        wiki.documents.save(PAGE, StoredDocument(document.save(), copy.actorId, "e1", copy.heads!!, document.headsHex, copy.origin))
        wiki.localPages.onDeletedOnServer(PAGE)
        assertTrue(wiki.localPages.get(PAGE)!!.isDeletedOnServer)
        val requests = Channel<Unit>(Channel.UNLIMITED)
        val work = object : UnsyncedChangesWork {
            override suspend fun request() = requests.send(Unit)
            override fun ensure() = Unit
            override suspend fun endRun(id: UUID) = false
        }
        val job = CoroutineScope(Dispatchers.IO + Job())
        try {
            // with the triggers of the app
            UnsyncedChangesScheduler(
                scope.documents, PendingUploads(scope.documents, OpenDocuments(), TooLargeCopies()), work,
                NetworkManager(context.getSystemService(ConnectivityManager::class.java), context.getSystemService(WifiManager::class.java)),
                authRepository, scope, records(),
            ).start(job)
            // what the start itself asks for
            while (runBlocking { withTimeoutOrNull(500) { requests.receive() } } != null) Unit

            wiki.localPages.storeTree(rootWithPage(), requestedAt = LocalPages.ticks())

            awaitOnMain("the upload") { requests.tryReceive().isSuccess }
        } finally {
            job.cancel()
        }
    }

    private fun rootWithPage() = SectionEntity(id = "root", name = "docs").apply { documents.add(DocumentEntity(id = PAGE, name = "page")) }

    @Test
    fun `a page that could not get its new id gets it with a later try`() {
        storeTrees()
        val wiki = current()
        val page = wiki.localPages.create(PageKind.Page, "page", "root")
        wiki.localPages.reject(page, ReservationReason.ID_EXISTS, null)
        // a directory in the place of the copy: it is there, and can't be read
        val copy = context.filesDir.walkTopDown().first { it.name == "$page.json" }
        val aside = File(context.filesDir, "aside")
        assertTrue(copy.renameTo(aside) && copy.mkdir())
        val failures = CopyOnWriteArrayList<String>()
        val log = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (message.startsWith("Could not give")) failures += message
            }
        }
        Timber.plant(log)
        val time = TestCoroutineScheduler()
        val job = CoroutineScope(StandardTestDispatcher(time) + Job())
        try {
            ownLocalPages(job).start(job)
            awaitOnMain("the first try") {
                time.runCurrent()
                failures.isNotEmpty()
            }
            assertTrue(copy.delete() && aside.renameTo(copy))
            // the next try only comes with its time
            assertNotNull(wiki.localPages.get(page))

            awaitOnMain("the next try") {
                time.advanceTimeBy(30_001)
                wiki.localPages.get(page) == null
            }

            assertEquals(1, failures.size)
            assertEquals(1, wiki.localPages.all().size)
        } finally {
            Timber.uproot(log)
            job.cancel()
        }
    }

    /** the tree of a server with nothing but its root */
    private fun storeTree() = current().localPages.storeTree(SectionEntity(id = "root", name = "docs"), requestedAt = 0)

    /** waits for something a ViewModel does on the main thread */
    private fun awaitOnMain(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < end, "still waiting for $what")
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private val entry = """{"revision":"c1","time":"2026-12-22T10:00:00Z","author":{"name":"Anna","email":"anna@example.invalid"},"message":"Update index.md","path":"index.md"}"""

    private fun answerHistory(server: TestHttpServer) {
        server.answer = { request -> if (request.startsWith("GET") && "/history" in request) 200 to "[$entry]" else 200 to "" }
    }

    @Test
    fun `the history of a page brings back the page in its own wiki, not the one with the same id in the selected wiki`() {
        configs.selectBackendConfig(wikiA)
        val editor = current()
        configs.selectBackendConfig(wikiB)
        listOf(serverA, serverB).forEach(::answerHistory)

        val viewModel = HistoryViewModel(wikis)
        viewModel.initialize(editor.ref, PAGE, canRestore = true, canRevert = true)
        awaitOnMain("the history") { viewModel.uiState.value.entries.isNotEmpty() }
        val entry = viewModel.uiState.value.entries.single()
        viewModel.onUiEvent(HistoryViewModel.UiEvent.RestoreClicked(entry))
        viewModel.onUiEvent(HistoryViewModel.UiEvent.Confirmed)
        awaitOnMain("the restore") { serverA.received.any { !it.first.startsWith("GET") } }

        assertTrue(serverB.received.isEmpty(), "B gets nothing: ${serverB.received}")
        assertEquals(setOf<String?>("Bearer anna-A"), serverA.received.map { it.second }.toSet())
    }

    @Test
    fun `the history of a page fails when its account signed out, and never uses the one signed in now`() {
        configs.selectBackendConfig(wikiA)
        val editor = current()
        signIn(wikiA, "ben")
        scope.refresh()
        answerHistory(serverA)

        val viewModel = HistoryViewModel(wikis)
        viewModel.initialize(editor.ref, PAGE, canRestore = true)
        awaitOnMain("the error") { viewModel.uiState.value.problem != null }

        assertEquals(R.string.error_not_allowed, viewModel.uiState.value.problem)
        assertTrue(serverA.received.isEmpty())
    }

    @Test
    fun `a page that is open prints with the tree, links and images of its own wiki`() {
        fun treeOf(name: String) = """{"id":"root","name":"$name","subsections":[],"resources":[
            {"type":"resource","id":"pic","name":"pic.png","filesize":4,"modtime":"2026-12-22T10:00:00Z"}],"documents":[
            {"type":"document","id":"$PAGE","name":"index","title":"Home of $name","filesize":1,"modtime":"2026-12-22T10:00:00Z"}]}"""
        val repository = repository()
        listOf(wikiB to serverB, wikiA to serverA).forEach { (wiki, server) ->
            server.answer = { request ->
                when {
                    request.startsWith("GET /section/") -> 200 to treeOf(wiki.name)
                    "pic" in request -> 200 to "image of ${wiki.name}"
                    else -> answerOf(request)
                }
            }
            configs.selectBackendConfig(wiki)
            runBlocking { withTimeout(10_000) { repository.sectionStore.fresh("root") } }
        }
        val editor = current()
        configs.selectBackendConfig(wikiB)
        val treeOfB = WikiTree(assertNotNull(repository.storedTree(current())))
        serverB.received.clear()
        val printPage = PrintPageUseCase(
            context = context,
            loadWikiTree = LoadWikiTreeUseCase(repository),
            pendingFiles = PendingFiles(emptyFlow(), { error("no file") }, emptyFlow(), emptyFlow(), { error("not read") }, CoroutineScope(Dispatchers.IO)),
            wikis = wikis,
            dataRepository = repository,
            previewFileCache = PreviewFileCache(download = { error("not of the selected wiki") }, currentFiles = { error("not the selected wiki") }),
            modelCache = ModelCache(),
        )

        val outcome = runBlocking { withTimeout(10_000) { printPage(PAGE, editorWiki = editor, tree = treeOfB, liveText = "text of A") } }

        val page = assertIs<PrintPageUseCase.Outcome.Ready>(outcome).page
        assertEquals("Home of A", page.title)
        assertEquals("image of A", page.resourceLoader.load("pic.png")?.data?.readBytes()?.decodeToString())
        assertTrue(serverB.received.isEmpty(), "B gets nothing: ${serverB.received}")
        page.close()
    }

    /** a local copy with edits the server does not have */
    private fun copyWithEdits(wiki: BoundWiki) {
        val document = Document()
        document.startTransaction().use { tx ->
            val content = tx.set(ObjectId.ROOT, AutomergeTextDocument.CONTENT_KEY, ObjectType.TEXT)
            tx.spliceText(content, 0, 0, "edits in ${wiki.backend.name}")
            tx.commit()
        }
        val automerge = AutomergeTextDocument.fromDocument(document)
        val copy = StoredDocument(
            documentState = automerge.save(), actorId = "0".repeat(32), epoch = "epoch-${wiki.backend.name}", serverHeads = emptyList(),
            heads = automerge.headsHex, origin = wiki.owner.origin,
        )
        wiki.documents.save(PAGE, copy)
    }

    private fun copiesIn(wiki: BackendConfig): List<String> {
        configs.selectBackendConfig(wiki)
        return current().documents.ids()
    }

    private fun copiesInBoth() = listOf(wikiB, wikiA).forEach {
        configs.selectBackendConfig(it)
        copyWithEdits(current())
    }

    private fun answerContent(server: TestHttpServer, text: String) = during(server, "GET /document/$PAGE/content", 200 to text) {
        configs.selectBackendConfig(wikiB)
    }

    @Test
    fun `the home page of one wiki is not kept as that of the wiki selected meanwhile`() {
        storeTrees()
        answerContent(serverA, "home of A")
        val page = DocumentData(entityId = 0, id = PAGE, name = "index", filesize = 1, modtime = Date(5), content = null, isOfflineAvailable = false)

        val shown = runBlocking { LoadHomePageUseCase(scope.documents, wikis).fresh(page) }

        assertNull(shown, "the dashboard shows B by now")
        assertNull(offlineTextIn(wikiB))
        assertEquals("home of A", offlineTextIn(wikiA))
    }

    @Test
    fun `the pinned pages of one wiki are kept offline in that wiki only`() {
        storeTrees()
        answerContent(serverA, "pinned in A")
        val pin = PinModel(
            documentId = PAGE, path = "index.md", name = "index", pinnedAt = Date(5),
            pinnedBy = FeedAuthorModel(accountId = "a", username = "anna", displayName = "Anna", color = "#1971c2"),
        )

        runBlocking {
            LoadDashboardUseCase(LoadFeedUseCase(ServerFeatures(FakeAuthBackends(), authRepository)))
                .keepOffline(current(), PinsModel(personal = listOf(pin))) { false }
        }

        assertNull(offlineTextIn(wikiB))
        assertEquals("pinned in A", offlineTextIn(wikiA))
    }

    private fun dashboard(): DashboardViewModel {
        val backendManager = BackendManager(configs)
        val currentConfig = GetCurrentBackendConfigUseCase(backendManager)
        val currentConfigFlow = GetCurrentBackendConfigFlowUseCase(backendManager)
        val backends = DefaultAuthBackends(configs, LoginHintStore(context))
        val owners = UploadOwners(currentConfig, authRepository, scope)
        val notices = UploadsModule.provideReplaceNoticeStore(ReplaceNoticePersistenceManager(scope.database))
        val client = selectedClient()
        val background = CoroutineScope(Dispatchers.IO + Job()).also { backgroundWork = it }
        val requests = MainNavigationRequests()
        return DashboardViewModel(
            context = context,
            getCurrentBackendConfigFlowUseCase = currentConfigFlow,
            serverEvents = ServerEvents({ emptyFlow() }, { _, _ -> emptyFlow() }, { emptyFlow() }, { emptyFlow() }, { 0 }, background),
            authRepository = authRepository,
            dashboardStore = DashboardStore(context),
            feedFilterStore = FeedFilterStore(InMemoryKeyValues()),
            syncStatusStore = SyncStatusStore(context),
            loadDashboardUseCase = LoadDashboardUseCase(LoadFeedUseCase(ServerFeatures(backends, authRepository))),
            loadHomePageUseCase = LoadHomePageUseCase(scope.documents, wikis),
            setPinUseCase = SetPinUseCase(client),
            familyPinPermission = FamilyPinPermission(authRepository, backends),
            wikiTreeHolder = WikiTreeHolder(repository()),
            boundWikis = wikis,
            wikiScope = scope,
            externalLinkOpener = ExternalLinkOpener(ChromeCustomTabManager(context, ThemeHelper(context)), context),
            mainNavigationRequests = requests,
            notificationPermission = NotificationPermission(context),
            preferencesHolder = preferences(ResourceStore(scope) { error("no settings needed") }),
            observeProfileBadgeUseCase = ObserveProfileBadgeUseCase(currentConfigFlow, OwnAccounts(backends, authRepository), requests),
            editorResources = EditorResources(
                client, scope.documents, PreviewFileCache(download = { error("no download") }, currentFiles = { error("no files") }),
                ModelStills({ null }, ModelCache(), background) { 0 },
            ),
            observeUploadsBadge = ObserveUploadsBadgeUseCase(
                ownFiles("unused"), OtherAccountsFiles(currentConfig, currentConfigFlow, authRepository, owners, scope, wikis),
                QueuedDeleteActions(UploadsModule.provideQueuedDeleteStore(QueuedDeletePersistenceManager(scope.database))) { null },
                ReplaceNoticeActions(notices, owner = { null }, wikiOf = { null }, onStaged = {}),
                localPages = flowOf(emptyList()),
            ),
        )
    }

    private fun pinOf(name: String) = PinModel(
        documentId = PAGE, path = "$name.md", name = name, pinnedAt = Date(5),
        pinnedBy = FeedAuthorModel(accountId = "a", username = "anna", displayName = "Anna", color = "#1971c2"),
    )

    /** what anna saw last on wiki A: her pin, a change and the home page */
    private fun storeDashboardOfAnna() {
        storeTrees()
        runBlocking { current().pages.saveText(PAGE, "home of anna") }
        DashboardStore(context).save(
            wikiA.id, "anna",
            DashboardSnapshotModel(
                pins = PinsModel(family = listOf(pinOf("family")), personal = listOf(pinOf("private"))),
                feed = FeedPageModel(entries = listOf(FeedEntryModel(id = "1", time = Date(5), kind = FeedKind.EDITED, itemType = "document", path = "private.md"))),
            ),
        )
    }

    /** Regression: ben saw the pins, the feed and the home page of anna until the server answered him */
    @Test
    fun `the dashboard shows nothing of the account before, also without a connection`() {
        storeDashboardOfAnna()
        serverA.answer = { 503 to "" }
        val dashboard = dashboard()
        val state = { dashboard.uiState.value }
        awaitOnMain("the dashboard of anna") { state().personalPins.isNotEmpty() && state().homePage is DashboardViewModel.HomePageState.Shown }

        signIn(wikiA, "ben")
        scope.refresh()

        awaitOnMain("the end of the refresh for ben") { state().lastSyncFailed && state().personalPins.isEmpty() }
        assertEquals(emptyList(), state().familyPins)
        assertEquals(emptyList(), state().feed)
        assertNull(state().homePage)

        signIn(wikiA, "anna")
        scope.refresh()
        awaitOnMain("the dashboard of anna again") { state().personalPins == listOf(pinOf("private")) && state().homePage is DashboardViewModel.HomePageState.Shown }
    }

    @Test
    fun `an answer for the account before does not come into the dashboard of the new one`() {
        storeDashboardOfAnna()
        val answered = CountDownLatch(1)
        serverA.answer = { request -> if (request.startsWith("GET /pins/")) answered.await(10, TimeUnit.SECONDS).let { 200 to PINS_OF_ANNA } else 503 to "" }
        val dashboard = dashboard()
        val state = { dashboard.uiState.value }
        awaitOnMain("the request for anna") { serverA.received.any { "/pins/" in it.first } && state().personalPins.isNotEmpty() }

        serverA.answer = { 503 to "" }
        signIn(wikiA, "ben")
        scope.refresh()
        answered.countDown()

        awaitOnMain("the end of the refresh for ben") { state().lastSyncFailed }
        repeat(20) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertEquals(emptyList(), state().personalPins)
        assertEquals(emptyList(), state().feed)
    }

    @Test
    fun `an editor that is still open saves into its own wiki`() {
        storeTrees()
        val opened = current()
        configs.selectBackendConfig(wikiB)

        runBlocking {
            opened.pages.saveEditorState(PAGE, "typed in A", selection = 3)
            opened.pages.saveSplitRatio(PAGE, 0.3f)
        }

        assertNull(offlineTextIn(wikiB))
        assertNull(runBlocking { current().pages.splitRatio(PAGE) })
        assertEquals("typed in A", offlineTextIn(wikiA))
        assertEquals(0.3f, runBlocking { current().pages.splitRatio(PAGE) })
    }

    private fun selectedClient(selected: () -> BackendConfig? = { scope.selected()?.backend }) =
        createSelectedBackendRestClient(selected, authRepository)

    @Test
    fun `a late rejection by one wiki signs nobody out of the wiki selected meanwhile`() {
        configs.selectBackendConfig(wikiA)
        during(serverA, "GET", 401 to "") { configs.selectBackendConfig(wikiB) }

        runBlocking { selectedClient().getPins() }

        assertNotNull(authRepository.session(wikiB.id))
        assertNull(authRepository.session(wikiA.id))
    }

    @Test
    fun `a request goes with the session of the server it goes to, also when another one is selected meanwhile`() {
        configs.selectBackendConfig(wikiA)
        val client = selectedClient { scope.selected()!!.backend.also { configs.selectBackendConfig(wikiB) } }

        runBlocking { client.getPins() }

        assertEquals(listOf<String?>("Bearer anna-A"), serverA.received.map { it.second })
        assertTrue(serverB.received.isEmpty())
    }

    @Test
    fun `a late rejection of an old session keeps the new one of the same account`() {
        configs.selectBackendConfig(wikiA)
        listOf(selectedClient(), current().client).forEach { client ->
            signIn(wikiA, "anna")
            during(serverA, "GET", 401 to "") { tokens.put(wikiA.id, AuthSession(token = "new", expiresAt = null, username = "anna")) }

            runBlocking { client.getPins() }

            assertEquals("new", authRepository.session(wikiA.id)?.token)
        }
    }

    @Test
    fun `after a sign-out nothing more is sent with the old session, and the delete stays queued for the account`() {
        configs.selectBackendConfig(wikiA)
        queue("in-a")
        during(serverA, "GET") {
            runBlocking { authRepository.forget(wikiA.id) }
            scope.refresh()
        }

        runBlocking { UploadsModule.provideSendQueuedDeletes(wikis).run() }

        assertEquals(1, serverA.received.size, "only the request that was on its way: ${serverA.received}")
        signIn(wikiA, "anna")
        assertEquals(listOf("in-a"), deletesOf(wikiA))
        val queued = current().deletes.store.ofOwner(current().owner).single()
        assertEquals(QueuedDeleteState.Queued, queued.state)
    }

    @Test
    fun `a page opened before signing in uses the session afterwards, but only that of its own account`() {
        configs.selectBackendConfig(wikiA)
        tokens.remove(wikiA.id)
        scope.refresh()
        val opened = current()

        runBlocking { opened.client.getPins() }
        signIn(wikiA, "ben")
        val refused = runBlocking { opened.client.getPins() }
        signIn(wikiA, "anna")
        runBlocking { opened.client.getPins() }

        assertEquals("anna", opened.owner.account, "the data on the device is Anna's")
        assertNotNull(refused.component2())
        assertEquals(listOf(null, "Bearer anna-A"), serverA.received.map { it.second })
    }

    @Test
    fun `after a sign-out no file is registered with the old session, and it stays staged for the account`() {
        configs.selectBackendConfig(wikiA)
        stage("in-a")
        val job = CoroutineScope(Dispatchers.IO + Job())
        val owner = current().owner
        val registrations = PendingRegistrations(
            targetOf = { wikis.of(it)?.uploads }, scope = job,
            // asked right before the request
            device = { tokens.remove(wikiA.id); null },
        )

        runBlocking { withTimeout(10_000) { registrations.awaitRegistered(owner) } }
        job.cancel()

        assertTrue(serverA.received.isEmpty())
        signIn(wikiA, "anna")
        assertEquals(StagedState.Staged, current().uploads.store.get("in-a")!!.state)
    }

    @Test
    fun `files added in an open page go to the wiki of the page, not to the selected one`() {
        configs.selectBackendConfig(wikiA)
        val opened = current()
        copyWithEdits(opened)
        val actorId = opened.documents.load(PAGE)!!.actorId
        configs.selectBackendConfig(wikiB)
        val stageFiles = StageFilesUseCase(
            source = object : UploadSource {
                override fun name(uri: Uri) = uri.lastPathSegment!!
                override fun open(uri: Uri) = "photo".byteInputStream()
                override fun mimeType(uri: Uri): String? = null
                override fun size(uri: Uri): Long? = null
                override fun onStaged(uri: Uri) = Unit
            },
            reservedPaths = { api -> api.listReservations().component1()?.mapNotNullTo(mutableSetOf()) { it.path } },
            onStaged = {},
        )

        val target = StageTarget("", emptyList(), LinkSource(PAGE, "index.md"))
        val result = runBlocking { stageFiles(opened, target, listOf(Uri.parse("content://files/plan.pdf"))) }

        assertNull(result.failure)
        assertTrue(serverB.received.isEmpty(), "the names others use are those on the server of the page")
        assertEquals(emptyList(), current().stagedFiles())
        configs.selectBackendConfig(wikiA)
        val staged = current().stagedFiles().single()
        assertEquals(opened.owner, staged.owner)
        assertEquals(actorId, staged.documents.single().actorId)
    }

    private fun <W : ListenableWorker> run(type: Class<W>, create: (Context, WorkerParameters) -> W): ListenableWorker.Result = runBlocking {
        val worker = TestListenableWorkerBuilder.from(context, type)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                    create(appContext, workerParameters)
            }).build() as CoroutineWorker
        withTimeout(10_000) { worker.doWork() }
    }

    private fun preferences(resourceStore: ResourceStore): KutePreferencesHolder = KutePreferencesHolder(
        context, IconHandler().also { it.context = context }, DefaultKutePreferenceDataProvider(context),
        current().pages.sections, EventBusManager(), { resourceStore },
    )

    @Test
    fun `the offline sync of one wiki stores nothing in the wiki selected meanwhile`() {
        storeTrees()
        answerContent(serverA, "synced from A")
        val inner = serverA.answer
        serverA.answer = { request -> if (request.startsWith("GET /section/")) 200 to tree("A") else inner(request) }
        val preferences = preferences(ResourceStore(scope) { error("no settings needed") })

        run(OfflineSyncWorker::class.java) { appContext, parameters -> OfflineSyncWorker(appContext, parameters, repository(), wikis, preferences) }

        assertTrue(serverB.received.isEmpty())
        assertNull(offlineTextIn(wikiB))
        assertEquals("synced from A", offlineTextIn(wikiA))
    }

    @Test
    fun `the offline sync keeps the stored text of a page that is edited while it runs`() {
        storeTrees()
        val wiki = current()
        runBlocking { wiki.pages.saveText(PAGE, "edits in A") }
        serverA.answer = { request ->
            if (request.startsWith("GET /section/")) 200 to tree("A") else {
                copyWithEdits(wiki)
                200 to "synced from A"
            }
        }
        val preferences = preferences(ResourceStore(scope) { error("no settings needed") })

        run(OfflineSyncWorker::class.java) { appContext, parameters -> OfflineSyncWorker(appContext, parameters, repository(), wikis, preferences) }

        assertTrue(serverA.received.any { (path, _) -> "/document/$PAGE/content" in path })
        assertEquals("edits in A", offlineTextIn(wikiA))
    }

    @Test
    fun `the files one wiki links to are not prefetched from or for the wiki selected meanwhile`() {
        configs.selectBackendConfig(wikiB)
        configs.selectBackendConfig(wikiA)
        lateinit var preferences: KutePreferencesHolder
        val resourceStore = ResourceStore(scope) { preferences }
        preferences = preferences(resourceStore)
        val linked = """{"resources":[{"id":"r1","name":"a.jpg","kind":"image","filesize":5,"modtime":"2026-12-22T10:00:00Z","pages":1}]}"""
        val files = { request: String -> if (request.startsWith("GET /references/resources/")) 200 to linked else 200 to "bytes" }
        serverB.answer = files
        serverA.answer = { request -> files(request).also { configs.selectBackendConfig(wikiB) } }
        val wikis = BoundWikis(
            scope, { backend, session, account -> createBoundRestClient(backend, session, account, authRepository) }, resourceStore,
            { PreviewFileCache(download = { error("no download") }, currentFiles = { error("no files") }) },
        )

        fun prefetch() = run(PrefetchResourcesWorker::class.java) { appContext, parameters ->
            PrefetchResourcesWorker(appContext, parameters, resourceStore, wikis, preferences)
        }
        val modtime = Date.from(Instant.parse("2026-12-22T10:00:00Z"))
        val original = ResourceVariant.Original("a.jpg")

        prefetch()

        assertEquals(1, serverA.received.size, "only the list: the user looks at B now")
        assertTrue(serverB.received.isEmpty())
        assertFalse(resourceStore.current().has("r1", modtime, original))

        configs.selectBackendConfig(wikiA)
        serverA.answer = files
        prefetch()
        assertTrue(resourceStore.current().has("r1", modtime, original))
        assertTrue(serverB.received.isEmpty())
    }

    private fun syncedDocuments(job: CoroutineScope): SyncedDocumentFactory {
        val owners = UploadOwners(GetCurrentBackendConfigUseCase(BackendManager(configs)), authRepository, scope)
        val store = UploadsModule.provideStagedUploadStore(StagedUploadPersistenceManager(scope.database), scope)
        return SyncedDocumentFactory(
            authRepository,
            PendingRegistrations(targetOf = { wikis.of(it)?.uploads }, scope = job, device = { null }),
            StagedFilesScheduler(
                store = store, owner = { null },
                work = object : UploadWork {
                    override suspend fun request() = Unit
                    override fun ensure() = Unit
                    override fun requestAfter(delayMs: Long) = Unit
                    override suspend fun endRun(id: UUID) = false
                },
                resetGate = {}, retriggers = emptyFlow(), reservationsChanged = emptyFlow(), listReservations = { Result.success(emptyList()) },
            ),
            owners,
        )
    }

    @Test
    fun `a page opened in one wiki connects with its own server, session and copy after a switch`() {
        copiesInBoth()
        val opened = current()
        configs.selectBackendConfig(wikiB)
        serverA.answer = { 401 to "" }
        val job = CoroutineScope(Dispatchers.IO + Job())

        val document = syncedDocuments(job).create(opened, PAGE, object : AutomergeDocumentSyncManager.Listener {})
        assertEquals("edits in A", document.text)
        document.connect()
        runBlocking { withTimeout(10_000) { while (serverA.received.isEmpty()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } } }
        document.shutdown()
        job.cancel()

        assertEquals("Bearer anna-A", serverA.received.first().second)
        assertTrue(serverB.received.isEmpty())
    }

    private class PageEditor : OpenDocuments.Holder {
        override val isEditor get() = true
        override suspend fun letGo() = Unit
        override fun onFree() = Unit
    }

    /** @param whileUploading runs while the server does not answer the background upload of the page */
    private fun uploadInBackground(whileUploading: (open: OpenDocuments, copy: CopyOfPage, job: CoroutineScope, run: Deferred<UploadUnsyncedChanges.Result>) -> Unit) {
        configs.selectBackendConfig(wikiA)
        copyWithEdits(current())
        val answers = CountDownLatch(1)
        serverA.answer = { answers.await(20, TimeUnit.SECONDS); 500 to "" }
        val open = OpenDocuments()
        val job = CoroutineScope(Dispatchers.IO + Job())
        val tooLarge = TooLargeCopies()
        val upload = UploadUnsyncedChanges(wikis, PendingUploads(scope.documents, open, tooLarge), syncedDocuments(job), tooLarge, open)
        val run = job.async { upload() }
        try {
            awaitOnMain("the upload connects") { serverA.received.isNotEmpty() }
            whileUploading(open, CopyOfPage(current().documents, PAGE), job, run)
        } finally {
            answers.countDown()
            job.cancel()
        }
    }

    @Test
    fun `an editor that opens a page ends its background upload first, and the upload goes on with the others`() =
        uploadInBackground { open, copy, job, run ->
            val editor = PageEditor()
            val taken = job.async { open.take(editor, copy, insist = false) }
            awaitOnMain("the editor gets the page") { taken.isCompleted && run.isCompleted }
            assertTrue(runBlocking { taken.await() })
            assertEquals(UploadUnsyncedChanges.Result.Finished, runBlocking { run.await() })
            assertTrue(open.has(editor, copy))
        }

    @Test
    fun `a background upload that is stopped keeps the page until it wrote its copy`() = uploadInBackground { open, copy, job, run ->
        run.cancel()
        val taken = job.async { open.take(PageEditor(), copy, insist = true) }
        Thread.sleep(300)
        // it writes on the main thread, which did not run since
        assertFalse(taken.isCompleted)
        awaitOnMain("the editor gets the page") { taken.isCompleted }
    }

    private fun ownFiles(newId: String): OwnStagedFiles = OwnStagedFiles(
        store = UploadsModule.provideStagedUploadStore(StagedUploadPersistenceManager(scope.database), scope),
        owner = { wikis.current()?.owner },
        onRestaged = {},
        target = { wikis.current()?.uploads },
        // asked after the file was read
        newReservationId = { configs.selectBackendConfig(wikiB); newId },
    )

    @Test
    fun `trying a rejected file again stays in its wiki after a switch`() {
        configs.selectBackendConfig(wikiB)
        stage("same-id")
        configs.selectBackendConfig(wikiA)
        stage("same-id")
        current().uploads.store.update("same-id") { it.copy(state = StagedState.Rejected, reason = ReservationReason.CHANGED) }

        runBlocking { ownFiles("new-id").retry("same-id") }

        assertTrue(serverB.received.isEmpty(), "the reservation is given up on its own server")
        assertEquals(listOf<String?>("Bearer anna-A"), serverA.received.map { it.second })
        assertEquals(listOf("same-id"), current().stagedFiles().map { it.reservationId })
        configs.selectBackendConfig(wikiA)
        assertEquals(listOf("new-id" to StagedState.Staged), current().stagedFiles().map { it.reservationId to it.state })
    }

    @Test
    fun `discarding a file cancels it on its own server after a switch`() {
        configs.selectBackendConfig(wikiB)
        stage("same-id")
        configs.selectBackendConfig(wikiA)
        stage("same-id")
        val own = current().uploads
        val files = OwnStagedFiles(
            store = own.store, owner = { own.owner }, onRestaged = {},
            // the user selects B right after the tap
            target = { wikis.current()?.uploads.also { configs.selectBackendConfig(wikiB) } },
        )

        runBlocking { files.discard("same-id") }

        assertTrue(serverB.received.isEmpty())
        assertEquals(1, serverA.received.size)
        assertEquals(1, current().stagedFiles().size)
        configs.selectBackendConfig(wikiA)
        assertEquals(emptyList(), current().stagedFiles())
    }

    @Test
    fun `what became of a new version is told in its own wiki after a switch`() {
        configs.selectBackendConfig(wikiB)
        configs.selectBackendConfig(wikiA)
        val own = current()
        val bytes = own.uploads.store.write("mine".byteInputStream())
        val upload = StagedUpload(
            reservationId = "new", owner = own.owner, path = "beet.png", sha256 = bytes.blob.sha256, size = bytes.blob.size, mimeType = "image/png",
            replace = ReplaceTarget("r1", "base"),
        )
        own.uploads.store.add(upload, bytes)
        val done = """{"results":[{"reservationId":"new","state":"done","path":"beet-2.png","id":"new","keptBoth":
            {"id":"r1","path":"beet.png","sha256":"theirs","size":3,"modtime":"2026-12-22T10:00:00Z"}}]}"""
        during(serverA, "POST /reservations/", 200 to done) { configs.selectBackendConfig(wikiB) }
        val landed = ResourceModel(type = "resource", id = "new", name = "beet-2.png", path = "beet-2.png", filesize = 4, modtime = Date(8))

        runBlocking { own.uploads.completion.complete(upload, landed, justCreated = false) }

        assertTrue(serverB.received.isEmpty())
        assertEquals(emptyList(), runBlocking { current().replaces.notices.changes.first() })
        configs.selectBackendConfig(wikiA)
        assertEquals("theirs", runBlocking { current().replaces.notices.changes.first() }.single().other?.sha256)
        assertEquals(emptyList(), current().stagedFiles())
    }

    @Test
    fun `the copies with edits of a wiki are known before its uploads are asked for`() {
        configs.selectBackendConfig(wikiB)
        copyWithEdits(current())
        val copy = assertNotNull(current().documents.load(PAGE))
        val copiesOfB = context.filesDir.listFiles { file -> file.name.startsWith("automerge") && !file.listFiles().isNullOrEmpty() }!!.single()
        configs.selectBackendConfig(wikiA)
        // like a copy from before the app started: only reading the files finds it
        FileDocumentStore(copiesOfB).save("from-before", copy)
        val known = CopyOnWriteArrayList<Set<String>>()
        val job = CoroutineScope(Dispatchers.Unconfined + Job())
        job.launch { scope.copiesScanned.collect { known += scope.selected()!!.documents.unsyncedIds.value } }

        configs.selectBackendConfig(wikiB)

        // the scan of A may end only now, and tell nothing about B
        val all = setOf(PAGE, "from-before")
        val complete = runBlocking { withTimeoutOrNull(10_000) { while (all !in known) delay(10) } } != null
        job.cancel()
        assertTrue(complete, "known after the scans: $known")
    }

    @Test
    fun `selecting a wiki starts its queued deletes, also with the ids of the wiki before`() {
        queueInBoth()
        val requests = Channel<Unit>(Channel.UNLIMITED)
        val work = object : DeleteWork {
            override suspend fun request() { requests.send(Unit) }
            override fun requestAt(time: Long) = Unit
            override suspend fun endRun(id: UUID) = false
        }
        val scheduler = UploadsModule.provideQueuedDeletesScheduler(
            store = UploadsModule.provideQueuedDeleteStore(QueuedDeletePersistenceManager(scope.database)),
            owners = UploadOwners(GetCurrentBackendConfigUseCase(BackendManager(configs)), authRepository, scope),
            work = work,
            networkManager = NetworkManager(
                context.getSystemService(ConnectivityManager::class.java), context.getSystemService(WifiManager::class.java),
            ),
            authRepository = authRepository,
            wikiScope = scope,
        )
        val job = CoroutineScope(Dispatchers.IO + Job())
        try {
            scheduler.start(job)
            runBlocking {
                withTimeout(10_000) { requests.receive() }
                // the starting requests are over
                while (withTimeoutOrNull(500) { requests.receive() } != null) delay(1)

                configs.selectBackendConfig(wikiB)

                assertNotNull(withTimeoutOrNull(5_000) { requests.receive() }, "B's delete waits")
            }
        } finally {
            job.cancel()
        }
    }

    private companion object {
        /** the id of the page both wikis have */
        const val PAGE = "page"

        const val PINS_OF_ANNA = """{"family":[],"personal":[{"documentId":"page","path":"late.md","name":"late","pinnedAt":"2026-12-22T10:00:00Z",
            "pinnedBy":{"accountId":"a","username":"anna","displayName":"Anna","color":"#1971c2"}}]}"""
    }

    @Test
    fun `another server or account is another selection, the same one again is not`() {
        configs.selectBackendConfig(wikiA)
        val inA = scope.selection.value
        configs.selectBackendConfig(wikiA)
        scope.refresh()
        assertEquals(inA, scope.selection.value)
        assertFalse(current().ref.isLeft(scope.selection.value))
        val refA = current().ref

        configs.selectBackendConfig(wikiB)
        assertTrue(refA.isLeft(scope.selection.value))

        configs.selectBackendConfig(wikiA)
        assertEquals(inA.scope, scope.selection.value.scope)
        assertTrue(refA.isLeft(scope.selection.value), "its pages were closed meanwhile")

        val ofAnna = current().ref
        signIn(wikiA, "ben")
        scope.refresh()
        assertTrue(ofAnna.isLeft(scope.selection.value))
        assertFalse(current().ref.isLeft(scope.selection.value))
    }
}
