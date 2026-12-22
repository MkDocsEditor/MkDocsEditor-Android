package de.markusressel.mkdocseditor.feature.uploads

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.HttpException
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.uploads.data.FileVersion
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingSource
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteState
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteStore
import de.markusressel.mkdocseditor.feature.uploads.data.ServerVersion
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.DeleteTarget
import de.markusressel.mkdocseditor.feature.uploads.domain.HashedFile
import de.markusressel.mkdocseditor.feature.uploads.domain.QueueDelete
import de.markusressel.mkdocseditor.feature.uploads.domain.QueuedDeleteActions
import de.markusressel.mkdocseditor.feature.uploads.domain.QueuedDeleteApi
import de.markusressel.mkdocseditor.feature.uploads.domain.QueuedDeletesOutcome
import de.markusressel.mkdocseditor.feature.uploads.domain.SendQueuedDeletes
import de.markusressel.mkdocseditor.feature.uploads.domain.sha256Of
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import de.markusressel.mkdocsrestclient.reference.ItemRefModel
import de.markusressel.mkdocsrestclient.resource.ConditionalDeleteAnswer
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** an in-memory [QueuedDeleteStore] */
internal class FakeQueuedDeleteStore : QueuedDeleteStore {
    private var nextId = 1L
    override val changes = MutableStateFlow<List<QueuedDelete>>(emptyList())
    val all: List<QueuedDelete> get() = changes.value

    override fun ofOwner(owner: UploadOwner) = all.filter { it.owner == owner }
    override fun get(delete: QueuedDelete) = all.firstOrNull(delete::isSame)
    fun get(id: Long) = all.firstOrNull { it.id == id }
    override fun add(delete: QueuedDelete): Long {
        val id = nextId++
        changes.value = all.filterNot { it.owner == delete.owner && it.resourceId == delete.resourceId } + delete.copy(id = id)
        return id
    }
    override fun update(delete: QueuedDelete, change: (QueuedDelete) -> QueuedDelete): QueuedDelete? {
        val old = get(delete) ?: return null
        val new = change(old)
        changes.value = all.map { if (it.id == delete.id) new else it }
        return new
    }
    fun update(id: Long, change: (QueuedDelete) -> QueuedDelete) = get(id)?.let { update(it, change) }
    override fun remove(delete: QueuedDelete): Boolean {
        val old = get(delete) ?: return false
        changes.value = all - old
        return true
    }
    fun remove(id: Long) = get(id)?.let(::remove) ?: false
}

class QueuedDeletesTest {

    private val anna = UploadOwner("wiki:443", "anna")
    private val ben = UploadOwner("wiki:443", "ben")
    private val store = FakeQueuedDeleteStore()
    private var now = 1_000_000L

    private val seenHash = "a".repeat(64)
    private val otherHash = "b".repeat(64)

    private fun page(id: String, internal: Boolean = false) = BacklinkModel(
        source = ItemRefModel("document", id, "$id.md", id), kind = "image", line = 1, column = 1, destination = "x.jpg",
        anchor = "", target = ItemRefModel("resource", "r1", "x.jpg", "x.jpg"), internal = internal,
    )

    private fun httpError(status: Int): FuelError =
        FuelError.wrap(HttpException(status, "error"), Response(url = URL("http://localhost/"), statusCode = status))

    private val noResponse: FuelError = FuelError.wrap(java.net.ConnectException("offline"))

    /** what the server has and answers */
    private inner class FakeApi : QueuedDeleteApi {
        var links: Result<List<BacklinkModel>, FuelError> = Result.success(listOf(page("p1")))
        var modtime = Date(5)
        var filesize = 10L
        var hash = seenHash
        var answers = ArrayDeque<Result<ConditionalDeleteAnswer, FuelError>>()
        val deletes = mutableListOf<String>()
        var hashed = 0
        /** the bytes downloaded, null for the size of the file */
        var length: Long? = null
        /** runs while the links are read, and while the file downloads */
        var duringBacklinks: () -> Unit = {}
        var duringDownload: () -> Unit = {}

        override suspend fun backlinks(resourceId: String) = links.also { duringBacklinks() }
        /** the answer about the other file of a [QueuedDelete.sameAs] */
        var other: Result<ResourceModel, FuelError>? = null
        override suspend fun resource(resourceId: String): Result<ResourceModel, FuelError> =
            other?.takeIf { resourceId == "r3" } ?: Result.success(ResourceModel(type = "resource", id = resourceId, name = "x.jpg", filesize = filesize, modtime = modtime))
        override suspend fun sha256(resourceId: String): Result<HashedFile, FuelError> {
            hashed++
            val result = HashedFile(hash, length ?: filesize)
            duringDownload()
            return Result.success(result)
        }
        override suspend fun deleteIf(resourceId: String, sha256: String): Result<ConditionalDeleteAnswer, FuelError> {
            deletes += sha256
            return answers.removeFirstOrNull() ?: Result.success(ConditionalDeleteAnswer.Deleted)
        }
    }

