package de.markusressel.mkdocseditor.feature.uploads

import android.app.Application
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.auth.backendConfig
import de.markusressel.mkdocseditor.feature.editor.domain.UploadSource
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.uploads.data.KeptVersion
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingSource
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNotice
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNoticeKind
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNoticeStore
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceTarget
import de.markusressel.mkdocseditor.feature.uploads.data.ServerVersion
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.Superseded
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.DeleteTarget
import de.markusressel.mkdocseditor.feature.uploads.domain.HashedFile
import de.markusressel.mkdocseditor.feature.uploads.domain.LoadNoticeDetails
import de.markusressel.mkdocseditor.feature.uploads.domain.QueuedDeleteApi
import de.markusressel.mkdocseditor.feature.uploads.domain.ReplaceFile
import de.markusressel.mkdocseditor.feature.uploads.domain.ReplaceNoticeActions
import de.markusressel.mkdocseditor.feature.uploads.domain.ReplaceOutcomes
import de.markusressel.mkdocseditor.feature.uploads.domain.ReplaceResult
import de.markusressel.mkdocseditor.feature.uploads.domain.ReplaceWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.SendQueuedDeletes
import de.markusressel.mkdocseditor.feature.uploads.domain.sha256Of
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import de.markusressel.mkdocsrestclient.reservation.KeptBothModel
import de.markusressel.mkdocsrestclient.reservation.ReservationResultModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.resource.ConditionalDeleteAnswer
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class FakeReplaceNoticeStore : ReplaceNoticeStore {
    private var nextId = 1L
    override val changes = MutableStateFlow<List<ReplaceNotice>>(emptyList())
    override fun get(notice: ReplaceNotice) = changes.value.firstOrNull(notice::isSame)
    override fun add(notice: ReplaceNotice): Long {
        val id = nextId++
        changes.value += notice.copy(id = id)
        return id
    }
    override fun update(notice: ReplaceNotice, change: (ReplaceNotice) -> ReplaceNotice): ReplaceNotice? {
        val new = change(get(notice) ?: return null)
        changes.value = changes.value.map { if (it.id == notice.id) new else it }
        return new
    }
    override fun remove(notice: ReplaceNotice): Boolean = (get(notice) != null).also { changes.value = changes.value.filterNot(notice::isSame) }
}

