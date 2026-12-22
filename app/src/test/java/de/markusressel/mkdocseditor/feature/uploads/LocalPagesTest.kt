package de.markusressel.mkdocseditor.feature.uploads

import java.net.SocketTimeoutException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.net.ConnectException
import com.github.kittinunf.fuel.core.FuelError
import de.markusressel.mkdocseditor.feature.uploads.domain.CompleteStagedUpload
import de.markusressel.mkdocseditor.feature.uploads.domain.UnreadableCopy
import com.squareup.moshi.Moshi
import de.markusressel.mkdocseditor.data.persistence.SentItemPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.StagedPagePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.data.persistence.entity.DocumentEntity
import de.markusressel.mkdocseditor.data.persistence.entity.MyObjectBox
import de.markusressel.mkdocseditor.data.persistence.entity.SectionEntity
import de.markusressel.mkdocseditor.feature.uploads.data.PageKind
import de.markusressel.mkdocseditor.feature.uploads.data.PageState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.data.SentItem
import de.markusressel.mkdocseditor.feature.uploads.data.SentItemStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPageStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.DiscardOutcome
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPageState
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPages
import de.markusressel.mkdocseditor.feature.uploads.domain.OwnStagedFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.PageStore
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.SendStagedFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadTarget
import de.markusressel.mkdocseditor.feature.uploads.domain.discardLocal
import de.markusressel.mkdocseditor.feature.uploads.domain.isMissingFolder
import de.markusressel.mkdocseditor.feature.uploads.domain.localState
import de.markusressel.mkdocseditor.feature.uploads.domain.needsAttention
import de.markusressel.mkdocseditor.feature.uploads.domain.showsOnUploads
import de.markusressel.mkdocsrestclient.reservation.ReservationItemModel
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import de.markusressel.mkdocsrestclient.reservation.ReservationResultModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.withFormer
import de.markusressel.mkdocsrestclient.sync.automerge.randomActorId
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import de.markusressel.mkdocsrestclient.sync.automerge.FileDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.KeptText
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.PageAdoption
import de.markusressel.mkdocsrestclient.sync.automerge.StoredDocument
import de.markusressel.mkdocsrestclient.sync.automerge.hexToBytes
import de.markusressel.mkdocsrestclient.sync.automerge.newStoredPage
import io.objectbox.BoxStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