    private val api = FakeApi()
    private val dropped = mutableListOf<String>()
    private val send = SendQueuedDeletes({ DeleteTarget(anna, store, api, onDeleted = { dropped += it.resourceId }) }, now = { now })

    private fun queue(
        sha256: String? = seenHash,
        seen: List<String>? = listOf("p1"),
        owner: UploadOwner = anna,
        modtime: Date = Date(5),
        filesize: Long = 10,
    ): Long = store.add(
        QueuedDelete(
            owner = owner, resourceId = "r1", path = "garten/x.jpg", name = "x.jpg", sha256 = sha256, modtime = modtime,
            filesize = filesize, seenPages = seen, createdAt = now,
        )
    )

    @Test
    fun `the version the user saw goes, with its hash, and its kept copy with it`() = runTest {
        queue()

        assertIs<QueuedDeletesOutcome.Done>(send.run())

        assertEquals(listOf(seenHash), api.deletes)
        assertTrue(store.all.isEmpty())
        assertEquals(listOf("r1"), dropped)
    }

    @Test
    fun `a page linking to it that the user was not shown keeps the file`() = runTest {
        val id = queue()
        api.links = Result.success(listOf(page("p1"), page("p2"), page("inside", internal = true)))

        send.run()

        assertTrue(api.deletes.isEmpty())
        val kept = store.get(id)!!
        assertEquals(QueuedDeleteState.MoreLinks, kept.state)
        assertEquals(listOf(LinkingSource("p2", "p2.md")), kept.newPages)
    }