/** Replacing a file, what the server made of it, and the choices after it. Robolectric for the [Uri] of the chosen file */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class ReplacesTest {

    private val anna = UploadOwner("wiki:443", "anna")
    private val store = FakeStagedUploadStore()
    private val deletes = FakeQueuedDeleteStore()
    private val notices = FakeReplaceNoticeStore()
    private val api = FakeReservationApi()
    private val cancelled get() = api.cancelled
    private var time = 0L
    private var stagings = 0
    private var ids = 0

    private val file = ResourceData(
        entityId = 0, id = "r1", name = "beet.jpg", filesize = 3, modtime = Date(5), isOfflineAvailable = false,
    )

    private inner class FakeServer : QueuedDeleteApi {
        /** the version of each answer about the file, the last one for all after it; a status fails */
        var versions = mutableListOf<Any>(ResourceModel(type = "resource", id = "r1", name = "beet.jpg", path = "garten/beet.jpg", filesize = 3, modtime = Date(5)))
        var hash: Result<HashedFile, FuelError> = Result.success(HashedFile("server", 3))
        var calls = 0
        val deletes = mutableListOf<Pair<String, String>>()

        override suspend fun backlinks(resourceId: String): Result<List<BacklinkModel>, FuelError> = Result.success(emptyList())
        /** files next to the one replaced, as they are on the server */
        val others = mutableMapOf<String, ResourceModel>()

        override suspend fun resource(resourceId: String): Result<ResourceModel, FuelError> {
            others[resourceId]?.let { return Result.success(it) }
            calls++
            val next = if (versions.size > 1) versions.removeAt(0) else versions.first()
            return if (next is Int) Result.error(FakeReservationApi.errorOf(next)) else Result.success(next as ResourceModel)
        }
        override suspend fun sha256(resourceId: String): Result<HashedFile, FuelError> = hash.also { calls++ }
        override suspend fun deleteIf(resourceId: String, sha256: String) = deletes.let {
            it += resourceId to sha256
            Result.success(ConditionalDeleteAnswer.Deleted)
        }
    }

    private val server = FakeServer()

    @After
    fun cleanUp() {
        store.close()
    }

    private var chosen = "mine"
    private var kept: File? = null
    private var limit: Long? = null
    private val uri: Uri = Uri.parse("content://files/1")

    /** while the bytes of the new version are read */
    private var whileCopying: () -> Unit = {}
    private var selected = anna

    private val wiki = ReplaceWiki(
        backend = backendConfig(1), owner = anna, store = store, deletes = deletes, notices = notices, server = server, reservations = api, keptFile = { _, _, _ -> kept },
    )

    private val replaceFile = ReplaceFile(
        source = object : UploadSource {
            override fun name(uri: Uri) = "IMG_1.jpg"
            override fun open(uri: Uri) = chosen.byteInputStream().also { whileCopying() }
            override fun mimeType(uri: Uri): String? = null
            override fun onStaged(uri: Uri) = Unit
        },
        maxUploadBytes = { limit },
        onStaged = { stagings++ },
        newReservationId = { "new-${++ids}" },
        clock = { ++time },
    )

    /** the tap and the choice of [chosen], nothing happens in between */
    private suspend fun replace(resource: ResourceData = file) = replaceFile(wiki, tap(resource), uri)

    private suspend fun tap(resource: ResourceData = file) = replaceFile.withKeptHash(wiki, replaceFile.shown(wiki, resource, "garten/beet.jpg"))

    private fun keepOnDevice(content: String) {
        kept = File(store.directory, "kept-original").apply { writeText(content) }
    }

    private fun hashOf(content: String) = sha256Of(content.byteInputStream())

    private fun delete(resourceId: String = "r1", sha256: String? = "base") = QueuedDelete(
        owner = anna, resourceId = resourceId, path = "garten/beet.jpg", name = "beet.jpg", sha256 = sha256, modtime = Date(5),
        filesize = 3, seenPages = null,
    )

    @Test
    fun `offline, a file on the device is replaced with the hash of its bytes`() = runTest {
        keepOnDevice("old")
        server.versions = mutableListOf(0)

        assertEquals(ReplaceResult.Staged, replace())

        val upload = store.all.single()
        assertEquals(ReplaceTarget("r1", hashOf("old")), upload.replace)
        assertEquals("garten/beet.jpg", upload.path)
        assertEquals("image/jpeg", upload.mimeType)
        assertEquals("mine", store.bytesOf(upload).readText())
        assertEquals(0, server.calls)
        assertEquals(1, stagings)
    }

    @Test
    fun `offline, a file that is not on the device is refused, and nothing stays`() = runTest {
        server.versions = mutableListOf(0)

        assertEquals(ReplaceResult.Failed(R.string.replace_needs_connection), replace())

        assertTrue(store.all.isEmpty())
        assertTrue(store.directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `online, the server's version is the base only while it is the one the user saw`() = runTest {
        assertEquals(ReplaceResult.Staged, replace())
        assertEquals("server", store.all.single().replace?.baseSha256)
        store.remove(store.all.single().reservationId)

        val seen = server.versions.single() as ResourceModel
        server.versions = mutableListOf(seen.copy(modtime = Date(6)))
        assertEquals(ReplaceResult.Failed(R.string.replace_changed_meanwhile), replace())

        // changed while its bytes were read
        server.versions = mutableListOf(seen, seen.copy(filesize = 4))
        assertEquals(ReplaceResult.Failed(R.string.replace_changed_meanwhile), replace())
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `the same bytes, and an empty or too large file, are refused`() = runTest {
        keepOnDevice("mine")
        assertEquals(ReplaceResult.Unchanged, replace())
        chosen = ""
        assertEquals(ReplaceResult.Failed(R.string.upload_empty_file), replace())
        chosen = "large"
        limit = 4
        assertEquals(ReplaceResult.Failed(R.string.upload_too_large), replace())
        assertTrue(store.all.isEmpty())
        kept!!.delete()
        assertTrue(store.directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `a second replace builds on the base of the first, and gives it and a queued delete up`() = runTest {
        keepOnDevice("old")
        replace()
        val superseded = Superseded("r2", "garten/beet-2.jpg", "beet-2.jpg", "copy", 1, 1, decidedAt = 1)
        store.update("new-1") { it.copy(supersedes = superseded) }
        deletes.add(delete())
        deletes.add(delete(resourceId = "other"))
        chosen = "newer"
        // the kept file is another version by now, the base stays the one the user replaced
        keepOnDevice("later")

        assertEquals(ReplaceResult.Staged, replace())

        val upload = store.all.single()
        assertEquals("new-2", upload.reservationId)
        assertEquals(hashOf("old"), upload.replace?.baseSha256)
        assertEquals(superseded, upload.supersedes)
        assertEquals(listOf("new-1"), cancelled)
        assertEquals(listOf("other"), deletes.all.map { it.resourceId })
    }

    @Test
    fun `the version on screen at the tap is the one replaced, not the one there when the file is picked`() = runTest {
        keepOnDevice("seen")
        val offline = tap()
        // another version came and was kept meanwhile
        keepOnDevice("unseen")
        assertEquals(ReplaceResult.Staged, replaceFile(wiki, offline, uri))
        assertEquals(hashOf("seen"), store.all.single().replace?.baseSha256)
        store.remove(store.all.single().reservationId)

        kept = null
        val notKept = tap()
        server.versions = mutableListOf((server.versions.single() as ResourceModel).copy(modtime = Date(6)))
        assertEquals(ReplaceResult.Failed(R.string.replace_changed_meanwhile), replaceFile(wiki, notKept, uri))
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `a new version never goes to another wiki, when Android ended the app under the picker`() = runTest {
        keepOnDevice("old")
        val tapped = tap()
        val other = ReplaceWiki(
            backend = backendConfig(2), owner = UploadOwner("other:443", "anna"), store = store, deletes = deletes, notices = notices, server = server,
            reservations = api, keptFile = { _, _, _ -> kept },
        )

        assertEquals(ReplaceResult.Failed(R.string.replace_other_wiki), replaceFile(other, tapped, uri))

        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `a new version that already goes next to the file stays, and the next one builds on the version on screen`() = runTest {
        keepOnDevice("old")
        replace()
        store.update("new-1") { it.copy(state = StagedState.Registered, keptBoth = KeptVersion("r1", "garten/beet.jpg", "theirs", 5, 6, "Bob")) }
        chosen = "newer"
        keepOnDevice("theirs")

        assertEquals(ReplaceResult.Staged, replace())

        assertEquals(listOf("new-1", "new-2"), store.all.map { it.reservationId }, "the user's first version still goes to the server")
        assertEquals("mine", store.bytesOf(store.get("new-1")!!).readText())
        assertEquals(hashOf("theirs"), store.get("new-2")!!.replace?.baseSha256)
        assertTrue(cancelled.isEmpty())
    }

    @Test
    fun `an earlier version that arrives while the next one is read is the base of the next`() = runTest {
        keepOnDevice("old")
        replace()
        chosen = "newer"
        server.versions = mutableListOf(landed("r1"))
        server.hash = Result.success(HashedFile(hashOf("mine"), 4))
        whileCopying = { store.remove("new-1") }

        assertEquals(ReplaceResult.Staged, replace())

        assertEquals(hashOf("mine"), store.all.single().replace?.baseSha256)
        assertTrue(cancelled.isEmpty())
    }

    @Test
    fun `an earlier version given up while the next one is picked leaves its base`() = runTest {
        keepOnDevice("old")
        replace()
        val tapped = tap()
        store.remove("new-1")
        chosen = "newer"

        // the server has another version of another size, or can not be asked
        for (answer in listOf(landed("r1").copy(filesize = 99), 0)) {
            server.versions = mutableListOf(answer)
            assertEquals(ReplaceResult.Staged, replaceFile(wiki, tapped, uri))
            assertEquals(hashOf("old"), store.all.single().replace?.baseSha256)
            store.remove(store.all.single().reservationId)
        }
    }

    @Test
    fun `when the new version can not be stored, the earlier one and a queued delete stay`() = runTest {
        keepOnDevice("old")
        replace()
        deletes.add(delete())
        chosen = "newer"
        store.failAddReplace = IllegalStateException("the process ends here")

        assertIs<ReplaceResult.Failed>(replace())

        assertEquals("new-1", store.all.single().reservationId)
        assertEquals("mine", store.bytesOf(store.all.single()).readText())
        assertEquals(1, deletes.all.size)
        assertTrue(cancelled.isEmpty())
    }

    // what became of it

    private val outcomes = ReplaceOutcomes(wiki, newReservationId = { "again-${++ids}" }, now = { ++time })

    private suspend fun sendDeletes() = SendQueuedDeletes({ DeleteTarget(anna, deletes, server) }, now = { time }).run()

    private fun staged(id: String = "a", content: String = "mine", base: String = "base"): StagedUpload = store.add(
        StagedUpload(id, anna, "garten/beet.jpg", "", 0, "image/jpeg", replace = ReplaceTarget("r1", base), createdAt = ++time),
        content = content.toByteArray(),
    )

    private fun landed(id: String, path: String = "garten/beet.jpg") =
        ResourceModel(type = "resource", id = id, name = path.substringAfterLast('/'), path = path, filesize = 4, modtime = Date(8))

    @Test
    fun `the same id is the file replaced, also at another path, and the superseded copy goes`() = runTest {
        val upload = staged().copy(supersedes = Superseded("r2", "garten/beet-2.jpg", "beet-2.jpg", "copy", 1, 7, listOf("p1"), decidedAt = 3))

        assertTrue(outcomes.onDone(upload, landed("r1", "keller/beet.jpg")))

        assertTrue(notices.changes.value.isEmpty())
        val queued = deletes.all.single()
        assertEquals("r2", queued.resourceId)
        assertEquals("copy", queued.sha256)
        assertEquals(listOf("p1"), queued.seenPages)
        assertFalse(queued.confirmLinksAtSend)
        assertEquals(3, queued.createdAt, "when the user chose it, not when it is queued")
        assertNull(queued.sameAs)
    }

    /**
     * Regression: the delete of the copy counted as a wish later than the new version of it, and went for that one
     *
     * @param landed where "Use mine" lands; with its reservation id it is a file of its own
     */
    private suspend fun replaceTheCopyWhileUseMineWaits(landed: (reservationId: String) -> ResourceModel, keptBoth: KeptVersion? = null) {
        val notice = bothKept()
        assertNull(actions.useMine(notice))
        val useMine = store.all.single()
        // offline, the copy is still in the file browser: the user replaces it
        val copy = ResourceData(entityId = 0, id = "r2", name = "beet-2.jpg", filesize = 4, modtime = Date(8), isOfflineAvailable = false)
        keepOnDevice("mine")
        chosen = "another picture"
        assertEquals(ReplaceResult.Staged, replaceFile(wiki, replaceFile.withKeptHash(wiki, replaceFile.shown(wiki, copy, "garten/beet-2.jpg")), uri))
        val newPicture = store.all.last()
        assertEquals(ReplaceTarget("r2", hashOf("mine")), newPicture.replace)

        val useMineLanded = landed(useMine.reservationId)
        assertTrue(outcomes.onDone(useMine.copy(keptBoth = keptBoth), useMineLanded))
        server.others[useMineLanded.id] = useMineLanded
        store.remove(useMine.reservationId)
        assertTrue(outcomes.onDone(newPicture, landed("r2", "garten/beet-2.jpg")))
        store.remove(newPicture.reservationId)
        sendDeletes()
    }

    @Test
    fun `use mine never deletes a new version of the superseded copy, when it replaced the file`() = runTest {
        replaceTheCopyWhileUseMineWaits({ landed("r1") })

        assertTrue(server.deletes.isEmpty(), "the new picture of the user: ${server.deletes}")
        assertTrue(deletes.all.isEmpty())
    }

    @Test
    fun `use mine never deletes a new version of the superseded copy, when it kept both again`() = runTest {
        replaceTheCopyWhileUseMineWaits({ landed(it, "garten/beet-3.jpg") }, KeptVersion("r1", "garten/beet.jpg", "newest", 5, 6, "Bob"))

        assertTrue(server.deletes.isEmpty(), "the new picture of the user: ${server.deletes}")
        assertTrue(deletes.all.isEmpty())
    }

    @Test
    fun `use mine without a new version of the copy deletes it with the hash the user saw`() = runTest {
        assertNull(actions.useMine(bothKept()))
        val useMine = store.all.single()
        assertTrue(outcomes.onDone(useMine, landed("r1")))
        store.remove(useMine.reservationId)

        sendDeletes()

        assertEquals(listOf("r2" to hashOf("mine")), server.deletes)
    }

    @Test
    fun `use mine leaves the user's own delete of the copy alone`() = runTest {
        val own = deletes.get(deletes.add(delete(resourceId = "r2", sha256 = "newer")))
        val upload = staged().copy(supersedes = Superseded("r2", "garten/beet-2.jpg", "beet-2.jpg", "copy", 1, 7, decidedAt = 3))

        assertTrue(outcomes.onDone(upload, landed("r1")))

        assertEquals(listOf(own), deletes.all)
    }

    @Test
    fun `a notice never deletes a newer version the user made of that file`() = runTest {
        for (choice in listOf<suspend (ReplaceNotice) -> Int?>({ actions.discardMine(it) }, { actions.deleteAgain(it) })) {
            val notice = bothKept()
            val newer = staged("newer", "another picture")
            store.update("newer") { it.copy(replace = ReplaceTarget("r2", hashOf("mine"))) }

            assertEquals(R.string.replace_notice_newer, choice(notice))

            assertTrue(deletes.all.isEmpty())
            assertTrue(notices.changes.value.isEmpty())
            store.remove(newer.reservationId)
        }
    }

    @Test
    fun `what the user did since a replace builds on the version that arrived, what came before does not`() = runTest {
        staged("before", "older")
        val deleteBefore = deletes.add(delete(resourceId = "r1").copy(createdAt = time))
        val upload = staged()
        assertTrue(outcomes.onDone(upload, landed("r1")))
        assertEquals("base", store.get("before")!!.replace?.baseSha256, "it must not overwrite the newer version")
        assertEquals("base", deletes.get(deleteBefore)!!.sha256)

        staged("later", "newer")
        staged("registered", "newest")
        store.update("registered") { it.copy(state = StagedState.Registered, received = 2) }
        staged("older-base", "x", base = "elsewhere")
        staged("refused", "too large")
        store.update("refused") { it.copy(state = StagedState.Rejected, reason = "too-large") }
        val delete = deletes.add(delete().copy(createdAt = ++time))

        assertTrue(outcomes.onDone(upload, landed("r1")))

        val rebased = store.all.filter { it.replace?.baseSha256 == upload.sha256 }.sortedBy { it.createdAt }
        assertEquals(listOf("again-1", "again-2", "again-3"), rebased.map { it.reservationId }, "the server refuses the old ids with another base")
        assertEquals(listOf(StagedState.Staged, StagedState.Staged, StagedState.Rejected), rebased.map { it.state })
        assertEquals("too-large", rebased.last().reason, "it still waits for the user")
        assertEquals(0, rebased[1].received)
        assertEquals(listOf("later", "registered"), cancelled)
        assertEquals("elsewhere", store.get("older-base")!!.replace?.baseSha256)
        assertEquals(upload.sha256, deletes.get(delete)!!.sha256)
    }

    @Test
    fun `another id with what the registration told is kept both, or brought back`() = runTest {
        val kept = KeptVersion("r1", "garten/beet.jpg", "theirs", 5, 6, "Bob")
        assertTrue(outcomes.onDone(staged("r2").copy(keptBoth = kept), landed("r2", "garten/beet-2.jpg")))
        assertTrue(outcomes.onDone(staged("r3").copy(recreated = true), landed("r3")))

        val (both, back) = notices.changes.value
        assertEquals(ReplaceNoticeKind.KeptBoth, both.kind)
        assertEquals(ServerVersion("r2", "garten/beet-2.jpg", hashOf("mine"), 4, 8), both.mine)
        assertEquals(ServerVersion("r1", "garten/beet.jpg", "theirs", 5, 6), both.other)
        assertEquals("Bob", both.changedBy)
        assertEquals(ReplaceNoticeKind.Recreated, back.kind)
        assertNull(back.other)
        assertFalse(both.mineShared)
        assertEquals(0, server.calls)
        assertTrue(api.registrations.isEmpty())
    }

    @Test
    fun `use mine that keeps both again leaves one copy, unless pages link to the old one`() = runTest {
        val kept = KeptVersion("r1", "garten/beet.jpg", "newest", 5, 6, "Bob")
        val again = staged("r3").copy(keptBoth = kept)
        fun copy(pages: List<String>) = Superseded("r2", "garten/beet-2.jpg", "beet-2.jpg", again.sha256, 4, 7, pages, decidedAt = 3)

        assertTrue(outcomes.onDone(again.copy(supersedes = copy(listOf("p1"))), landed("r3", "garten/beet-3.jpg")))
        assertTrue(outcomes.onDone(again.copy(supersedes = copy(emptyList())), landed("r2", "garten/beet-2.jpg")))
        assertTrue(deletes.all.isEmpty(), "a linked copy, or the only one, stays")

        assertTrue(outcomes.onDone(again.copy(supersedes = copy(emptyList())), landed("r3", "garten/beet-3.jpg")))
        val queued = deletes.all.single()
        assertEquals("r2", queued.resourceId)
        assertEquals(emptyList(), queued.seenPages, "a link made meanwhile keeps it")
        assertFalse(queued.confirmLinksAtSend)
        assertEquals("r3", notices.changes.value.last().mine.id)
        assertEquals("r3", queued.sameAs?.id, "it only goes while the new copy is there")
    }

    @Test
    fun `decided at the last chunk, the registration tells the version it was, with its hash`() = runTest {
        api.register = { item ->
            ReservationResultModel(
                item.reservationId, ReservationState.DONE,
                keptBoth = KeptBothModel(id = "r1", path = "garten/beet.jpg", sha256 = "theirs", size = 5, modtime = Date(6)),
            )
        }

        assertTrue(outcomes.onDone(staged("r2"), landed("r2", "garten/beet-2.jpg")))

        assertEquals(ServerVersion("r1", "garten/beet.jpg", "theirs", 5, 6), notices.changes.value.single().other)
        assertEquals("r2", api.registrations.single().single().reservationId)
        assertEquals(0, server.calls)
        assertTrue(cancelled.isEmpty())

        api.register = { item -> ReservationResultModel(item.reservationId, ReservationState.DONE, recreated = true) }
        assertTrue(outcomes.onDone(staged("r3"), landed("r3")))
        assertEquals(ReplaceNoticeKind.Recreated, notices.changes.value.last().kind)
    }

    @Test
    fun `a file the server had before is never offered as the user's own`() = runTest {
        val kept = KeptVersion("r1", "garten/beet.jpg", "theirs", 5, 6, "Bob")
        assertTrue(outcomes.onDone(staged("a").copy(keptBoth = kept), landed("someone-elses", "garten/beet-2.jpg")))
        val notice = notices.changes.value.single()
        assertTrue(notice.mineShared)

        actions.discardMine(notice)
        assertTrue(deletes.all.isEmpty())
        assertNull(actions.useMine(notice))
        assertNull(store.all.last().supersedes, "using the bytes does not delete the file")

        assertTrue(outcomes.onDone(staged("b").copy(recreated = true), landed("someone-elses", "garten/beet-3.jpg")))
        assertTrue(notices.changes.value.isEmpty(), "nothing came back that could be deleted again")
    }

    @Test
    fun `when the server forgot the registration, the replaced id tells whether both are there`() = runTest {
        assertTrue(outcomes.onDone(staged("r2"), landed("r2", "garten/beet-2.jpg")))
        assertEquals(listOf("r2"), cancelled, "it would wait for bytes that are there")
        assertEquals(ReplaceNoticeKind.KeptBoth, notices.changes.value.last().kind)
        assertNull(notices.changes.value.last().other?.sha256)

        server.versions = mutableListOf(404)
        assertTrue(outcomes.onDone(staged("r3"), landed("r3")))
        assertEquals(ReplaceNoticeKind.Recreated, notices.changes.value.last().kind)

        // lasting, but no answer about the file: nothing is lost with both versions shown
        server.versions = mutableListOf(403)
        assertTrue(outcomes.onDone(staged("r4"), landed("r4")))
        assertEquals(ReplaceNoticeKind.KeptBoth, notices.changes.value.last().kind)
    }

    @Test
    fun `without a usable answer about the replaced file the question stays open`() = runTest {
        for (status in listOf(0, 401, 408, 429, 500, 503)) {
            api.registrationFailure = { status }
            assertFalse(outcomes.onDone(staged("r2"), landed("r2")), "$status")
            api.registrationFailure = null
            server.versions = mutableListOf(status)
            assertFalse(outcomes.onDone(staged("r2"), landed("r2")), "$status")
        }
        assertTrue(notices.changes.value.isEmpty())
    }

    // the choices

    private val actions = ReplaceNoticeActions(
        notices = notices, owner = { anna }, wikiOf = { owner -> wiki.takeIf { it.owner == owner && owner == selected } },
        onStaged = { stagings++ }, newReservationId = { "again-${++ids}" }, now = { ++time },
    )

    /** both versions are on the server, the own bytes are kept */
    private fun bothKept(other: ServerVersion = ServerVersion("r1", "garten/beet.jpg", "theirs", 5, 6)): ReplaceNotice {
        val pending = store.write("mine".byteInputStream())
        store.blobs.commit(pending)
        val notice = ReplaceNotice(
            owner = anna, kind = ReplaceNoticeKind.KeptBoth, replacedPath = "garten/beet.jpg",
            mine = ServerVersion("r2", "garten/beet-2.jpg", hashOf("mine"), 4, 8), other = other, changedBy = "Bob",
        )
        return notice.copy(id = notices.add(notice))
    }

    private fun theirs(size: Long, modtime: Long) =
        ResourceModel(type = "resource", id = "r1", name = "beet.jpg", path = "garten/beet.jpg", filesize = size, modtime = Date(modtime))

    @Test
    fun `use mine replaces the other version with the kept bytes, and its copy goes after that`() = runTest {
        val notice = bothKept()

        assertNull(actions.useMine(notice, listOf("p1")))

        val upload = store.all.single()
        assertEquals(ReplaceTarget("r1", "theirs"), upload.replace)
        assertEquals("garten/beet.jpg", upload.path)
        assertEquals("mine", store.bytesOf(upload).readText())
        assertEquals("r2", upload.supersedes?.id)
        assertEquals(listOf("p1"), upload.supersedes?.confirmedPages)
        assertNull(notices.get(notice))
        assertTrue(deletes.all.isEmpty(), "the copy goes once the replace is done")
        assertEquals(0, server.calls)
        assertEquals(1, stagings)
    }

    @Test
    fun `without its hash, use mine replaces the other version only while it is the one the notice showed`() = runTest {
        val notice = bothKept(ServerVersion("r1", "garten/beet.jpg", null, 5, 6))
        server.hash = Result.success(HashedFile("now", 5))
        server.versions = mutableListOf(theirs(5, 6))

        assertNull(actions.useMine(notice))

        assertEquals("now", store.all.single().replace?.baseSha256)
    }

    @Test
    fun `use mine never replaces a version the user did not see`() = runTest {
        val shown = bothKept(ServerVersion("r1", "garten/beet.jpg", null, 5, 6))
        // someone changed it again since the notice came
        server.hash = Result.success(HashedFile("unseen", 7))
        server.versions = mutableListOf(theirs(7, 9))

        assertEquals(R.string.replace_notice_changed, actions.useMine(shown))
        assertTrue(store.all.isEmpty())
        val refreshed = notices.get(shown)!!
        assertEquals(ServerVersion("r1", "garten/beet.jpg", "unseen", 7, 9), refreshed.other)
        assertNull(refreshed.changedBy, "not known for the new version")

        assertEquals(R.string.replace_notice_changed, actions.useMine(shown), "a second tap on the old notice")
        assertTrue(store.all.isEmpty())

        // now the user saw it
        assertNull(actions.useMine(refreshed))
        assertEquals("unseen", store.all.single().replace?.baseSha256)
    }

    @Test
    fun `use mine asks again when the other version is not known, or changes while it is read`() = runTest {
        val unknown = bothKept(ServerVersion("r1", "garten/beet.jpg", null, -1, 0))
        server.hash = Result.success(HashedFile("now", 5))
        server.versions = mutableListOf(theirs(5, 6))
        assertEquals(R.string.replace_notice_changed, actions.useMine(unknown))
        assertEquals("now", notices.get(unknown)!!.other?.sha256)
        assertTrue(store.all.isEmpty())
        notices.remove(unknown)

        val shown = bothKept(ServerVersion("r1", "garten/beet.jpg", null, 5, 6))
        server.versions = mutableListOf(theirs(5, 6), theirs(5, 7))
        assertEquals(R.string.replace_notice_changed, actions.useMine(shown))
        assertEquals(ServerVersion("r1", "garten/beet.jpg", null, 5, 7), notices.get(shown)!!.other, "the hash may be of either version")
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `without a connection, use mine without the hash keeps the notice`() = runTest {
        val notice = bothKept(ServerVersion("r1", "garten/beet.jpg", null, 5, 6))
        server.versions = mutableListOf(0)

        assertEquals(R.string.replace_needs_connection, actions.useMine(notice))

        assertEquals(notice, notices.get(notice))
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `the choices of a notice never reach the wiki selected meanwhile`() = runTest {
        val notice = bothKept()
        selected = UploadOwner("other:443", "anna")

        assertEquals(R.string.replace_other_wiki, actions.useMine(notice))
        actions.discardMine(notice)
        actions.dismiss(notice)

        assertEquals(notice, notices.get(notice))
        assertTrue(deletes.all.isEmpty())
        assertTrue(store.all.isEmpty())
    }

    @Test
    fun `without the kept bytes, use mine fails and the notice stays`() = runTest {
        val notice = bothKept()
        store.blobs.delete(hashOf("mine"))

        assertEquals(R.string.replace_failed, actions.useMine(notice))
        assertNotNull(notices.get(notice))
    }

    @Test
    fun `discard mine deletes the own copy only, while no other pages link to it`() = runTest {
        actions.discardMine(bothKept(), listOf("p1"))

        val queued = deletes.all.single()
        assertEquals("r2", queued.resourceId)
        assertEquals(hashOf("mine"), queued.sha256)
        assertEquals(listOf("p1"), queued.seenPages)
        assertFalse(queued.confirmLinksAtSend)
        assertEquals(listOf(hashOf("mine")), store.released)
        assertTrue(notices.changes.value.isEmpty())
    }

    @Test
    fun `delete it again confirms the links explicitly, and keep both only ends the notice`() = runTest {
        actions.deleteAgain(bothKept())
        assertTrue(deletes.all.single().confirmLinksAtSend)

        deletes.remove(deletes.all.single().id)
        actions.dismiss(bothKept())
        assertTrue(deletes.all.isEmpty())
        assertTrue(notices.changes.value.isEmpty())
        assertNull(store.keptBytes(hashOf("mine")))
    }

    @Test
    fun `only the notices of the current server and account show`() = runTest {
        val notice = bothKept()
        notices.add(notice.copy(owner = UploadOwner("wiki:443", "ben")))

        assertEquals(listOf(notice), actions.shown.first())
    }

    @Test
    fun `a notice works without its details, and shows the kept bytes as the own picture`() = runTest {
        val notice = bothKept()
        val picture = File("kept")
        class Source(private val status: Int, private val kept: File?) : LoadNoticeDetails.Source {
            override suspend fun backlinks(resourceId: String): Result<List<LinkingSource>, FuelError> =
                if (status == 200) Result.success(listOf(LinkingSource(resourceId, "$resourceId.md"))) else Result.error(FakeReservationApi.errorOf(status))
            override suspend fun thumbnail(resourceId: String): Result<ByteArray, FuelError> = Result.error(FakeReservationApi.errorOf(404))
            override fun keptPicture(mine: ServerVersion) = kept
        }

        val offline = LoadNoticeDetails(sourceOf = { Source(0, picture) }, device = { "Pixel 8" })(notice)
        assertFalse(offline.isComplete(notice))
        assertNull(offline.mine.pages)
        assertEquals(picture, offline.mine.picture)
        assertNull(offline.other.picture)

        val online = LoadNoticeDetails(sourceOf = { Source(200, null) }, device = { null })(notice)
        assertTrue(online.isComplete(notice))
        assertEquals("r1", online.other.pages?.single()?.id)

        val elsewhere = LoadNoticeDetails(sourceOf = { null }, device = { null })(notice)
        assertNull(elsewhere.mine.pages, "the pages of another wiki would count as confirmed")
    }
}