/** [LocalPages] on a real database and real copies, with the server answering through [FakeReservationApi] */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalPagesTest {

    private val anna = UploadOwner("wiki:443", "anna")
    private lateinit var directory: File
    private lateinit var boxStore: BoxStore
    private lateinit var pages: PageStore
    private lateinit var records: StagedPageStore
    private lateinit var sentItems: SentItemStore
    private lateinit var files: FileDocumentStore
    private lateinit var copies: FailingStore
    private lateinit var local: LocalPages
    private val uploads = FakeStagedUploadStore()
    private val api = FakeReservationApi()
    private var now = 1_000L
        set(value) {
            field = value
            ticks = value
        }

    /** the time since the start of the device, which goes on with [now] unless a test sets the clock */
    private var ticks = 1_000L
    private var ids = 0
    private val scope = CoroutineScope(Dispatchers.IO)

    /** the copies on disk; the disk can be full */
    private class FailingStore(private val files: FileDocumentStore) : LocalDocumentStore by files {
        var full = false

        /** how often reading a copy still fails */
        var unreadable = 0

        /** runs once, right before a copy is removed */
        var onDiscard: (() -> Unit)? = null

        /** the app ends at the kept text with this number */
        var endsAtKeptText = 0

        /** runs before each reading of a copy */
        var onLoad: (() -> Unit)? = null

        /** the pages whose copies were read */
        val loads = mutableListOf<String>()

        override fun load(documentId: String): StoredDocument? {
            onLoad?.invoke()
            loads += documentId
            if (unreadable > 0) {
                unreadable--
                throw IOException("Too many open files")
            }
            return files.load(documentId)
        }

        override fun discard(documentId: String) {
            onDiscard?.invoke()
            files.discard(documentId)
        }

        override fun keepText(text: KeptText) {
            if (endsAtKeptText > 0 && --endsAtKeptText == 0) throw IOException("killed")
            files.keepText(text)
        }

        override fun save(documentId: String, document: StoredDocument) {
            if (full) throw IOException("No space left on device")
            files.save(documentId, document)
        }

        override fun adopt(documentId: String, adoption: PageAdoption): StoredDocument? {
            if (full) throw IOException("No space left on device")
            return files.adopt(documentId, adoption)
        }

        override fun create(documentId: String, text: String, origin: String?) = save(documentId, newStoredPage(documentId, text, origin))
    }

    @BeforeEach
    fun open() {
        directory = Files.createTempDirectory("local-pages-test").toFile()
        boxStore = MyObjectBox.builder().directory(File(directory, "db")).build()
        restart()
        local.storeTree(tree(), requestedAt = now)
    }

    @AfterEach
    fun close() {
        scope.cancel()
        boxStore.close()
        uploads.close()
        directory.deleteRecursively()
    }

    /** everything in memory is gone, as after the end of the app */
    private fun restart() {
        pages = PageStore(boxStore)
        records = StagedPageStore(StagedPagePersistenceManager(WikiDatabase(boxStore)), Moshi.Builder().build())
        sentItems = SentItemStore(SentItemPersistenceManager(WikiDatabase(boxStore)), Moshi.Builder().build())
        files = FileDocumentStore(File(directory, "copies")).also { it.scanUnsynced() }
        copies = FailingStore(files)
        local = LocalPages(anna, records, pages, copies, uploads, sentItems, newId = { "new-${++ids}" }, clock = { now }, ticks = { ticks })
    }

    /** the tree of the server: a page and the folder "garten" with a page, and what [more] adds to the folder */
    private fun tree(folder: String? = "garten", vararg more: String): SectionEntity {
        val root = SectionEntity(id = "root", name = "docs")
        root.documents.add(DocumentEntity(id = "home", name = "index"))
        if (folder != null) root.subsections.add(SectionEntity(id = "s-garten", name = folder).apply {
            documents.add(DocumentEntity(id = "beet", name = "beet"))
            more.forEach { documents.add(DocumentEntity(id = it, name = it)) }
        })
        return root
    }

    /** the stored tree as paths, folders end with a slash */
    private fun storedTree(): Set<String> = pages.sections.readTree("root") { root ->
        buildSet {
            fun add(section: SectionEntity, path: String) {
                section.documents.forEach { add(path + it.name) }
                section.subsections.forEach { child ->
                    add("$path${child.name}/")
                    add(child, "$path${child.name}/")
                }
            }
            add(root, "")
        }
    }!!

    private fun textOf(id: String): String? = copies.load(id)?.let { AutomergeTextDocument.load(it.documentState).text }

    /** the user types: the copy has one more change */
    private fun type(id: String, text: String) = copies.save(id, typed(id, text))

    private fun typed(id: String, text: String): StoredDocument {
        val copy = assertNotNull(copies.load(id))
        val document = AutomergeTextDocument.load(copy.documentState, copy.actorId.hexToBytes())
        document.applyLocalText(text)
        return StoredDocument(document.save(), copy.actorId, copy.epoch, copy.serverHeads, document.headsHex, copy.origin, lastEditAt = now)
    }

    private fun register() = runBlocking {
        PendingRegistrations({ target() }, scope, device = { null }, clock = { now }).registerNow(target())
    }

    private fun target() = UploadTarget(anna, uploads, api, { _, _, _ -> true }, pages = local)

    private fun done(id: String, path: String, finalId: String = id, renamed: Boolean = false) = ReservationResultModel(
        reservationId = id, state = ReservationState.DONE, path = path, id = finalId, renamed = renamed, epoch = "epoch-of-server",
        heads = copies.load(id)?.heads,
    )

    private fun rejected(id: String, reason: String) = ReservationResultModel(reservationId = id, state = ReservationState.REJECTED, reason = reason)

    @Test
    fun `a new page and folder show in the tree, and register folders first with the text`() {
        val folder = local.create(PageKind.Folder, "kräuter", "s-garten")
        val page = local.create(PageKind.Page, "minze", folder)

        assertEquals(setOf("index", "garten/", "garten/beet", "garten/kräuter/", "garten/kräuter/minze"), storedTree())
        assertEquals("---\ntitle: minze\n---\n\n", textOf(page))

        api.register = { done(it.reservationId, it.path) }
        register()

        val items = api.registrations.single()
        assertEquals(listOf("garten/kräuter", "garten/kräuter/minze.md"), items.map { it.path })
        assertEquals(PageState.Done, local.get(page)!!.state)
        assertEquals("epoch-of-server", copies.load(page)!!.epoch)
        assertFalse(copies.load(page)!!.hasUnsyncedChanges)
    }

    @Test
    fun `a folder that someone else created meanwhile is the one at its path`() {
        val folder = local.create(PageKind.Folder, "kräuter", "s-garten")
        val inner = local.create(PageKind.Folder, "töpfe", folder)
        assertEquals(folder, local.currentIdOf(folder))

        val tree = tree()
        tree.subsections.single().subsections.add(SectionEntity(id = "theirs", name = "kräuter"))
        local.storeTree(tree, requestedAt = now)

        assertEquals("theirs", local.currentIdOf(folder))
        assertEquals(inner, local.currentIdOf(inner))
        assertTrue("garten/kräuter/töpfe/" in storedTree())
    }

    @Test
    fun `a page that can't be stored fails and leaves nothing behind`() {
        copies.full = true

        assertFailsWith<IOException> { local.create(PageKind.Page, "minze", "s-garten") }

        assertEquals(setOf("index", "garten/", "garten/beet"), storedTree())
        assertTrue(local.all().isEmpty())
    }

    @Test
    fun `text typed after the server read the page stays unsent, also after a restart`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        api.register = { item ->
            val answer = done(item.reservationId, item.path)
            // the answer is on its way
            type(page, "typed later")
            answer
        }

        register()
        restart()
        local.repair()

        assertEquals("typed later", textOf(page))
        assertTrue(copies.load(page)!!.hasUnsyncedChanges)
        assertTrue(page in copies.unsyncedIds.value)
        assertFalse(page in copies.unregisteredIds.value)
    }

    @Test
    fun `an answer that did not reach the copy is written after a restart`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        copies.full = true
        api.register = { done(it.reservationId, it.path) }
        register()
        assertTrue(copies.load(page)!!.isUnregistered)

        restart()
        local.repair()

        assertEquals("epoch-of-server", copies.load(page)!!.epoch)
    }

    @Test
    fun `a page stays in the tree until the tree of the server has it`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        now = 2_000
        api.register = { done(it.reservationId, it.path) }
        register()

        // asked for before the answer, so the page is missing in it
        local.storeTree(tree(), requestedAt = 1_500)
        assertTrue("garten/minze" in storedTree())

        local.storeTree(tree(more = arrayOf(page)), requestedAt = 3_000)
        assertEquals(setOf("index", "garten/", "garten/beet", "garten/$page"), storedTree())
        local.repair()
        assertTrue(local.all().isEmpty(), "nothing is left to remember")
    }

    @Test
    fun `a refused page never vanishes, whatever happens to its folder`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        api.register = { rejected(it.reservationId, ReservationReason.PARENT_IS_FILE) }
        register()
        assertEquals(LocalPageState.Refused, local.get(page)!!.localState())

        listOf(tree(folder = "beete"), tree(folder = null), tree(more = arrayOf("minze"))).forEach { tree ->
            now += 1_000
            local.storeTree(tree, requestedAt = now)
            assertNotNull(pages.documents.findById(page), "the page shows")
            assertTrue("garten/minze" in storedTree())
            assertEquals("---\ntitle: minze\n---\n\n", pages.contents.findByDocumentId(page)!!.text)
        }

        local.discard(page)
        assertNull(pages.documents.findById(page))
        assertNull(copies.load(page))
        assertTrue(local.all().isEmpty())
    }

    @Test
    fun `the folder that only holds a refused page goes with it`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        local.reject(page, ReservationReason.BLOCKED, null)
        local.storeTree(tree(folder = null), requestedAt = now)
        assertEquals(setOf("index", "garten/", "garten/minze"), storedTree())

        local.discard(page)

        assertEquals(setOf("index"), storedTree())
    }

    @Test
    fun `an id the server refuses for good changes, with the text and what links to it`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        type(page, "my text")
        uploads.add(
            StagedUpload(
                reservationId = "photo", owner = anna, path = "garten/minze.jpg", sha256 = "", size = 0, mimeType = "image/jpeg",
                documents = listOf(LinkingPage(page, "actor", "garten/minze.md", "minze.jpg")), state = StagedState.Staged,
            ),
            content = ByteArray(1),
        )
        api.register = { rejected(it.reservationId, ReservationReason.ID_EXISTS) }
        register()
        assertEquals(LocalPageState.Waiting, local.get(page)!!.localState(), "nothing the user has to decide")

        val renewed = local.renew(page)

        assertNotEquals(page, renewed)
        assertEquals("my text", textOf(renewed))
        assertNull(copies.load(page))
        assertEquals(renewed, local.currentIdOf(page))
        assertEquals(renewed, uploads.get("photo")!!.documents.single().id)
        assertEquals(renewed, local.renew(page), "a second call changes nothing")
        assertEquals(listOf(renewed), local.due().map { it.id })
        assertTrue("garten/minze" in storedTree())
    }

    @Test
    fun `a new id whose copy was not written before the app ended starts from the stored text`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        type(page, "my text")
        local.reject(page, ReservationReason.CHANGED, null)
        copies.full = true
        assertFailsWith<IOException> { local.renew(page) }
        assertNotNull(copies.load(page), "the old copy stays until the new one is there")

        restart()
        local.repair()

        val renewed = local.currentIdOf(page)
        assertNotEquals(page, renewed)
        assertEquals("my text", textOf(renewed))
        assertNull(copies.load(page))
    }

    @Test
    fun `a page deleted on the server stays while text of it never arrived there`() {
        storeSynced("beet", "from the server")
        type("beet", "from the server and mine")
        storeSynced("home", "all there")

        now = 5_000
        local.storeTree(SectionEntity(id = "root", name = "docs"), requestedAt = now)

        val lost = local.all().single()
        assertEquals("beet" to "garten/beet.md", lost.id to lost.path)
        assertEquals(LocalPageState.Deleted, lost.localState())
        assertEquals(setOf("garten/", "garten/beet"), storedTree())
        assertTrue(local.due().isEmpty(), "nothing goes to the server on its own")

        local.retry("beet")
        val again = local.renew("beet")
        assertEquals("from the server and mine", textOf(again))
        assertEquals("garten/beet.md", local.due().single().path)
    }

    @Test
    fun `a page deleted while an editor has it open stays, and comes back where it was`() {
        storeSynced("beet", "---\ntitle: Beet im Garten\n---\n")
        val text = textOf("beet")!!

        local.onDeletedOnServer("beet", text)
        local.storeTree(tree(folder = null), requestedAt = now)

        assertEquals(LocalPageState.Deleted, local.get("beet")!!.localState())
        assertEquals(setOf("index", "garten/", "garten/beet"), storedTree())
        local.retry("beet")
        val again = local.renew("beet")
        assertEquals("garten/beet.md", local.due().single().path)
        assertEquals(text, textOf(again))
    }

    @Test
    fun `an open page the tree lost before the editor heard of it keeps its path too`() {
        storeSynced("beet", "---\ntitle: Beet im Garten\n---\n")
        local.storeTree(tree(folder = null), requestedAt = now)
        assertTrue(local.all().isEmpty(), "nobody has it open as far as the tree knows")

        local.onDeletedOnServer("beet", textOf("beet"))

        assertEquals("garten/beet.md", local.get("beet")!!.path)
        assertTrue("garten/beet" in storedTree())
    }

    @Test
    fun `a page deleted on the server that nobody has open disappears`() {
        storeSynced("beet", "text")
        local.onDeletedOnServer("beet")
        local.storeTree(tree(folder = null), requestedAt = now)

        assertTrue(local.all().isEmpty())
        assertEquals(setOf("index"), storedTree())
    }

    @Test
    fun `an open page the user deletes on this device does not stay, unless they create it again`() {
        storeSynced("beet", "text")
        local.onDeletingHere(setOf("beet"))
        local.onDeletedOnServer("beet", "text")
        local.storeTree(tree(folder = null), requestedAt = now)
        assertTrue(local.all().isEmpty())

        local.onDeletedOnServer("beet", "text", always = true)
        assertEquals("garten/beet.md", local.get("beet")!!.path)
    }

    @Test
    fun `an open page is kept when the delete on this device failed`() {
        storeSynced("beet", "text")
        local.onDeletingHere(setOf("beet"))
        local.onNotDeletedHere(setOf("beet"))

        local.onDeletedOnServer("beet", "text")

        assertEquals(LocalPageState.Deleted, local.get("beet")!!.localState())
    }

    @Test
    fun `a folder that merged while the name was typed takes the new page`() {
        val folder = local.create(PageKind.Folder, "kräuter", "s-garten")
        val tree = tree()
        tree.subsections.single().subsections.add(SectionEntity(id = "theirs", name = "kräuter"))
        local.storeTree(tree, requestedAt = now)

        val page = local.create(PageKind.Page, "minze", folder)

        assertEquals("garten/kräuter/minze.md", local.get(page)!!.path)
        assertTrue("garten/kräuter/minze" in storedTree())
    }

    @Test
    fun `a deleted folder with a page of this device is followed to its placeholder, and to a new folder there`() {
        local.create(PageKind.Page, "minze", "s-garten")

        local.storeTree(tree(folder = null), requestedAt = now)
        val placeholder = local.currentIdOf("s-garten")
        assertTrue(isMissingFolder(placeholder))
        assertEquals("garten", pages.sections.findById(placeholder)!!.name)

        local.storeTree(tree(), requestedAt = now)
        assertEquals("s-garten", local.currentIdOf(placeholder))
        assertEquals("s-garten", local.currentIdOf("s-garten"))
    }

    @Test
    fun `a deleted page that comes back is a normal page again`() {
        storeSynced("beet", "text")
        type("beet", "text and mine")
        local.storeTree(tree(folder = null), requestedAt = now)
        assertEquals(LocalPageState.Deleted, local.get("beet")!!.localState())

        local.storeTree(tree(), requestedAt = now)

        assertNull(local.get("beet")!!.localState())
        assertEquals("text and mine", textOf("beet"))
        assertEquals(setOf("index", "garten/", "garten/beet"), storedTree())
        local.repair()
        assertTrue(local.all().isEmpty())
    }

    @Test
    fun `a copy of another server is no lost page of this one`() {
        copies.save("else", newStoredPage("x", "text", "other:443"))

        local.storeTree(tree(), requestedAt = now)

        assertTrue(local.all().isEmpty())
    }

    @Test
    fun `a folder the server has already leads to that one`() {
        val folder = local.create(PageKind.Folder, "kräuter", "s-garten")
        local.create(PageKind.Page, "minze", folder)
        now = 2_000
        api.register = { item -> done(item.reservationId, item.path, finalId = if (item.path.endsWith(".md")) item.reservationId else "s-kraeuter") }
        register()

        val root = tree()
        root.subsections.single().subsections.add(SectionEntity(id = "s-kraeuter", name = "kräuter"))
        local.storeTree(root, requestedAt = 1_500)

        assertEquals("s-kraeuter", local.currentIdOf(folder))
        assertEquals(setOf("index", "garten/", "garten/beet", "garten/kräuter/", "garten/kräuter/minze"), storedTree())
    }

    @Test
    fun `a page that may have reached the server is only discarded once the server said so`() = runBlocking {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        api.registrationFailure = { 0 }
        register()

        assertEquals(DiscardOutcome.NeedsConnection, discardLocal(local, page) { register() })
        assertNotNull(local.get(page))

        api.registrationFailure = null
        api.register = { done(it.reservationId, it.path) }
        assertEquals(DiscardOutcome.OnServer("garten/minze.md"), discardLocal(local, page) { register() })

        val other = local.create(PageKind.Page, "salbei", "s-garten")
        assertEquals(DiscardOutcome.Discarded, discardLocal(local, other) { register() })
        assertEquals(PageState.Done, local.get(page)!!.state)
        assertNull(local.get(other))
    }

    @Test
    fun `a folder is discarded with what only this device has in it`() = runBlocking {
        val folder = local.create(PageKind.Folder, "kräuter", "s-garten")
        val page = local.create(PageKind.Page, "minze", folder)

        assertEquals(DiscardOutcome.Discarded, discardLocal(local, folder) { register() })

        assertTrue(local.all().isEmpty())
        assertNull(copies.load(page))
        assertEquals(setOf("index", "garten/", "garten/beet"), storedTree())
    }

    @Test
    fun `a reader's page waits for the user, a server with trouble gets it again later`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        api.registrationFailure = { 503 }
        register()
        assertEquals(LocalPageState.Waiting, local.get(page)!!.localState())

        local.dueNow(page)
        api.registrationFailure = { 403 }
        register()

        assertEquals(ReservationReason.FORBIDDEN, local.get(page)!!.reason)
        local.retry(page)
        assertEquals(PageState.Staged, local.get(page)!!.state)
    }

    @Test
    fun `a file waits for the page it is linked from`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        val upload = StagedUpload(
            reservationId = "photo", owner = anna, path = "garten/minze.jpg", sha256 = "", size = 0, mimeType = "image/jpeg",
            documents = listOf(LinkingPage(page, "actor", "garten/minze.md", "minze.jpg")),
        )
        uploads.add(upload, content = ByteArray(1))
        api.register = { rejected(it.reservationId, ReservationReason.BLOCKED) }
        register()
        assertEquals(listOf(page), api.registrations.flatten().map { it.reservationId }, "the photo did not go")

        local.retry(page)
        api.register = { item ->
            if (item.reservationId == page) done(page, item.path) else ReservationResultModel(item.reservationId, ReservationState.REGISTERED, path = item.path, id = "1")
        }
        register()

        assertEquals(StagedState.Registered, uploads.get("photo")!!.state)
    }

    @Test
    fun `the links to a page go along, so the server can rewrite them when the page gets another name`() {
        storeSynced("home", "old")
        val page = local.create(PageKind.Page, "minze", "s-garten")
        now = 2_000
        type("home", "see [mint](garten/minze.md)")
        pages.contents.insertOrUpdate(documentId = "home", text = "see [mint](garten/minze.md)")
        api.register = { done(it.reservationId, "garten/minze-2.md", renamed = true) }

        register()

        val link = api.registrations.single().single().documents!!.single()
        assertEquals(listOf("home", "index.md", "garten/minze.md"), listOf(link.id, link.path, link.destination))
        assertTrue(local.get(page)!!.renamedNotice)
        assertTrue("garten/minze-2" in storedTree())
        local.onNoticeSeen(page)
        assertFalse(local.get(page)!!.renamedNotice)
    }

    @Test
    fun `a page in a folder that got another name kept its own, so there is nothing to tell about it`() {
        val folder = local.create(PageKind.Folder, "box", "s-garten")
        val page = local.create(PageKind.Page, "minze", folder)
        // the server says "renamed" about everything with another path
        api.register = { done(it.reservationId, it.path.replace("box", "box-2"), renamed = true) }

        register()

        assertFalse(local.get(page)!!.renamedNotice)
        assertTrue("garten/box-2/minze" in storedTree())
    }

    // --- links to what the server has already, after a new lineage of the page with the link

    /** the files as in the app, where one that is done stays known */
    private fun registerFiles() = runBlocking {
        val target = completingTarget()
        PendingRegistrations({ target }, scope, device = { null }, clock = { now }).registerNow(target)
    }

    private fun completingTarget(): UploadTarget {
        val completion = CompleteStagedUpload(
            store = uploads, keepFile = { _, _, _, _ -> }, keepPreview = { _, _, _ -> }, onReplaced = { _, _ -> true },
            onSent = { sentItems.add(SentItem.of(it, now)) },
        )
        return UploadTarget(anna, uploads, api, completion, pages = local)
    }

    private fun stagePhoto(linkedFrom: String = "home", pagePath: String = "index.md", actorId: String = OLD_ACTOR) = uploads.add(
        StagedUpload(
            reservationId = "photo", owner = anna, path = "garten/minze.jpg", sha256 = "", size = 0, mimeType = "image/jpeg",
            documents = listOf(LinkingPage(linkedFrom, actorId, pagePath, "garten/minze.jpg")),
        ),
        content = ByteArray(1),
    )

    private fun fileDone(id: String, path: String) = ReservationResultModel(id, ReservationState.DONE, path = path, id = "1", renamed = true)

    /** the page is unsent, as [text] */
    private fun writeUnsent(id: String, text: String) {
        storeSynced(id, "old")
        type(id, text)
        pages.contents.insertOrUpdate(documentId = id, text = text)
    }

    private fun rebased(id: String, text: String, actorId: String = NEW_ACTOR) =
        local.onLineageChanged(anna, id, CopyLineage(actorId, "e2", copies.load(id)?.takeIf { it.hasUnsyncedChanges }?.lastEditAt), text)

    private fun linksSent() = api.registrations.last().single().documents!!.map { Triple(it.id, it.actorId, it.path) }

    @Test
    fun `a file that is done registers again for a page with a new actor, and nobody sees it`() {
        writeUnsent("home", "![mint](garten/minze.jpg)")
        val photo = stagePhoto()
        api.register = { fileDone(it.reservationId, "garten/minze-2.jpg") }
        registerFiles()
        assertTrue(uploads.all.isEmpty())
        assertFalse(uploads.bytesOf(photo).exists())
        assertFalse(local.hasWaiting())

        assertTrue(rebased("home", "server\n![mint](garten/minze.jpg)"))
        assertTrue(local.hasWaiting())
        assertTrue(uploads.all.isEmpty())
        restart()
        registerFiles()

        val again = api.registrations.last().single()
        assertEquals(listOf("photo", "resource", "garten/minze.jpg", photo.sha256), listOf(again.reservationId, again.type, again.path, again.sha256))
        assertEquals(1, again.size)
        assertEquals(listOf(Triple("home", NEW_ACTOR, "index.md")), linksSent())
        assertTrue(api.chunks.isEmpty())
        assertFalse(local.hasWaiting())

        registerFiles()
        assertEquals(2, api.registrations.size, "once is enough")
    }

    @Test
    fun `a new page that is done registers again for a page with a new actor, without its text`() {
        writeUnsent("home", "[mint](garten/minze.md)")
        val page = local.create(PageKind.Page, "minze", "s-garten")
        pages.contents.insertOrUpdate(documentId = "home", text = "[mint](garten/minze.md)")
        api.register = { done(it.reservationId, "garten/minze-2.md", renamed = true) }
        register()
        now += 1_000
        local.storeTree(tree(more = arrayOf(page)), requestedAt = now)
        local.onNoticeSeen(page)
        local.repair()
        assertNull(local.get(page), "the tree has it, and its record ended")

        assertTrue(rebased("home", "[mint](garten/minze.md)"))
        register()

        val again = api.registrations.last().single()
        assertEquals(listOf(page, "document", "garten/minze.md", null), listOf(again.reservationId, again.type, again.path, again.documentState))
        assertEquals(listOf(Triple("home", NEW_ACTOR, "index.md")), linksSent())
        assertFalse(local.hasWaiting())
        assertNull(local.get(page))
    }

    /** a session of its own for each text, so each one is another actor. @return the actors, oldest first */
    private fun writeInSessions(id: String, vararg texts: String): List<String> {
        if (!copies.contains(id)) storeSynced(id, "old")
        val actors = texts.map { text ->
            val copy = copies.load(id)!!
            val actorId = randomActorId()
            AutomergeTextDocument.load(copy.documentState, actorId.hexToBytes()).use { document ->
                document.applyLocalText(text)
                copies.save(
                    id,
                    StoredDocument(
                        document.save(), actorId, copy.epoch, copy.serverHeads, document.headsHex, copy.origin, lastEditAt = now,
                        formerActors = copy.formerActors.withFormer(copy.actorId),
                    ),
                )
            }
            actorId
        }
        pages.contents.insertOrUpdate(documentId = id, text = texts.last())
        return actors
    }

    /** the server has all changes of the page */
    private fun synced(id: String) = copies.load(id)!!.let { copy ->
        copies.save(
            id, StoredDocument(copy.documentState, copy.actorId, copy.epoch, copy.heads!!, copy.heads, copy.origin, formerActors = copy.formerActors),
        )
    }

    private fun actorsSent() = linksSent().map { it.second }

    @Test
    fun `a new page registers with the actors who wrote a link to it, and the newest ones`() {
        val link = "[mint](garten/minze.md)"
        val (_, linking, _, last) = writeInSessions("home", "one", "one $link", "one two $link", "one two $link three")
        local.create(PageKind.Page, "minze", "s-garten")
        assertFalse(local.onActorAdded(anna, "home", CopyLineage(NEW_ACTOR, "e1", keepsHistory = true)))
        api.register = { done(it.reservationId, it.path) }

        register()

        assertEquals(setOf(NEW_ACTOR, last, linking), actorsSent().toSet())
        assertEquals(3, actorsSent().size)
        assertEquals(setOf("home"), linksSent().map { it.first }.toSet())
    }

    @Test
    fun `a page that could not register names who wrote the link also when the server has that text since`() {
        listOf(ReservationReason.QUOTA, ReservationReason.INTERNAL).forEach { reason ->
            val name = "minze-$reason"
            storeSynced("home", "old")
            val page = local.create(PageKind.Page, name, "s-garten")
            val (linking) = writeInSessions("home", "[mint](garten/$name.md)")
            api.register = { rejected(it.reservationId, reason) }
            register()

            synced("home")
            // later sessions, whose edits have nothing to do with the link
            val (_, last) = writeInSessions("home", "one [mint](garten/$name.md)", "one two [mint](garten/$name.md)")
            synced("home")
            now += 60 * 60_000
            api.register = { done(it.reservationId, "garten/$name-2.md", renamed = true) }
            register()

            assertEquals(page, api.registrations.last().single().reservationId)
            assertEquals(setOf(last, linking), actorsSent().toSet(), reason)
            assertEquals("garten/$name-2.md", local.get(page)!!.currentPath)
        }
    }

    @Test
    fun `a file registers with the actors who wrote a link to it, and the newest ones`() {
        val link = "![mint](garten/minze.jpg)"
        val (first, second, linking, last) = writeInSessions("home", "one", "one two", "one two $link", "one two $link three")
        stagePhoto(actorId = first)
        listOf(second, linking, last).forEach { local.onActorAdded(anna, "home", CopyLineage(it, "e1", keepsHistory = true)) }
        api.register = { fileDone(it.reservationId, "garten/minze.jpg") }

        registerFiles()

        assertEquals(setOf(linking, last), actorsSent().toSet())
        assertEquals(2, actorsSent().size)
    }

    /** the server has the file registered, and waits for its bytes */
    private fun stagePhotoRegistered(actorId: String) {
        stagePhoto(actorId = actorId)
        api.register = { ReservationResultModel(it.reservationId, ReservationState.REGISTERED, path = it.path, id = "1") }
        registerFiles()
        assertEquals(StagedState.Registered, uploads.get("photo")!!.state)
        assertEquals(1, api.registrations.size)
    }

    @Test
    fun `a link that was pasted right before the app ended registers with its new actor before the page syncs`() {
        val link = "![mint](garten/minze.jpg)"
        val (first) = writeInSessions("home", link)
        stagePhotoRegistered(first)
        val (_, pasted) = writeInSessions("home", "cut", "cut $link")

        restart()
        registerFiles()

        assertEquals(2, api.registrations.size)
        assertEquals(listOf(pasted), uploads.get("photo")!!.documents.map { it.actorId }, "neither the one who only cut it")
        assertEquals(listOf(pasted), actorsSent(), "the other link is gone")
        assertEquals(StagedState.Registered, uploads.get("photo")!!.state)

        registerFiles()
        restart()
        registerFiles()
        assertEquals(2, api.registrations.size, "nothing is missing any more")
    }

    @Test
    fun `a link pasted offline registers also when the file registered again since the app started`() {
        val link = "![mint](garten/minze.jpg)"
        val (first) = writeInSessions("home", link)
        stagePhotoRegistered(first)
        restart()
        val (online) = writeInSessions("home", "$link online")
        assertTrue(local.onActorAdded(anna, "home", CopyLineage(online, "e1", keepsHistory = true)))
        registerFiles()
        synced("home")
        assertEquals(2, api.registrations.size)
        assertEquals(setOf(first, online), actorsSent().toSet())

        val (_, pasted) = writeInSessions("home", "online", "online $link")
        registerFiles()

        assertEquals(3, api.registrations.size)
        assertTrue(pasted in actorsSent())
    }

    @Test
    fun `a file does not register again for actors that wrote something else`() {
        val link = "![mint](garten/minze.jpg)"
        val (first) = writeInSessions("home", link)
        stagePhotoRegistered(first)
        writeInSessions("home", "$link one", "$link one two")
        restart()

        registerFiles()
        registerFiles()

        assertEquals(1, api.registrations.size)
        assertEquals(listOf(first), uploads.get("photo")!!.documents.map { it.actorId })
    }

    @Test
    fun `the copy of the history before names no actors for a file`() {
        val link = "![mint](garten/minze.jpg)"
        val (first) = writeInSessions("home", link)
        stagePhotoRegistered(first)
        writeInSessions("home", "", link)
        // the copy could not be written yet
        assertTrue(rebased("home", link))

        registerFiles()

        assertEquals(listOf(NEW_ACTOR), actorsSent())
        assertEquals(2, api.registrations.size)
    }

    @Test
    fun `a rejected file waits for the user, whoever wrote its link`() {
        val link = "![mint](garten/minze.jpg)"
        val (first) = writeInSessions("home", link)
        stagePhoto(actorId = first)
        api.register = { rejected(it.reservationId, ReservationReason.BLOCKED) }
        registerFiles()
        writeInSessions("home", "", link)
        restart()

        registerFiles()

        assertEquals(1, api.registrations.size)
        assertEquals(StagedState.Rejected, uploads.get("photo")!!.state)
    }

    @Test
    fun `the copy of a page is read once for all files it links to`() {
        val names = List(30) { "garten/photo-$it.jpg" }
        val actors = writeInSessions("home", "one", names.joinToString("\n") { "![]($it)" }, "last\n" + names.joinToString("\n") { "![]($it)" })
        names.forEach { name ->
            uploads.add(
                StagedUpload(
                    reservationId = name, owner = anna, path = name, sha256 = "", size = 0, mimeType = "image/jpeg",
                    documents = actors.map { LinkingPage("home", it, "index.md", name) },
                ),
                content = ByteArray(1),
            )
        }
        api.register = { ReservationResultModel(it.reservationId, ReservationState.REGISTERED, path = it.path, id = it.path) }
        copies.loads.clear()

        registerFiles()

        val items = api.registrations.single()
        assertEquals(30, items.size)
        items.forEach { item -> assertEquals(actors.drop(1).toSet(), item.documents!!.map { it.actorId }.toSet(), item.path) }
        assertTrue(copies.loads.count { it == "home" } <= 2, "the check before, and the registration: ${copies.loads}")
    }

    @Test
    fun `the copy of a page is read once for all new pages it links to`() {
        val names = List(30) { "neu-$it" }
        names.forEach { local.create(PageKind.Page, it, "s-garten") }
        writeInSessions("home", "one", names.joinToString("\n") { "[]($it.md)" }.replace("(", "(garten/"), "last")
        writeInSessions("home", names.joinToString("\n") { "[](garten/$it.md)" })
        api.register = { done(it.reservationId, it.path) }
        copies.loads.clear()

        register()

        assertEquals(30, api.registrations.single().size)
        assertTrue(api.registrations.single().all { item -> item.documents!!.any { it.id == "home" } })
        assertTrue(copies.loads.count { it == "home" } <= 2, "for the request, and for its answer: ${copies.loads}")
    }

    @Test
    fun `a page that starts over in the same history keeps the links that wait, next to those of its new actor`() {
        val text = "![mint](garten/minze.jpg)"
        val (writer) = writeInSessions("home", text)
        stagePhoto(actorId = writer)
        api.register = { fileDone(it.reservationId, "garten/minze-2.jpg") }
        registerFiles()
        val item = sentItems.ofOwner(anna).single()
        sentItems.update(item.reservationId) { it.waitingFor("home", listOf(LinkingPage("home", writer, "index.md", "garten/minze.jpg"))) }

        assertTrue(local.onLineageChanged(anna, "home", CopyLineage(NEW_ACTOR, "e1", copies.load("home")!!.lastEditAt, keepsHistory = true), text))
        registerFiles()

        assertEquals(2, api.registrations.size)
        assertEquals(setOf(writer, NEW_ACTOR), actorsSent().toSet())
    }

    @Test
    fun `what the server has already gets no link of an actor that starts later`() {
        writeUnsent("home", "![mint](garten/minze.jpg)")
        val writer = copies.load("home")!!.actorId
        stagePhoto(actorId = writer)
        assertTrue(local.onActorAdded(anna, "home", CopyLineage(NEW_ACTOR, "e1", keepsHistory = true)))
        api.register = { fileDone(it.reservationId, "garten/minze-2.jpg") }
        registerFiles()
        assertEquals(listOf(writer, NEW_ACTOR), linksSent().map { it.second })
        assertFalse(local.hasWaiting())

        assertFalse(local.onActorAdded(anna, "home", CopyLineage("a3", "e1", keepsHistory = true)))
        assertFalse(local.hasWaiting())
        registerFiles()
        assertEquals(1, api.registrations.size)
    }

    @Test
    fun `a page that got a new actor while the page it links to registers makes that one register again`() {
        writeUnsent("home", "[mint](garten/minze.md)")
        val old = copies.load("home")!!.actorId
        val page = local.create(PageKind.Page, "minze", "s-garten")
        pages.contents.insertOrUpdate(documentId = "home", text = "[mint](garten/minze.md)")
        api.register = { item ->
            if (api.registrations.size == 1) rebased("home", "[mint](garten/minze.md)")
            done(item.reservationId, "garten/minze-2.md", renamed = true)
        }

        register()

        assertEquals(listOf(page, page), api.registrations.map { it.single().reservationId })
        assertEquals(old, api.registrations.first().single().documents!!.single().actorId)
        assertTrue(Triple("home", NEW_ACTOR, "index.md") in linksSent())
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `a page registers with the new actor of a page whose copy is not stored yet`() {
        writeUnsent("home", "[mint](garten/minze.md)")
        local.create(PageKind.Page, "minze", "s-garten")
        pages.contents.insertOrUpdate(documentId = "home", text = "[mint](garten/minze.md)")
        rebased("home", "[mint](garten/minze.md)")
        api.register = { done(it.reservationId, it.path) }

        register()

        assertEquals(listOf(NEW_ACTOR, copies.load("home")!!.actorId), api.registrations.first().single().documents!!.map { it.actorId })
    }

    @Test
    fun `the server learns of the links other pages have to a file once it has the file, also after a restart`() {
        writeUnsent("home", "![mint](garten/minze.jpg)")
        writeUnsent("beet", "![mint](minze.jpg)")
        stagePhoto()
        registerFiles()
        assertEquals(StagedState.Registered, uploads.get("photo")!!.state)

        assertFalse(rebased("beet", "![mint](minze.jpg)"), "the registration of the file stays as it is")
        assertEquals(StagedState.Registered, uploads.get("photo")!!.state)

        // the page gets another actor before the file is done
        rebased("home", "![mint](garten/minze.jpg)")
        api.register = { fileDone(it.reservationId, "garten/minze-2.jpg") }
        api.registrationFailure = { if (api.registrations.size == 3) 0 else null }
        registerFiles()
        assertTrue(uploads.all.isEmpty())
        assertEquals(listOf(Triple("home", NEW_ACTOR, "index.md")), api.registrations[1].single().documents!!.map { Triple(it.id, it.actorId, it.path) })

        restart()
        assertTrue(local.hasWaiting())
        api.registrationFailure = null
        now += 90_000_000
        registerFiles()

        assertEquals(listOf(Triple("beet", NEW_ACTOR, "garten/beet.md")), linksSent())
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `a deleted page that only links to a file does not get the file refused`() {
        writeUnsent("beet", "![mint](minze.jpg)")
        // staged without a page, from the share dialog
        stagePhoto()
        uploads.update("photo") { it.copy(documents = emptyList()) }
        rebased("beet", "![mint](minze.jpg)")
        files.discard("beet")
        now += 1_000
        local.storeTree(treeWithoutBeet(), requestedAt = now)
        // like the server: one deleted page refuses the file
        api.register = { item ->
            if (item.documents.orEmpty().any { it.id == "beet" }) rejected(item.reservationId, ReservationReason.PAGE_DELETED)
            else fileDone(item.reservationId, "garten/minze.jpg")
        }

        registerFiles()

        assertTrue(uploads.all.isEmpty())
        assertTrue(api.registrations.flatten().all { it.documents.isNullOrEmpty() })
        assertFalse(local.hasWaiting(), "nothing of the deleted page is left to send")
    }

    @Test
    fun `a page that only links to a file does not hold it back when the server refused the page`() {
        writeUnsent("home", "![mint](garten/minze.jpg)")
        writeUnsent("beet", "![mint](minze.jpg)")
        val writer = copies.load("home")!!.actorId
        stagePhoto(actorId = writer)
        rebased("beet", "![mint](minze.jpg)")
        // deleted on the server while it has unsent text
        now += 100_000
        local.storeTree(treeWithoutBeet(), requestedAt = now)
        assertEquals(PageState.Rejected, local.get("beet")!!.state)
        assertFalse(local.holdsBack(uploads.get("photo")!!))

        registerFiles()

        assertEquals(StagedState.Registered, uploads.get("photo")!!.state)
        assertEquals(listOf(Triple("home", writer, "index.md")), linksSent())
    }

    @Test
    fun `a file whose own page is gone is still refused, whatever else links to it`() {
        writeUnsent("beet", "![mint](minze.jpg)")
        stagePhoto()
        rebased("beet", "![mint](minze.jpg)")
        api.register = { rejected(it.reservationId, ReservationReason.PAGE_DELETED) }

        registerFiles()

        assertEquals(listOf("home"), api.registrations.single().single().documents!!.map { it.id })
        assertEquals(StagedState.Rejected, uploads.get("photo")!!.state)
        assertEquals(ReservationReason.PAGE_DELETED, uploads.get("photo")!!.reason)
        rebased("beet", "![mint](minze.jpg)", actorId = "cc".repeat(16))
        assertEquals(StagedState.Rejected, uploads.get("photo")!!.state, "the other page changes nothing about that")
    }

    @Test
    fun `a file with very many links registers with as many as the server takes, one of each page first`() {
        stagePhoto()
        val links = (1..80).flatMap { page -> listOf("a", "b").map { LinkingPage("p$page", OLD_ACTOR, "p$page.md", it) } }
        uploads.update("photo") { it.copy(documents = links) }

        registerFiles()

        val sent = api.registrations.single().single().documents!!
        assertEquals(100, sent.size)
        assertEquals(80, sent.mapTo(HashSet()) { it.id }.size)
    }

    private fun treeWithoutBeet() = tree(folder = null).apply { subsections.add(SectionEntity(id = "s-garten", name = "garten")) }

    @Test
    fun `a file staged again for a new actor while the server says that it is done registers once more`() {
        writeUnsent("home", "![mint](garten/minze.jpg)")
        val writer = copies.load("home")!!.actorId
        stagePhoto(actorId = writer)
        api.register = { item ->
            if (api.registrations.size == 1) rebased("home", "![mint](garten/minze.jpg)")
            fileDone(item.reservationId, "garten/minze-2.jpg")
        }

        registerFiles()

        assertTrue(uploads.all.isEmpty())
        assertEquals(listOf(writer, NEW_ACTOR), api.registrations.map { it.single().documents!!.single().actorId })
    }

    @Test
    fun `a link written before the server moved its page is found, for a new page and after a new lineage`() {
        // relative to "garten", where the page was
        writeUnsent("beet", "[mint](minze.md)")
        val page = local.create(PageKind.Page, "minze", "s-garten")
        pages.contents.insertOrUpdate(documentId = "beet", text = "[mint](minze.md)")
        val moved = tree(folder = null).apply {
            subsections.add(SectionEntity(id = "s-garten", name = "garten"))
            subsections.add(SectionEntity(id = "s-haus", name = "haus").apply { documents.add(DocumentEntity(id = "beet", name = "beet")) })
        }
        now += 1_000
        local.storeTree(moved, requestedAt = now)
        restart()
        api.register = { done(it.reservationId, "garten/minze-2.md", renamed = true) }

        register()
        assertEquals(listOf(Triple("beet", copies.load("beet")!!.actorId, "garten/beet.md")), linksSent())

        rebased("beet", "[mint](minze.md)")
        register()
        assertEquals(page, api.registrations.last().single().reservationId)
        assertEquals(listOf(Triple("beet", NEW_ACTOR, "garten/beet.md")), linksSent())
    }

    @Test
    fun `former places are forgotten once nothing can need them`() {
        writeUnsent("beet", "text")
        val moved = { tree(folder = null).apply { documents.add(DocumentEntity(id = "beet", name = "beet")) } }
        local.storeTree(moved(), requestedAt = now)
        assertEquals(listOf("garten/beet.md"), pages.contents.formerPathsOf("beet"))
        local.storeTree(moved(), requestedAt = now)
        assertEquals(listOf("garten/beet.md"), pages.contents.formerPathsOf("beet"))

        storeSynced("beet", "text")
        local.storeTree(moved(), requestedAt = now)

        assertTrue(pages.contents.formerPathsOf("beet").isEmpty())
    }

    @Test
    fun `what the server has is forgotten after 30 days, or once no page has unsent text`() {
        fun photoDone() {
            writeUnsent("home", "![mint](garten/minze.jpg)")
            stagePhoto()
            api.register = { fileDone(it.reservationId, it.path) }
            registerFiles()
            local.repair()
            assertEquals(listOf("photo"), sentItems.ofOwner(anna).map { it.reservationId })
        }
        photoDone()
        now += 31 * 24 * 60 * 60_000L
        local.repair()
        assertTrue(sentItems.ofOwner(anna).isEmpty())
        assertFalse(rebased("home", "![mint](garten/minze.jpg)"))

        photoDone()
        rebased("home", "![mint](garten/minze.jpg)")
        storeSynced("home", "![mint](garten/minze.jpg)")
        local.repair()
        assertEquals(1, sentItems.ofOwner(anna).size, "the text came first, the server still has to hear of the actor")
        registerFiles()
        assertEquals(NEW_ACTOR, linksSent().single().second)
        local.repair()
        assertTrue(sentItems.ofOwner(anna).isEmpty())
    }

    @Test
    fun `an error of the server is tried again, what it does not know any more is not`() {
        writeUnsent("home", "![mint](garten/minze.jpg)")
        stagePhoto()
        api.register = { fileDone(it.reservationId, it.path) }
        registerFiles()
        rebased("home", "![mint](garten/minze.jpg)")

        api.registrationFailure = { 0 }
        registerFiles()
        api.registrationFailure = { 500 }
        registerFiles()
        api.registrationFailure = null
        assertTrue(local.hasWaiting())
        assertTrue(local.dueSent().isEmpty(), "it waits a little")
        now += 60_000
        api.register = { rejected(it.reservationId, ReservationReason.INTERNAL) }
        registerFiles()
        assertTrue(local.hasWaiting())

        now += 60 * 60_000
        api.register = null
        registerFiles()
        assertEquals(listOf("photo"), api.cancelled, "it must not reserve a name for a file that never comes")
        assertFalse(local.hasWaiting())
        assertTrue(sentItems.ofOwner(anna).isEmpty())
    }

    @Test
    fun `a link typed after a page got another name means the page that has the name`() {
        local.create(PageKind.Page, "minze", "s-garten")
        api.register = { done(it.reservationId, "garten/minze-2.md", renamed = true) }
        register()

        now += 1_000
        writeUnsent("home", "[the other mint](garten/minze.md)")
        rebased("home", "[the other mint](garten/minze.md)")
        register()

        assertEquals(1, api.registrations.size)
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `a link from before the new name is left alone too once the page was edited after it`() {
        writeUnsent("home", "[mint](garten/minze.md)")
        val page = local.create(PageKind.Page, "minze", "s-garten")
        api.register = { done(it.reservationId, "garten/minze-2.md", renamed = true) }
        register()
        // edited before the answer came, rebased after it
        now += 1_000
        rebased("home", "[mint](garten/minze.md)")
        assertEquals(listOf("home"), sentItems.ofOwner(anna).single().waiting.map { it.id })

        // a second rebase, before the server heard of the first one
        type("home", "[mint](garten/minze.md) and [the other mint](garten/minze.md)")
        assertFalse(rebased("home", "[mint](garten/minze.md) and [the other mint](garten/minze.md)", actorId = "cc".repeat(16)))

        assertFalse(local.hasWaiting())
        assertEquals(listOf(page), sentItems.ofOwner(anna).map { it.reservationId })
        register()
        assertEquals(1, api.registrations.size)
    }

    @Test
    fun `an unsent edit of an older version, whose time is not known, leaves the links alone`() {
        writeUnsent("home", "[mint](garten/minze.md)")
        local.create(PageKind.Page, "minze", "s-garten")
        api.register = { done(it.reservationId, "garten/minze-2.md", renamed = true) }
        register()

        assertFalse(local.onLineageChanged(anna, "home", CopyLineage(NEW_ACTOR, "e2"), "[mint](garten/minze.md)"))
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `after the clock was set back, the links are left alone`() {
        writeUnsent("home", "[mint](garten/minze.md)")
        local.create(PageKind.Page, "minze", "s-garten")
        now = 9_000
        api.register = { done(it.reservationId, "garten/minze-2.md", renamed = true) }
        register()

        // typed after the page was done, but it does not look like it
        now = 5_000
        type("home", "[the other mint](garten/minze.md)")
        assertFalse(rebased("home", "[the other mint](garten/minze.md)"))
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `a link added to a file that waits stays valid when the file is done, whatever is typed later`() {
        writeUnsent("beet", "![mint](minze.jpg)")
        stagePhoto()
        rebased("beet", "![mint](minze.jpg)")
        now += 1_000
        type("beet", "![mint](minze.jpg) more")
        api.register = { fileDone(it.reservationId, "garten/minze-2.jpg") }

        registerFiles()
        registerFiles()

        assertEquals(listOf("beet"), linksSent().map { it.first })
        assertFalse(local.hasWaiting())
    }

    /** the server has a photo of someone else at the path of this one, which gets another name and is on its way */
    private fun photoIsNamed() {
        if (uploads.get("photo") == null) stagePhoto()
        api.register = { ReservationResultModel(it.reservationId, ReservationState.REGISTERED, path = "garten/minze-2.jpg", id = "1", renamed = true) }
        registerFiles()
        assertEquals(StagedState.Registered, uploads.get("photo")!!.state)
    }

    private fun photoIsDone() {
        api.register = { fileDone(it.reservationId, "garten/minze-2.jpg") }
        runBlocking { completingTarget().completion.complete(uploads.get("photo")!!, null, true) }
        assertTrue(uploads.all.isEmpty())
    }

    @Test
    fun `a link to the file that has the old name is left alone while the own file is on its way`() {
        val text = "![of Anna](minze.jpg)"
        val changes = mapOf<String, () -> Unit>(
            "an edit" to { local.onActorAdded(anna, "beet", CopyLineage(copies.load("beet")!!.actorId, "e1", keepsHistory = true)) },
            "a new epoch" to { rebased("beet", text) },
            "a new start" to {
                local.onLineageChanged(anna, "beet", CopyLineage(NEW_ACTOR, "e1", copies.load("beet")!!.lastEditAt, keepsHistory = true), text)
            },
        )
        changes.forEach { (what, change) ->
            uploads.all.toList().forEach { uploads.remove(it.reservationId) }
            sentItems.ofOwner(anna).forEach { item -> sentItems.update(item.reservationId) { it.copy(waiting = emptyList()) } }
            photoIsNamed()
            val before = api.registrations.size

            now += 1_000
            writeInSessions("beet", text)
            change()
            assertEquals(emptyList(), uploads.get("photo")!!.addedLinks, what)
            restart()
            registerFiles()
            now += 1_000
            photoIsDone()
            registerFiles()

            assertFalse(local.hasWaiting(), what)
            assertEquals(before, api.registrations.size, what)
        }
    }

    @Test
    fun `a link typed after the file got its name is left alone when the file is done since`() {
        photoIsNamed()
        now += 1_000
        writeInSessions("beet", "![of Anna](minze.jpg)")
        now += 1_000
        photoIsDone()

        assertFalse(rebased("beet", "![of Anna](minze.jpg)"))
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `a link from before the file got its name follows it, while it is on its way and once it is done`() {
        writeUnsent("beet", "![mint](minze.jpg)")
        now += 1_000
        photoIsNamed()
        now += 1_000

        rebased("beet", "![mint](minze.jpg)")
        assertEquals(listOf("beet"), uploads.get("photo")!!.addedLinks.map { it.id })
        photoIsDone()
        registerFiles()
        assertEquals(listOf("beet"), linksSent().map { it.first })

        assertTrue(rebased("beet", "![mint](minze.jpg)", actorId = "cc".repeat(16)))
        registerFiles()
        assertEquals(listOf("cc".repeat(16)), actorsSent())
    }

    @Test
    fun `a page noted before the file got its name gets its next actor, unless it was edited since`() {
        val text = "![mint](minze.jpg)"
        writeUnsent("beet", text)
        stagePhoto()
        rebased("beet", text)
        now += 1_000
        photoIsNamed()

        now += 1_000
        rebased("beet", text, actorId = "cc".repeat(16))
        assertEquals(listOf("cc".repeat(16)), uploads.get("photo")!!.addedLinks.map { it.actorId })

        type("beet", "$text ![of Anna](minze.jpg)")
        rebased("beet", "$text ![of Anna](minze.jpg)", actorId = "dd".repeat(16))
        assertEquals(listOf("cc".repeat(16)), uploads.get("photo")!!.addedLinks.map { it.actorId })
        val before = api.registrations.size
        photoIsDone()
        registerFiles()
        assertEquals(before, api.registrations.size)
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `a page the file was added to is named with its new place, also when it was edited since`() {
        writeUnsent("home", "![mint](garten/minze.jpg)")
        photoIsNamed()
        now += 1_000
        local.storeTree(tree().apply { documents.clear(); documents.add(DocumentEntity(id = "home", name = "start")) }, requestedAt = now)
        type("home", "![mint](garten/minze.jpg) more")

        assertTrue(rebased("home", "![mint](garten/minze.jpg) more"))

        val upload = uploads.get("photo")!!
        assertEquals(setOf(NEW_ACTOR), (upload.documents + upload.addedLinks).map { it.actorId }.toSet())
        assertTrue("start.md" in upload.addedLinks.map { it.path })
    }

    @Test
    fun `a file that first kept its name and then got another one is named since the second answer`() {
        stagePhotoRegistered(OLD_ACTOR)
        now += 1_000
        writeUnsent("beet", "![mint](minze.jpg)")
        rebased("beet", "![mint](minze.jpg)")
        assertEquals(listOf("beet"), uploads.get("photo")!!.addedLinks.map { it.id }, "nothing else has the name")

        now += 1_000
        uploads.update("photo") { it.restaged() }
        api.register = { ReservationResultModel(it.reservationId, ReservationState.REGISTERED, path = "garten/minze-2.jpg", id = "1", renamed = true) }
        registerFiles()
        assertEquals(now, uploads.get("photo")!!.namedAt)
        photoIsDone()
        registerFiles()
        assertEquals(listOf("beet"), linksSent().map { it.first })
    }

    @Test
    fun `a file keeps the time it got its name when it registers again`() {
        photoIsNamed()
        val named = now
        now += 1_000
        writeUnsent("home", "![mint](garten/minze.jpg)")
        assertTrue(rebased("home", "![mint](garten/minze.jpg)"), "the page the file was added to")
        registerFiles()
        assertEquals(2, api.registrations.size)
        assertEquals(named, uploads.get("photo")!!.namedAt)

        now += 1_000
        uploads.update("photo") { it.restaged() }
        api.register = { ReservationResultModel(it.reservationId, ReservationState.REGISTERED, path = "keller/minze-2.jpg", id = "1") }
        registerFiles()
        assertEquals("keller/minze-2.jpg", uploads.get("photo")!!.finalPath)
        assertEquals(named, uploads.get("photo")!!.namedAt, "someone moved it")

        now += 1_000
        photoIsDone()
        assertEquals(named, sentItems.ofOwner(anna).single().namedAt)
    }

    @Test
    fun `a file whose name is from an older version, without a time, leaves the links of other pages alone`() {
        writeUnsent("beet", "![mint](minze.jpg)")
        photoIsNamed()
        uploads.update("photo") { it.copy(namedAt = null) }

        rebased("beet", "![mint](minze.jpg)")
        assertEquals(emptyList(), uploads.get("photo")!!.addedLinks)
        uploads.update("photo") { it.restaged() }
        registerFiles()
        assertNull(uploads.get("photo")!!.namedAt, "nobody knows it, and it is not now")
        photoIsDone()

        assertFalse(rebased("beet", "![mint](minze.jpg)"))
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `a page whose link was cut stays noted, so a link pasted later is sent`() {
        val link = "![mint](garten/minze.jpg)"
        api.register = { ReservationResultModel(it.reservationId, ReservationState.REGISTERED, path = it.path, id = "1") }
        val (first) = writeInSessions("home", link)
        stagePhoto(actorId = first)
        registerFiles()
        val (second) = writeInSessions("home", "$link more")
        local.onActorAdded(anna, "home", CopyLineage(second, "e1", keepsHistory = true))
        registerFiles()
        // the app is killed after the page was written, before the record of the file was
        writeInSessions("home", "cut")
        restart()
        uploads.update("photo") { it.restaged() }
        registerFiles()
        assertEquals(emptyList(), linksSent())
        assertEquals(listOf("home"), uploads.get("photo")!!.documents.map { it.id })

        val (pasted) = writeInSessions("home", "cut $link")
        assertTrue(local.onActorAdded(anna, "home", CopyLineage(pasted, "e1", keepsHistory = true)))
        restart()
        registerFiles()

        assertEquals(listOf(pasted), actorsSent())
        assertEquals(StagedState.Registered, uploads.get("photo")!!.state)
    }

    @Test
    fun `the actors a file names do not pile up over many sessions, and the writer of the link stays`() {
        val link = "![mint](garten/minze.jpg)"
        val (first) = writeInSessions("home", link)
        stagePhotoRegistered(first)

        repeat(12) { session ->
            val (actorId) = writeInSessions("home", "$link " + "x".repeat(session + 1))
            local.onActorAdded(anna, "home", CopyLineage(actorId, "e1", keepsHistory = true))
            registerFiles()
            val named = uploads.get("photo")!!.documents.map { it.actorId }
            assertTrue(first in named)
            assertTrue(named.size <= 3, "session $session: ${named.size}")
        }
        // the link moves to another session
        val (_, pasted) = writeInSessions("home", "cut", "cut $link")
        restart()
        registerFiles()
        assertTrue(pasted in uploads.get("photo")!!.documents.map { it.actorId })
        assertTrue(pasted in actorsSent())
    }

    @Test
    fun `a page connects after the time limit also when its file takes longer to look at`() {
        val link = "![mint](garten/minze.jpg)"
        val (first) = writeInSessions("home", link)
        stagePhotoRegistered(first)
        writeInSessions("home", "cut", "cut $link")
        restart()
        val slow = CountDownLatch(1)
        copies.onLoad = { slow.await(20, TimeUnit.SECONDS) }
        val gate = PendingRegistrations({ completingTarget() }, scope, device = { null }, timeoutMs = 100, clock = { now })
        try {
            runBlocking { withTimeout(5_000) { gate.awaitRegistered(anna) } }
            assertEquals(1, api.registrations.size)
        } finally {
            slow.countDown()
        }
        copies.onLoad = null

        // only the one time: it registers with the next page
        runBlocking { PendingRegistrations({ completingTarget() }, scope, device = { null }, clock = { now }).awaitRegistered(anna) }
        assertEquals(2, api.registrations.size)
    }

    @Test
    fun `an item that is done stays done since the first time`() {
        val item = SentItem(reservationId = "photo", owner = anna, type = "resource", path = "garten/minze.jpg", doneAt = 5, namedAt = 4)
        sentItems.add(item)
        sentItems.add(item.copy(doneAt = 9, namedAt = 8))
        assertEquals(5, sentItems.ofOwner(anna).single().doneAt)
        assertEquals(4, sentItems.ofOwner(anna).single().namedAt)
    }

    @Test
    fun `the actor a page got for one account does not go along for another one`() {
        val ben = UploadOwner("wiki:443", "ben")
        writeUnsent("home", "[mint](garten/minze.md)")
        local.onLineageChanged(ben, "home", CopyLineage(NEW_ACTOR, "e2"), "[mint](garten/minze.md)")
        local.create(PageKind.Page, "minze", "s-garten")
        pages.contents.insertOrUpdate(documentId = "home", text = "[mint](garten/minze.md)")
        api.register = { done(it.reservationId, it.path) }

        register()

        assertEquals(listOf(copies.load("home")!!.actorId), linksSent().map { it.second })
    }

    @Test
    fun `a page that is gone does not keep the links of the others from the server`() {
        writeUnsent("home", "![mint](garten/minze.jpg)")
        writeUnsent("beet", "![mint](minze.jpg)")
        stagePhoto()
        api.register = { fileDone(it.reservationId, it.path) }
        registerFiles()
        rebased("home", "![mint](garten/minze.jpg)")
        rebased("beet", "![mint](minze.jpg)")
        storeSynced("beet", "")
        local.storeTree(tree(folder = null), requestedAt = now)

        registerFiles()

        assertEquals(listOf("home"), linksSent().map { it.first })
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `the links of a page that waits for the user stay until the user decides, without a try in between`() {
        writeUnsent("home", "![mint](garten/minze.jpg)")
        writeUnsent("beet", "![mint](minze.jpg)")
        stagePhoto()
        rebased("beet", "![mint](minze.jpg)")
        now += 1_000
        local.storeTree(tree(folder = null), requestedAt = now)
        assertTrue(local.get("beet")!!.isDeletedOnServer)

        api.register = { fileDone(it.reservationId, "garten/minze-2.jpg") }
        registerFiles()
        registerFiles()
        assertEquals(1, api.registrations.size, "the server would refuse the links of a page it does not have")
        assertTrue(local.dueSent().isEmpty())
        assertFalse(local.hasWaiting(), "only the user can go on")

        // the other page is not kept waiting, and its answer does not take the links that wait
        rebased("home", "![mint](garten/minze.jpg)")
        registerFiles()
        assertEquals(listOf(Triple("home", NEW_ACTOR, "index.md")), linksSent())
        assertEquals(listOf("beet"), sentItems.ofOwner(anna).single().waiting.map { it.id })

        local.retry("beet")
        val again = local.renew("beet")
        val actor = copies.load(again)!!.actorId
        api.register = { if (it.reservationId == again) done(again, it.path) else fileDone(it.reservationId, "garten/minze-2.jpg") }
        registerFiles()
        assertEquals(listOf(again to actor), linksSent().map { it.first to it.second })
        assertEquals("photo", api.registrations.last().single().reservationId)
        assertFalse(local.hasWaiting())
    }

    /** the photo is done under another name while "beet", which links to it, waits for the user */
    private fun photoIsDoneWhileBeetWaits() {
        writeUnsent("beet", "![mint](minze.jpg)")
        stagePhoto()
        rebased("beet", "![mint](minze.jpg)")
        now += 1_000
        local.storeTree(tree(folder = null), requestedAt = now)
        api.register = { if (it.type == ReservationItemModel.TYPE_RESOURCE) fileDone(it.reservationId, "garten/minze-2.jpg") else done(it.reservationId, it.path) }
        registerFiles()
        assertEquals(listOf("beet"), sentItems.ofOwner(anna).single().waiting.map { it.id })
        api.registrations.clear()
        now += 1_000
    }

    private fun photoLinksSent() = api.registrations.flatten().filter { it.reservationId == "photo" }.flatMap { it.documents.orEmpty() }.map { it.id }

    @Test
    fun `a link typed after the file was done is left alone when the page gets a new id`() {
        photoIsDoneWhileBeetWaits()
        type("beet", "![mint](minze.jpg) ![of Ben, typed later](minze.jpg)")

        local.retry("beet")
        local.renew("beet")
        registerFiles()
        registerFiles()

        assertEquals(emptyList(), photoLinksSent())
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `a link typed after the page got its new id is left alone too`() {
        photoIsDoneWhileBeetWaits()
        local.retry("beet")
        val again = local.renew("beet")
        type(again, "![mint](minze.jpg) ![of Ben, typed later](minze.jpg)")

        registerFiles()
        registerFiles()

        assertEquals(emptyList(), photoLinksSent())
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `a link typed after the file was done is left alone when someone restores the page`() {
        photoIsDoneWhileBeetWaits()
        type("beet", "![mint](minze.jpg) ![of Ben, typed later](minze.jpg)")

        now += 1_000
        local.storeTree(tree(), requestedAt = now)
        registerFiles()

        assertEquals(emptyList(), photoLinksSent())
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `a page that someone restores sends its links when nothing was typed since`() {
        photoIsDoneWhileBeetWaits()

        now += 1_000
        local.storeTree(tree(), requestedAt = now)
        registerFiles()

        assertEquals(listOf("beet"), photoLinksSent())
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `after the clock was set back, the links that waited are left alone`() {
        photoIsDoneWhileBeetWaits()
        local.storeTree(tree(), requestedAt = now)
        now = 500
        type("beet", "![mint](minze.jpg) ![of Ben, typed later](minze.jpg)")

        registerFiles()

        assertEquals(emptyList(), photoLinksSent())
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `when the server refuses the links of one page, those of another still wait`() {
        photoIsDoneWhileBeetWaits()
        writeUnsent("home", "![mint](garten/minze.jpg)")
        sentItems.update("photo") { it.copy(doneAt = now, namedAt = now) }
        rebased("home", "![mint](garten/minze.jpg)")
        api.register = { rejected(it.reservationId, ReservationReason.FORBIDDEN) }

        registerFiles()

        assertEquals(listOf("home"), photoLinksSent())
        assertEquals(listOf("beet"), sentItems.ofOwner(anna).single().waiting.map { it.id })
    }

    @Test
    fun `the links of a page the user discards are given up`() {
        writeUnsent("home", "![mint](garten/minze.jpg)")
        writeUnsent("beet", "![mint](minze.jpg)")
        stagePhoto()
        rebased("beet", "![mint](minze.jpg)")
        now += 1_000
        local.storeTree(tree(folder = null), requestedAt = now)
        api.register = { fileDone(it.reservationId, "garten/minze-2.jpg") }
        registerFiles()

        local.discard("beet")
        registerFiles()

        assertEquals(1, api.registrations.size)
        assertTrue(sentItems.ofOwner(anna).none { it.isWaiting })
        assertFalse(local.hasWaiting())
    }

    @Test
    fun `the run that sent a file tells the server of the links of other pages too`() {
        writeUnsent("home", "![mint](garten/minze.jpg)")
        writeUnsent("beet", "![mint](minze.jpg)")
        stagePhoto()
        rebased("beet", "![mint](minze.jpg)")
        api.register = { item ->
            if (api.chunks.isEmpty()) ReservationResultModel(item.reservationId, ReservationState.REGISTERED, path = item.path, id = "1")
            else fileDone(item.reservationId, item.path)
        }

        val result = runBlocking {
            SendStagedFiles(PendingRegistrations({ target() }, scope, device = { null }, clock = { now }))(completingTarget())
        }

        assertEquals(SendStagedFiles.Result.Finished, result)
        assertTrue(uploads.all.isEmpty())
        assertEquals(listOf("home", "beet"), api.registrations.map { it.single().documents!!.single().id })
        assertFalse(local.hasWaiting())
    }

    private fun retryPhoto() = runBlocking { OwnStagedFiles(uploads, { anna }, {}, { target() }).retry("photo") }

    @Test
    fun `a file whose page was deleted goes on with the page that links to it, once the user tries again`() {
        writeUnsent("beet", "![mint](minze.jpg)")
        stagePhoto()
        rebased("beet", "![mint](minze.jpg)")
        api.register = { rejected(it.reservationId, ReservationReason.PAGE_DELETED) }
        registerFiles()
        assertEquals(StagedState.Rejected, uploads.get("photo")!!.state)
        api.register = null

        retryPhoto()
        registerFiles()

        assertEquals(listOf(Triple("beet", NEW_ACTOR, "garten/beet.md")), linksSent())
        assertEquals(StagedState.Registered, uploads.get("photo")!!.state)
        assertTrue(uploads.get("photo")!!.addedLinks.isEmpty())
    }

    @Test
    fun `a file whose page was deleted does not go on with a page the server does not have`() {
        writeUnsent("beet", "![mint](minze.jpg)")
        stagePhoto()
        rebased("beet", "![mint](minze.jpg)")
        now += 1_000
        local.storeTree(tree(folder = null), requestedAt = now)
        uploads.update("photo") { it.copy(state = StagedState.Rejected, reason = ReservationReason.PAGE_DELETED) }

        retryPhoto()
        assertEquals(listOf("home"), uploads.get("photo")!!.documents.map { it.id })
        assertEquals(listOf("beet"), uploads.get("photo")!!.addedLinks.map { it.id })

        local.discard("beet")
        uploads.update("photo") { it.copy(state = StagedState.Rejected, reason = ReservationReason.PAGE_DELETED) }
        retryPhoto()
        assertTrue(uploads.get("photo")!!.addedLinks.isEmpty(), "no page links to it any more")
    }

    @Test
    fun `of several pages the one that may still be there learns of the file once it is done`() {
        writeUnsent("beet", "![mint](minze.jpg)")
        val gone = LinkingPage("gone", OLD_ACTOR, "gone.md", "garten/minze.jpg")
        stagePhoto()
        uploads.update("photo") {
            it.copy(documents = it.documents + gone, state = StagedState.Rejected, reason = ReservationReason.PAGE_DELETED)
        }
        rebased("beet", "![mint](minze.jpg)")

        retryPhoto()

        assertEquals(listOf("beet"), uploads.get("photo")!!.documents.map { it.id })
        assertEquals(listOf("home"), uploads.get("photo")!!.addedLinks.map { it.id })
    }

    @Test
    fun `records of another account stay out`() {
        records.put(StagedPage(id = "bens", owner = UploadOwner("wiki:443", "ben"), kind = PageKind.Page, path = "ben.md"))

        local.storeTree(tree(), requestedAt = now)

        assertFalse("ben" in storedTree())
        assertNull(local.get("bens"))
    }

    @Test
    fun `the next registration writes an answer into the copy that did not get there, also with nothing to register`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        copies.full = true
        api.register = { item -> done(item.reservationId, item.path).also { files.save(page, typed(page, "typed later")) } }
        register()
        restart()
        now = 9_000_000
        local.storeTree(tree(more = arrayOf(page)), requestedAt = now)
        assertTrue(local.due().isEmpty())
        assertTrue(local.needsRepair())

        register()

        assertFalse(copies.load(page)!!.isUnregistered)
        assertEquals("typed later", textOf(page))
        assertTrue(page in copies.unsyncedIds.value, "the background upload takes it from here")
        assertFalse(local.needsRepair())
    }

    @Test
    fun `the record of a page stays until its copy has the answer`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        api.register = { done(it.reservationId, it.path) }
        copies.full = true
        register()
        now = 9_000_000
        local.storeTree(tree(more = arrayOf(page)), requestedAt = now)

        local.repair()
        assertNotNull(local.get(page))

        copies.full = false
        local.repair()
        assertNull(local.get(page))
        assertFalse(copies.load(page)!!.isUnregistered)
    }

    @Test
    fun `a page whose answer got lost, and that was deleted and restored on the server, still syncs`() = runBlocking {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        type(page, "my text")
        api.registrationFailure = { 0 }
        register()
        api.registrationFailure = null
        api.register = { rejected(it.reservationId, ReservationReason.PAGE_DELETED) }
        now += 9_000_000
        register()
        assertEquals(LocalPageState.Deleted, local.get(page)!!.localState())

        now += 1_000
        local.storeTree(tree(more = arrayOf(page)), requestedAt = now)
        assertEquals(DiscardOutcome.NeedsConnection, discardLocal(local, page) { }, "the server has it")
        api.register = { done(it.reservationId, it.path) }
        register()

        assertEquals("epoch-of-server", withTimeout(1_000) { local.awaitAdoption(page) }.epoch)
        assertFalse(copies.load(page)!!.isUnregistered)
        assertEquals("my text", textOf(page))
    }

    @Test
    fun `a copy that can't be read for a moment is not replaced with the older stored text`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        type(page, "my text")
        api.register = { done(it.reservationId, it.path) }
        copies.unreadable = 1
        register()
        assertTrue(api.registrations.isEmpty())
        assertEquals(LocalPageState.Waiting, local.get(page)!!.localState())

        now += 9_000_000
        register()

        assertEquals("my text", textOf(page))
        assertEquals(PageState.Done, local.get(page)!!.state)
    }

    @Test
    fun `a broken copy keeps no other page waiting, and is kept when its page goes on with the stored text`() {
        val broken = local.create(PageKind.Page, "minze", "s-garten")
        val copy = copies.load(broken)!!
        copies.save(broken, StoredDocument(ByteArray(20) { 1 }, copy.actorId, copy.epoch, copy.serverHeads, copy.heads, copy.origin))
        val other = local.create(PageKind.Page, "salbei", "s-garten")
        api.register = { done(it.reservationId, it.path) }

        register()
        assertEquals(PageState.Done, local.get(other)!!.state)
        assertEquals(LocalPageState.Waiting, local.get(broken)!!.localState())

        repeat(2) {
            now += 9_000_000
            register()
        }
        assertTrue(local.get(broken)!!.needsNewId)
        val renewed = local.renew(broken)
        assertEquals("---\ntitle: minze\n---\n\n", textOf(renewed))
        assertEquals(1, files.backups().size, "nothing is deleted that could not be read")
    }

    @Test
    fun `the user is told when a page goes on with an earlier text`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        type(page, "my text")
        repeat(3) {
            copies.unreadable = 1
            register()
            now += 9_000_000
        }
        assertTrue(local.get(page)!!.needsNewId)
        copies.unreadable = 1

        val renewed = local.renew(page)

        assertTrue(local.get(renewed)!!.earlierTextNotice)
        assertTrue(local.get(renewed)!!.needsAttention)
        api.register = { done(it.reservationId, it.path) }
        register()
        now += 1_000
        local.storeTree(tree(more = arrayOf(renewed)), requestedAt = now)
        now += 9_000_000_000
        local.repair()
        assertTrue(local.get(renewed)!!.showsOnUploads, "the notice outlives the registration")
        local.onNoticeSeen(renewed)
        local.repair()
        assertNull(local.get(renewed))
    }

    @Test
    fun `only failures in a row make a copy unreadable`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        repeat(4) {
            copies.unreadable = 1
            assertNull(local.prepare(local.get(page)!!))
            assertNotNull(local.prepare(local.get(page)!!))
        }
        assertEquals(PageState.Staged, local.get(page)!!.state)
    }

    @Test
    fun `an unreadable page that may be on the server waits for the user, and never gets there twice on its own`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        type(page, "my text")
        records.update(page) { it.copy(sent = true) }
        api.register = { done(it.reservationId, it.path) }
        repeat(3) {
            now += 9_000_000
            copies.unreadable = 1
            register()
        }
        assertEquals(LocalPageState.Refused, local.get(page)!!.localState())
        assertEquals(LocalPages.REASON_UNREADABLE, local.get(page)!!.reason)
        assertFalse(local.get(page)!!.needsNewId)

        // it can be read again: the same registration has the same answer
        local.retry(page)
        assertTrue(local.get(page)!!.sent)
        register()
        assertEquals(listOf(page), api.registrations.flatten().map { it.reservationId })
        assertEquals(PageState.Done, local.get(page)!!.state)
    }

    @Test
    fun `an unreadable page that may be on the server goes on with the stored text once the user wants it`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        records.update(page) { it.copy(sent = true) }
        File(directory, "copies/$page.json").writeText("no json")
        repeat(3) {
            now += 9_000_000
            register()
        }
        assertEquals(LocalPages.REASON_UNREADABLE, local.get(page)!!.reason)

        local.retry(page)

        assertTrue(local.get(page)!!.needsNewId)
        assertTrue(local.get(local.renew(page))!!.earlierTextNotice)
    }

    @Test
    fun `a deleted page without a copy is not doubled when the server gets it back`() {
        pages.contents.insertOrUpdate(documentId = "beet", text = "# Beet")
        local.onDeletedOnServer("beet", "# Beet")
        restart()
        now = 2_000
        local.storeTree(tree(folder = null), requestedAt = now)
        local.repair()
        assertFalse(copies.contains("beet"))

        now = 9_000_000
        local.storeTree(tree(), requestedAt = now)
        register()
        local.repair()

        assertTrue(api.registrations.isEmpty())
        assertTrue(local.all().isEmpty())
        assertEquals("beet", local.currentIdOf("beet"))
        assertEquals(setOf("index", "garten/", "garten/beet"), storedTree())
    }

    @Test
    fun `a page of the server never registers under its id, whatever its copy says`() {
        local.onDeletedOnServer("beet", "# Beet")
        copies.save("beet", newStoredPage("beet", "# Beet", anna.origin))

        now = 9_000_000
        local.storeTree(tree(), requestedAt = now)
        register()

        assertTrue(api.registrations.isEmpty())
        assertEquals(PageState.Done, local.get("beet")?.state ?: PageState.Done)
    }

    @Test
    fun `a tree asked for before the delete does not bring the page back`() {
        storeSynced("beet", "# Beet")
        now = 5_000
        local.onDeletedOnServer("beet", "# Beet")

        local.storeTree(tree(), requestedAt = 4_000)
        assertEquals(LocalPageState.Deleted, local.get("beet")!!.localState())
        now = 7_000
        local.storeTree(tree(folder = null), requestedAt = 6_000)
        assertEquals(LocalPageState.Deleted, local.get("beet")!!.localState())
        assertTrue("garten/beet" in storedTree())

        // when the tree without the page was asked for counts, not when it arrived
        storeSynced("home", "text")
        type("home", "text and mine")
        now = 20_000
        local.storeTree(SectionEntity(id = "root", name = "docs"), requestedAt = 10_000)
        assertEquals(LocalPageState.Deleted, local.get("home")!!.localState())
        local.storeTree(tree(folder = null), requestedAt = 15_000)
        assertNull(local.get("home")?.localState())
    }

    @Test
    fun `a clock that is set back does not keep a restored page deleted`() {
        for (restarts in listOf(false, true)) {
            now = 10_000_000
            local.onDeletedOnServer("beet", "# Beet")
            assertEquals(LocalPageState.Deleted, local.get("beet")!!.localState())
            now = 2_000
            ticks = 10_000_500
            if (restarts) restart()

            local.storeTree(tree(), requestedAt = if (restarts) 5 else ticks)

            assertNull(local.get("beet")?.localState())
        }
    }

    @Test
    fun `a page the server took is not lost to a clock that is set back`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        api.register = { done(it.reservationId, it.path) }
        now = 10_000_000
        register()
        now = 2_000
        ticks = 10_000_500

        local.storeTree(tree(), requestedAt = ticks)

        // it was deleted there meanwhile
        assertFalse("garten/minze" in storedTree())
        assertTrue(local.get(page)?.settled != false)
    }

    /** a new page the server took without an answer that got here, and whose copy broke then */
    private fun createdWithoutAnswer(): String {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        type(page, "my text")
        records.update(page) { it.copy(sent = true) }
        File(directory, "copies/$page.json").writeText("no json")
        repeat(3) {
            now += 9_000_000
            register()
        }
        assertEquals(LocalPages.REASON_UNREADABLE, local.get(page)!!.reason)
        api.register = { done(it.reservationId, it.path) }
        return page
    }

    @Test
    fun `an unreadable page that turns up in the tree is that of the server, and the user is told`() {
        val page = createdWithoutAnswer()

        now += 1_000
        local.storeTree(tree(more = arrayOf(page)), requestedAt = now)
        register()

        assertNull(local.get(page)!!.localState())
        assertTrue(local.get(page)!!.earlierTextNotice)
        assertFalse(copies.contains(page))
        assertEquals(1, files.backups().size)
        assertTrue(api.registrations.isEmpty())
        assertEquals(setOf("index", "garten/", "garten/beet", "garten/$page"), storedTree())

        local.onNoticeSeen(page)
        local.repair()
        assertNull(local.get(page))
    }

    @Test
    fun `trying an unreadable page again that the tree has already does not double it`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        records.update(page) { it.copy(sent = true) }
        File(directory, "copies/$page.json").writeText("no json")
        now += 1_000
        // the tree comes first, then the copy is found to be broken
        local.storeTree(tree(more = arrayOf(page)), requestedAt = now)
        repeat(3) {
            now += 9_000_000
            register()
        }
        assertEquals(LocalPages.REASON_UNREADABLE, local.get(page)!!.reason)

        local.retry(page)

        assertNull(local.get(page)!!.localState())
        assertTrue(local.get(page)!!.earlierTextNotice)
        assertTrue(local.due().isEmpty())
    }

    @Test
    fun `an unreadable page in the tree that can be read again registers under its id`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        type(page, "my text")
        records.update(page) { it.copy(sent = true) }
        repeat(3) {
            now += 9_000_000
            copies.unreadable = 1
            register()
        }
        assertEquals(LocalPages.REASON_UNREADABLE, local.get(page)!!.reason)
        api.register = { done(it.reservationId, it.path) }

        now += 1_000
        local.storeTree(tree(more = arrayOf(page)), requestedAt = now)
        register()

        assertEquals(listOf(page), api.registrations.flatten().map { it.reservationId })
        assertFalse(copies.load(page)!!.isUnregistered)
        assertEquals("my text", textOf(page))
        assertFalse(local.get(page)!!.earlierTextNotice)
    }

    @Test
    fun `an error of the database before a damaged copy is read again ends nothing`() = runTest {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        damage(page)
        val uncaught = mutableListOf<Throwable>()
        val ownScope = CoroutineScope(
            UnconfinedTestDispatcher(testScheduler) + SupervisorJob() + CoroutineExceptionHandler { _, e -> uncaught += e }
        )
        val registrations = PendingRegistrations(
            { target() }, ownScope, device = { null }, clock = { now }, io = UnconfinedTestDispatcher(testScheduler),
        )
        registrations.registerNow(target())

        boxStore.close()
        now += 20_000
        advanceTimeBy(20_001)

        ownScope.cancel()
        assertEquals(emptyList(), uncaught)
    }

    @Test
    fun `a damaged copy is read three times within a minute, then the page goes on`() = runTest {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        damage(page)
        val registrations = PendingRegistrations(
            { target() }, backgroundScope, device = { null }, clock = { now },
            io = UnconfinedTestDispatcher(testScheduler),
        )

        registrations.registerNow(target())
        repeat(2) {
            assertEquals(PageState.Staged, local.get(page)!!.state)
            now += 20_000
            advanceTimeBy(20_001)
        }

        assertEquals(ReservationReason.ID_EXISTS, local.get(page)!!.reason)
        assertTrue(local.get(page)!!.needsNewId)
    }

    @Test
    fun `the copy of a page that turns up in the tree stays while the storage only does not give it`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        type(page, "my text")
        records.update(page) { it.copy(sent = true) }
        copies.unreadable = Int.MAX_VALUE
        repeat(3) {
            now += 9_000_000
            register()
        }
        assertEquals(LocalPages.REASON_UNREADABLE, local.get(page)!!.reason)

        now += 1_000
        local.storeTree(tree(more = arrayOf(page)), requestedAt = now)

        assertTrue(copies.contains(page))
        assertTrue(files.backups().isEmpty())
        assertEquals(LocalPages.REASON_UNREADABLE, local.get(page)!!.reason)
    }

    @Test
    fun `the text of the server does not take the place of text it does not have`() {
        storeSynced("beet", "# Beet")
        assertTrue(local.storeServerText("beet", "# Beet from the server"))
        assertTrue(local.storeServerText("home", "# Home"), "a page without a copy")

        type("beet", "# Beet and mine")
        local.storeText("beet", "# Beet and mine")
        assertFalse(local.storeServerText("beet", "# Beet"))
        damage("beet")
        assertFalse(local.storeServerText("beet", "# Beet"))

        assertEquals("# Home", pages.contents.findByDocumentId("home")!!.text)
        assertEquals(UnreadableCopy.SetAside, local.onUnreadable("beet"))
        assertEquals("# Beet and mine", copies.keptTexts("beet").single().text)
    }

    @Test
    fun `a page given up does not come back with an older tree that still has it`() {
        fun givenUp() {
            storeSynced("beet", "text")
            type("beet", "text and mine")
            now += 1_000
            local.onDeletedOnServer("beet", "text and mine")
            // a tree from before the delete, once before and once after the user gives the page up
            local.storeTree(tree(), requestedAt = now - 500)
            assertTrue(local.discard("beet"))
            assertFalse("garten/beet" in storedTree())
            local.storeTree(tree(), requestedAt = now - 400)
            assertFalse("garten/beet" in storedTree())
        }
        givenUp()
        // the editor that had it open writes its copy once more
        restoreDiscardedCopy("beet", "text and mine")
        assertTrue(local.isDiscarded("beet"))
        local.dropDiscarded("beet")
        assertFalse(copies.contains("beet"))
        now += 1_000
        local.storeTree(tree(folder = null), requestedAt = now)
        assertNull(local.get("beet"))

        // the server has it again, and deletes it again: that is no longer what the user gave up
        now += 1_000
        local.storeTree(tree(), requestedAt = now)
        assertTrue("garten/beet" in storedTree())
        now += 1_000
        local.storeTree(tree(folder = null), requestedAt = now)
        assertFalse(local.isDiscarded("beet"))
    }

    /** the copy as a session that still has the page open would write it */
    private fun restoreDiscardedCopy(id: String, text: String) {
        storeSynced(id, "text")
        type(id, text)
    }

    @Test
    fun `a page counts as given up by what this run knows, or by its record while its copy is still there`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        assertFalse(local.isDiscarded(page))
        // only this run knows it
        assertTrue(local.discard(page))
        assertTrue(records.discarded(anna.origin).isEmpty())
        assertTrue(local.isDiscarded(page))
        restart()
        assertFalse(local.isDiscarded(page), "nothing is left of it")

        // only the record knows it
        val other = local.create(PageKind.Page, "salbei", "s-garten")
        records.update(other) { it.copy(state = PageState.Discarded) }
        assertTrue(local.isDiscarded(other))
        assertFalse(local.isDiscarded("beet"))
        local.repair()
        assertFalse(local.isDiscarded(other))
    }

    @Test
    fun `a page that is back is never taken for one the user gave up`() {
        storeSynced("beet", "text")
        type("beet", "text and mine")
        copies.keepText(KeptText("beet", "kept", 1, anna.origin))
        local.onDeletedOnServer("beet", "text and mine")
        now += 1_000
        local.storeTree(tree(), requestedAt = now)
        local.repair()
        assertNull(local.get("beet"))

        assertFalse(local.isDiscarded("beet"))
        local.dropDiscarded("beet")
        assertEquals("text and mine", textOf("beet"))
        assertEquals(1, copies.keptTexts("beet").size)

        // given up, and restored on the server afterwards
        local.onDeletedOnServer("beet", "text and mine")
        assertTrue(local.discard("beet"))
        assertTrue(local.isDiscarded("beet"))
        now += 1_000
        local.storeTree(tree(), requestedAt = now)
        storeSynced("beet", "from the server")
        assertFalse(local.isDiscarded("beet"))
        local.dropDiscarded("beet")
        assertEquals("from the server", textOf("beet"))
    }

    @Test
    fun `a page whose copy could not be removed counts as given up after a restart too`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        assertFalse(local.isDiscarded(page))
        copies.onDiscard = { throw IOException("killed") }
        local.discard(page)
        restart()
        assertTrue(local.isDiscarded(page))
    }

    @Test
    fun `an answer whose record ended already is read from the copy`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        api.register = { done(it.reservationId, it.path) }
        register()
        val epoch = copies.load(page)!!.epoch
        now = 9_000_000
        local.storeTree(tree(more = arrayOf(page)), requestedAt = now)
        local.repair()
        assertNull(local.get(page))

        assertEquals(epoch, runBlocking { withTimeout(5_000) { local.awaitAdoption(page) } }.epoch)
    }

    @Test
    fun `what was created before the first sign-in is still listed by work that began before it`() {
        val nobody = LocalPages(UploadOwner(anna.origin, ""), records, pages, copies, uploads, sentItems, newId = { "new-${++ids}" }, clock = { now }, ticks = { ticks })
        val page = nobody.create(PageKind.Page, "minze", "s-garten")
        assertEquals(listOf(page), nobody.all().map { it.id })
        assertTrue(local.all().isEmpty())

        records.update(page) { it.copy(owner = anna) }

        assertEquals(listOf(page), nobody.all().map { it.id })
        nobody.reject(page, ReservationReason.ID_EXISTS, null)
        val renewed = nobody.renew(page)
        assertEquals(anna, local.get(renewed)!!.owner)
        assertTrue("garten/minze" in storedTree())
        // another server in the same database
        records.put(StagedPage(id = "else", owner = UploadOwner("other:443", "ben"), kind = PageKind.Page, path = "ben.md"))
        assertEquals(listOf(renewed), nobody.all().map { it.id })
    }

    @Test
    fun `a deleted page keeps the name the server showed, also under its new id`() {
        fun titled() = tree(folder = null).apply {
            subsections.add(SectionEntity(id = "s-garten", name = "garten").apply {
                documents.add(DocumentEntity(id = "beet", name = "beet", title = "Rote Beete"))
            })
        }
        fun shown() = pages.documents.standardOperation().all.single { it.name == "beet" }.title
        now = 2_000
        local.storeTree(titled(), requestedAt = now)
        local.onDeletedOnServer("beet", "# Rote Beete")
        assertEquals("Rote Beete", shown())
        assertEquals("Rote Beete", local.get("beet")!!.shownName)
        now = 3_000
        local.storeTree(tree(folder = null), requestedAt = now)
        assertEquals("Rote Beete", shown())

        // the tree told of it first
        now = 4_000
        local.storeTree(titled(), requestedAt = now)
        storeSynced("beet", "text")
        type("beet", "text and mine")
        now = 5_000
        local.storeTree(tree(folder = null), requestedAt = now)
        assertEquals("Rote Beete", shown())

        local.retry("beet")
        val renewed = local.renew("beet")
        assertEquals("Rote Beete", local.get(renewed)!!.shownName)
        assertEquals("Rote Beete", shown())
    }

    @Test
    fun `an unreadable copy is kept aside, not deleted`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        local.reject(page, ReservationReason.BLOCKED, null)
        File(directory, "copies/$page.json").writeText("no json")

        assertTrue(local.discard(page))

        assertNull(local.get(page))
        assertFalse(copies.contains(page))
        assertEquals(1, files.backups().size)
    }

    @Test
    fun `text pasted with carriage returns reaches the server, also from a copy that has them`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        type(page, "one\r\ntwo\rthree")
        api.register = { done(it.reservationId, it.path) }

        register()

        val sent = AutomergeTextDocument.load(Base64.getDecoder().decode(api.registrations.single().single().documentState))
        assertEquals("one\ntwo\nthree", sent.text)
        assertFalse(copies.load(page)!!.hasUnsyncedChanges)
    }

    @Test
    fun `all kept texts follow to the new id, also when the app ends in between`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        copies.keepText(KeptText(page, "one", 1, anna.origin))
        copies.keepText(KeptText(page, "two", 2, anna.origin))
        local.reject(page, ReservationReason.ID_EXISTS, null)
        copies.endsAtKeptText = 2
        assertFailsWith<IOException> { local.renew(page) }

        restart()
        local.repair()

        val renewed = local.currentIdOf(page)
        assertNotEquals(page, renewed)
        assertEquals(listOf("one", "two"), copies.keptTexts(renewed).map { it.text })
        assertTrue(copies.keptTexts(page).isEmpty())
    }

    @Test
    fun `a page discarded while the app ends stays discarded`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        copies.onDiscard = { throw IOException("killed") }
        assertTrue(local.discard(page))
        assertNull(local.get(page))
        assertFalse("garten/minze" in storedTree())

        restart()
        api.register = { done(it.reservationId, it.path) }
        local.storeTree(tree(), requestedAt = now)
        assertFalse("garten/minze" in storedTree())
        register()

        assertTrue(api.registrations.isEmpty())
        assertFalse(copies.contains(page))
        assertTrue(records.discarded(anna.origin).isEmpty())
    }

    @Test
    fun `a page whose registration starts while the user discards it is asked for`() = runBlocking {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        assertNotNull(local.prepare(local.get(page)!!))
        assertFalse(local.discard(page), "it may have reached the server")
        assertNotNull(local.get(page))

        // the other way round: nothing of a page that is given up goes out
        val other = local.create(PageKind.Page, "salbei", "s-garten")
        val due = local.get(other)!!
        assertTrue(local.discard(other))
        assertNull(local.prepare(due))
        assertFalse(copies.contains(other))
    }

    @Test
    fun `the copy of a discarded page that was on the server is kept aside`() {
        storeSynced("beet", "text")
        type("beet", "text and mine")
        local.storeTree(tree(folder = null), requestedAt = now)
        assertEquals(LocalPageState.Deleted, local.get("beet")!!.localState())

        assertTrue(local.discard("beet"))

        assertFalse(copies.contains("beet"))
        assertEquals(1, files.backups().size, "the server can restore the page")
    }

    @Test
    fun `what was typed while the page got its new id goes there`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        type(page, "my text")
        local.reject(page, ReservationReason.ID_EXISTS, null)
        val renewed = local.renew(page)

        assertEquals(renewed, local.renew(page, typed = "my text, and more"))

        assertEquals("my text, and more", textOf(renewed))
        assertTrue(copies.load(renewed)!!.isUnregistered)
    }

    @Test
    fun `a server without space, or with an error, gets the page again later`() {
        listOf(ReservationReason.QUOTA, ReservationReason.INTERNAL).forEach { reason ->
            val page = local.create(PageKind.Page, "minze $reason", "s-garten")
            api.register = { rejected(it.reservationId, reason) }
            register()
            assertEquals(LocalPageState.Waiting, local.get(page)!!.localState())
            assertTrue(local.due().isEmpty(), "not at once")

            now += 9_000_000
            api.register = { done(it.reservationId, it.path) }
            register()
            assertEquals(PageState.Done, local.get(page)!!.state)
        }
    }

    @Test
    fun `an answer that lacks the epoch is none`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        api.register = { done(it.reservationId, it.path).copy(epoch = null) }

        register()

        assertEquals(PageState.Staged, local.get(page)!!.state)
        assertTrue(copies.load(page)!!.isUnregistered)
        assertTrue(local.due().isEmpty(), "it waits, the next answer can be the same")
        now += 9_000_000
        assertEquals(listOf(page), local.due().map { it.id })
    }

    /** a page the server has, with its copy in sync */
    private fun storeSynced(id: String, text: String) {
        val copy = newStoredPage(id, text, anna.origin)
        copies.save(id, StoredDocument(copy.documentState, copy.actorId, "e1", copy.heads!!, copy.heads, copy.origin))
    }

    /** cuts off the stored copy, like a write that did not get to the disk */
    private fun damage(id: String) = File(directory, "copies/$id.json").let { it.writeText(it.readText().dropLast(30)) }

    @Test
    fun `a damaged copy of a page of the server goes to the backups, with the text the device has kept for the user`() {
        storeSynced("beet", "# Beet")
        type("beet", "# Beet and mine")
        local.storeText("beet", "# Beet and mine")
        damage("beet")

        assertEquals(UnreadableCopy.SetAside, local.onUnreadable("beet"))

        assertFalse(copies.contains("beet"))
        assertEquals(1, files.backups().size)
        val kept = copies.keptTexts("beet").single()
        assertEquals("# Beet and mine", kept.text)
        assertTrue(kept.ofDamagedCopy)
        restart()
        assertTrue(copies.keptTexts("beet").single().ofDamagedCopy)
    }

    @Test
    fun `a copy that can't be read for a moment stays where it is`() {
        storeSynced("beet", "# Beet")
        type("beet", "# Beet and mine")
        assertEquals(UnreadableCopy.Readable, local.onUnreadable("beet"))
        copies.unreadable = 1
        assertEquals(UnreadableCopy.NotNow, local.onUnreadable("beet"))
        assertEquals("# Beet and mine", textOf("beet"))
        assertTrue(copies.keptTexts("beet").isEmpty())

        val page = local.create(PageKind.Page, "minze", "s-garten")
        copies.unreadable = 1
        assertEquals(UnreadableCopy.NotNow, local.onUnreadable(page))
        assertEquals(PageState.Staged, local.get(page)!!.state)
    }

    @Test
    fun `a damaged new page goes on with its stored text, on its own only when the server can't have it`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        local.storeText(page, "my text")
        damage(page)
        assertEquals(UnreadableCopy.StoredText, local.onUnreadable(page))
        assertTrue(copies.contains(page))
        val renewed = local.renew(page)
        assertEquals("my text", textOf(renewed))
        assertTrue(local.get(renewed)!!.earlierTextNotice)

        records.update(renewed) { it.copy(sent = true) }
        damage(renewed)
        assertEquals(UnreadableCopy.StoredText, local.onUnreadable(renewed))
        assertEquals(LocalPages.REASON_UNREADABLE, local.get(renewed)!!.reason)
        assertFalse(local.get(renewed)!!.needsNewId)
        assertTrue(local.discard(renewed))
        assertEquals(setOf("index", "garten/", "garten/beet"), storedTree())
        assertEquals(2, files.backups().size)
    }

    @Test
    fun `a damaged new page that the server has already is not doubled when it is opened`() {
        val page = createdWithoutAnswer()
        local.storeText(page, "my text")
        records.update(page) { it.retried().copy(sent = true) }
        now += 1_000
        local.storeTree(tree(more = arrayOf(page)), requestedAt = now)

        assertEquals(UnreadableCopy.SetAside, local.onUnreadable(page))

        assertEquals(PageState.Done, local.get(page)!!.state)
        assertEquals("my text", copies.keptTexts(page).single().text)
        assertTrue(local.due().isEmpty())
    }

    @Test
    fun `an unreadable page goes on with the text its editor shows, and there is nothing to tell`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        records.update(page) { it.copy(sent = true) }
        damage(page)
        local.onUnreadable(page)
        local.retry(page)

        val renewed = local.renew(page, typed = null, shown = "what the\r\neditor shows")

        assertEquals("what the\neditor shows", textOf(renewed))
        assertFalse(local.get(renewed)!!.earlierTextNotice)
        assertEquals(1, files.backups().size)
    }

    @Test
    fun `the text of a page that is gone or has another id is not stored again`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        local.reject(page, ReservationReason.ID_EXISTS, null)
        val renewed = local.renew(page)
        local.storeText(page, "late")
        assertNull(pages.contents.findByDocumentId(page))
        assertTrue(local.discard(renewed))
        local.storeText(renewed, "late")
        assertNull(pages.contents.findByDocumentId(renewed))
    }

    private fun failWith(error: Throwable?) {
        api.failure = error?.let { FuelError.wrap(it) }
    }

    @Test
    fun `a page whose registration never left the device does not count as sent`() {
        for (error in listOf(ConnectException("refused"), UnknownHostException("wiki"), NoRouteToHostException("no route"))) {
            val page = local.create(PageKind.Page, "minze", "s-garten")
            failWith(error)
            register()
            assertFalse(local.get(page)!!.sent, "$error")
            // so it can go without asking the server
            assertEquals(DiscardOutcome.Discarded, runBlocking { discardLocal(local, page) { register() } })
        }
    }

    @Test
    fun `a page that may have reached the server stays sent`() {
        val page = local.create(PageKind.Page, "minze", "s-garten")
        for (error in listOf(SocketTimeoutException("no answer"), IOException("reset"))) {
            records.update(page) { it.copy(sent = false) }
            failWith(error)
            register()
            assertTrue(local.get(page)!!.sent, "$error")
        }
        // that a later try does not get out says nothing about the one before
        failWith(ConnectException("refused"))
        register()
        assertTrue(local.get(page)!!.sent)
    }

    @Test
    fun `pages that reached the server together stay sent when the calls for each do not get out`() {
        val ids = listOf("minze", "salbei").map { local.create(PageKind.Page, it, "s-garten") }
        api.registrationFailure = { items ->
            failWith(ConnectException("refused"))
            500
        }
        register()
        assertEquals(2, api.registrations.size)
        assertTrue(ids.all { local.get(it)!!.sent })
    }

    private companion object {
        val OLD_ACTOR = "aa".repeat(16)
        val NEW_ACTOR = "bb".repeat(16)
    }
}
