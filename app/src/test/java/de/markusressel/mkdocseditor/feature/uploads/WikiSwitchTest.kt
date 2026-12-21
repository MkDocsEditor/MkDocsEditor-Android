package de.markusressel.mkdocseditor.feature.uploads

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import androidx.test.core.app.ApplicationProvider
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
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
import de.markusressel.mkdocseditor.data.persistence.ResourcePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.SectionPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.entity.MyObjectBox
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfigRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendServerConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.BackendManager
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigUseCase
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.TestHttpServer
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.createBoundRestClient
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewFileCache
import de.markusressel.mkdocseditor.feature.filebrowser.data.DataFactory
import de.markusressel.mkdocseditor.feature.filebrowser.data.DataRepository
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.di.UploadsModule
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.QueueDelete
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadOwners
import de.markusressel.mkdocseditor.network.NetworkManager
import de.markusressel.mkdocseditor.service.DeleteWork
import de.markusressel.mkdocseditor.storage.ResourceStore
import de.markusressel.mkdocsrestclient.DummyMkDocsRestClient
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.section.SectionModel
import io.objectbox.BoxStore
import java.io.File
import java.util.Date
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mobilenativefoundation.store.store5.impl.extensions.fresh
import org.robolectric.annotation.Config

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
            { backend, session -> createBoundRestClient(backend, session, authRepository) },
            ResourceStore(scope) { error("no settings needed") },
            PreviewFileCache(download = { error("no download") }, currentFiles = { error("no files") }),
        )
        listOf(serverA, serverB).forEach { server -> server.answer = { answerOf(it) } }
    }

    @After
    fun tearDown() {
        serverA.stop()
        serverB.stop()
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

    /** runs [block] once, while [server] works on the first request that starts with [method] */
    private fun during(server: TestHttpServer, method: String, block: () -> Unit) {
        var done = false
        server.answer = { request ->
            if (request.startsWith(method) && !done) {
                done = true
                block()
            }
            answerOf(request)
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

        assertEquals(listOf("Bearer anna-A", "Bearer anna-A"), serverA.received.map { it.second })
        assertEquals(listOf("of-ben"), deletesOf(wikiA))
        signIn(wikiA, "anna")
        assertEquals(emptyList(), deletesOf(wikiA))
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

    @Test
    fun `the tree of the wiki before never replaces the one of the wiki selected meanwhile`() {
        configs.selectBackendConfig(wikiB)
        configs.selectBackendConfig(wikiA)
        var requests = 0
        val client = object : IMkDocsRestClient by DummyMkDocsRestClient() {
            override suspend fun getItemTree(): Result<SectionModel, FuelError> {
                val name = scope.selected()!!.backend.name
                // the user selects B while the answer of A is on its way
                if (requests++ == 0) configs.selectBackendConfig(wikiB)
                return Result.success(SectionModel(id = "root", name = name, subsections = emptyList(), documents = emptyList(), resources = emptyList()))
            }
        }
        val database = scope.database
        val documents = DocumentPersistenceManager(database)
        val contents = DocumentContentPersistenceManager(database, documents)
        val layouts = DocumentLayoutPersistenceManager(database)
        val resources = ResourcePersistenceManager(database)
        val repository = DataRepository(
            client, SectionPersistenceManager(database, documents, contents, resources, layouts), documents, contents, layouts, resources,
            DataFactory(ResourceStore(scope) { error("no settings needed") }),
        )

        assertEquals("B", runBlocking { withTimeout(10_000) { repository.sectionStore.fresh("root") } }.name)
        assertEquals(2, requests)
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
}