    @Test
    fun `deleted offline without links shown, a link added meanwhile keeps the file and asks the user`() = runTest {
        // the dialog could not load the links; nothing linked to the file then
        val id = queue(seen = null)
        api.links = Result.success(listOf(page("added-meanwhile")))

        send.run()

        assertTrue(api.deletes.isEmpty(), "the new link would break without anyone knowing")
        val kept = store.get(id)!!
        assertEquals(QueuedDeleteState.MoreLinks, kept.state)
        assertEquals(listOf(LinkingSource("added-meanwhile", "added-meanwhile.md")), kept.newPages)

        QueuedDeleteActions(store, owner = { anna }).deleteAnyway(store.get(id)!!)
        send.run()
        assertEquals(listOf(seenHash), api.deletes)
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `deleted offline without links shown, a file nothing links to goes`() = runTest {
        queue(seen = null)
        api.links = Result.success(listOf(page("inside", internal = true)))

        send.run()

        assertEquals(listOf(seenHash), api.deletes)
    }

    @Test
    fun `without the bytes on the device, the same version on the server is hashed there`() = runTest {
        queue(sha256 = null)

        send.run()

        assertEquals(1, api.hashed)
        assertEquals(listOf(seenHash), api.deletes)
    }

    @Test
    fun `without the bytes, a changed version is not downloaded, and deleting anyway takes that version only`() = runTest {
        val id = queue(sha256 = null)
        api.modtime = Date(9)
        api.filesize = 12

        send.run()

        assertEquals(0, api.hashed)
        val changed = store.get(id)!!
        assertEquals(QueuedDeleteState.Changed, changed.state)
        assertEquals(FileVersion(Date(9), 12), changed.currentVersion)

        QueuedDeleteActions(store, owner = { anna }).deleteAnyway(store.get(id)!!)
        api.hash = otherHash
        send.run()

        assertEquals(listOf(otherHash), api.deletes)
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `without the bytes, deleting anyway stays again when the file changed once more`() = runTest {
        val id = queue(sha256 = null)
        api.modtime = Date(9)
        send.run()
        QueuedDeleteActions(store, owner = { anna }).deleteAnyway(store.get(id)!!)

        api.modtime = Date(11)
        send.run()

        assertEquals(QueuedDeleteState.Changed, store.get(id)!!.state)
        assertTrue(api.deletes.isEmpty())
    }

    @Test
    fun `a file changed meanwhile stays, and deleting anyway deletes the version there now`() = runTest {
        val id = queue()
        api.answers += Result.success(ConditionalDeleteAnswer.Changed(otherHash))

        send.run()
        assertEquals(QueuedDeleteState.Changed, store.get(id)!!.state)
        assertEquals(otherHash, store.get(id)!!.currentSha256)

        QueuedDeleteActions(store, owner = { anna }).deleteAnyway(store.get(id)!!)
        send.run()

        assertEquals(listOf(seenHash, otherHash), api.deletes)
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `a 412 without a hash does not loop, deleting anyway hashes the version there`() = runTest {
        val id = queue()
        api.answers += Result.success(ConditionalDeleteAnswer.Changed(null))

        send.run()
        assertEquals(listOf(seenHash), api.deletes, "asked once, then it waits for the user")
        assertEquals(QueuedDeleteState.Changed, store.get(id)!!.state)

        QueuedDeleteActions(store, owner = { anna }).deleteAnyway(store.get(id)!!)
        assertTrue(store.get(id)!!.anyVersion)
        api.hash = otherHash
        api.modtime = Date(9)
        send.run()

        assertEquals(listOf(seenHash, otherHash), api.deletes)
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `deleting anyway counts the new pages as confirmed, and checks the links again`() = runTest {
        val id = queue()
        api.links = Result.success(listOf(page("p1"), page("p2")))
        send.run()
        QueuedDeleteActions(store, owner = { anna }).deleteAnyway(store.get(id)!!)
        assertEquals(listOf("p1", "p2"), store.get(id)!!.seenPages)

        api.links = Result.success(listOf(page("p1"), page("p2"), page("p3")))
        send.run()

        assertEquals(QueuedDeleteState.MoreLinks, store.get(id)!!.state)
        assertEquals(listOf("p3"), store.get(id)!!.newPages.map { it.id })
        assertTrue(api.deletes.isEmpty())
    }

    @Test
    fun `without a connection nothing changes, and a file gone already is done`() = runTest {
        val id = queue()
        api.links = Result.error(noResponse)

        assertEquals(QueuedDeletesOutcome.Unreachable, send.run())
        assertEquals(QueuedDeleteState.Queued, store.get(id)!!.state)
        assertEquals(0, store.get(id)!!.failures)

        api.links = Result.error(httpError(404))
        assertIs<QueuedDeletesOutcome.Done>(send.run())
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `a delete cancelled during the run is not sent`() = runTest {
        val id = queue()
        // "Cancel delete" on the uploads screen
        api.duringBacklinks = { store.remove(id) }

        send.run()

        assertTrue(api.deletes.isEmpty())
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `a delete cancelled while an earlier one was sent is skipped`() = runTest {
        val first = queue()
        val second = store.add(store.get(first)!!.copy(id = 0, resourceId = "r2", createdAt = now + 1))
        var calls = 0
        api.duringBacklinks = { if (++calls == 1) store.remove(second) }

        send.run()

        assertEquals(1, calls, "the second one was not even looked at")
        assertEquals(listOf(seenHash), api.deletes)
    }

    @Test
    fun `without the bytes, a file replaced while it downloaded is not deleted`() = runTest {
        val id = queue(sha256 = null)
        api.duringDownload = { api.modtime = Date(9) }

        send.run()

        assertTrue(api.deletes.isEmpty(), "the hash may be of a version the user never saw")
        assertEquals(QueuedDeleteState.Changed, store.get(id)!!.state)
        assertEquals(FileVersion(Date(9), 10), store.get(id)!!.currentVersion)
    }

    @Test
    fun `without the bytes, a download of another length is not deleted`() = runTest {
        val id = queue(sha256 = null)
        api.length = 11

        send.run()

        assertTrue(api.deletes.isEmpty())
        assertEquals(QueuedDeleteState.Changed, store.get(id)!!.state)
    }

    @Test
    fun `a run tells when the earliest delete waiting after an error is due`() = runTest {
        val id = queue()
        api.answers += Result.success(ConditionalDeleteAnswer.Failed(500))

        val outcome = assertIs<QueuedDeletesOutcome.Done>(send.run())

        assertEquals(store.get(id)!!.retryAt, outcome.nextDueAt)
        assertTrue(outcome.nextDueAt!! > now)
    }

    @Test
    fun `a delete that became due while the run went on is due now, not forgotten`() = runTest {
        queue()
        // failed before, due a moment after the run started
        val late = store.add(store.get(store.all.single().id)!!.copy(id = 0, resourceId = "r2", retryAt = now + 10, failures = 1))
        api.duringBacklinks = { now += 20 }

        val outcome = assertIs<QueuedDeletesOutcome.Done>(send.run())

        assertEquals(QueuedDeleteState.Queued, store.get(late)!!.state)
        assertEquals(now, outcome.nextDueAt, "a run that waited for a later time would leave it behind")
    }

    @Test
    fun `a run with nothing left to wait for needs no other`() = runTest {
        queue()

        assertEquals(QueuedDeletesOutcome.Done(nextDueAt = null), send.run())
    }

    @Test
    fun `an error of the server waits longer each time`() = runTest {
        val id = queue()
        api.answers += Result.success(ConditionalDeleteAnswer.Failed(500))

        send.run()
        val failed = store.get(id)!!
        assertEquals(1, failed.failures)
        assertTrue(failed.retryAt > now)

        send.run()
        assertEquals(1, api.deletes.size, "not due yet")
    }

    @Test
    fun `the deletes of another account stay`() = runTest {
        queue(owner = ben)

        send.run()

        assertTrue(api.deletes.isEmpty())
        assertEquals(1, store.all.size)
    }

    @Test
    fun `keeping gives the delete up, and the list holds only the own account`() = runTest {
        queue(owner = ben)
        val id = queue()
        val actions = QueuedDeleteActions(store, owner = { anna })

        assertEquals(listOf(id), actions.deletes.first().map { it.id })
        actions.keep(store.get(id)!!)

        assertNull(store.get(id))
        assertEquals(1, store.all.size)
    }

    @Test
    fun `queueing hashes the kept copy and keeps the pages shown, without those inside the folder`() = runTest {
        val file: File = Files.createTempFile("kept", null).toFile().apply { writeText("bytes") }
        try {
            val resource = ResourceData(entityId = 0, id = "r1", name = "x.jpg", filesize = 5, modtime = Date(5), isOfflineAvailable = true)

            QueueDelete(anna, store, keptFile = { file }, now = { now })(resource, "garten/x.jpg", listOf(page("p1"), page("in", internal = true)))

            val queued = store.all.single()
            assertEquals(file.inputStream().use(::sha256Of), queued.sha256)
            assertEquals(listOf("p1"), queued.seenPages)
            assertEquals("garten/x.jpg", queued.path)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `queueing without a kept copy or links`() = runTest {
        val resource = ResourceData(entityId = 0, id = "r1", name = "x.jpg", filesize = 5, modtime = Date(5), isOfflineAvailable = false)

        QueueDelete(anna, store, keptFile = { null })(resource, "x.jpg", null)

        val queued = store.all.single()
        assertNull(queued.sha256)
        assertNull(queued.seenPages)
    }

    @Test
    fun `the hash is lowercase hex`() {
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", "hello".byteInputStream().use(::sha256Of))
    }

    @Test
    fun `a file that goes because another has the same bytes stays without that one`() = runTest {
        val sameAs = ServerVersion("r3", "garten/x-3.jpg", seenHash, 10, 5)
        fun other(modtime: Date) = Result.success(ResourceModel(type = "resource", id = "r3", name = "x-3.jpg", filesize = 10, modtime = modtime))
        val id = queue()
        store.update(id) { it.copy(sameAs = sameAs) }

        // no answer yet: it waits
        api.other = Result.error(noResponse)
        assertIs<QueuedDeletesOutcome.Unreachable>(send.run())
        assertEquals(sameAs, store.get(id)?.sameAs)

        for (answer in listOf(Result.error(httpError(404)), other(Date(6)))) {
            store.update(queue()) { it.copy(sameAs = sameAs) }
            api.other = answer
            send.run()
            assertTrue(store.all.isEmpty(), "given up without asking the user")
        }
        assertTrue(api.deletes.isEmpty())
        assertTrue(dropped.isEmpty())

        store.update(queue()) { it.copy(sameAs = sameAs) }
        api.other = other(Date(5))
        send.run()
        assertEquals(listOf(seenHash), api.deletes)
    }
}
