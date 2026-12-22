package de.markusressel.mkdocseditor.feature.uploads

import com.squareup.moshi.Moshi
import de.markusressel.mkdocseditor.data.persistence.ReplaceNoticePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.SentItemPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.StagedUploadPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.data.persistence.entity.MyObjectBox
import de.markusressel.mkdocseditor.data.persistence.entity.StagedUploadEntity
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.RegisteredFile
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.ScopeStagedFiles
import de.markusressel.mkdocseditor.feature.uploads.data.AddedReplace
import de.markusressel.mkdocseditor.feature.uploads.data.KeptVersion
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.ObjectBoxReplaceNoticeStore
import de.markusressel.mkdocseditor.feature.uploads.data.ObjectBoxStagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNotice
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNoticeKind
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceTarget
import de.markusressel.mkdocseditor.feature.uploads.data.ServerVersion
import de.markusressel.mkdocseditor.feature.uploads.data.SentItem
import de.markusressel.mkdocseditor.feature.uploads.data.SentItemStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedBlobStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.Superseded
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import io.objectbox.BoxStore
import io.objectbox.kotlin.boxFor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [ObjectBoxStagedUploadStore] and [ScopeStagedFiles] on a real database */
class StagedFilesDatabaseTest {

    private val anna = UploadOwner("wiki:443", "anna")
    private lateinit var directory: File
    private lateinit var boxStore: BoxStore
    private lateinit var staging: File
    private lateinit var store: ObjectBoxStagedUploadStore
    private lateinit var notices: ObjectBoxReplaceNoticeStore

    @BeforeEach
    fun open() {
        directory = Files.createTempDirectory("staged-files-test").toFile()
        boxStore = MyObjectBox.builder().directory(File(directory, "db")).build()
        staging = File(directory, "pending")
        store = ObjectBoxStagedUploadStore(StagedUploadPersistenceManager(WikiDatabase(boxStore)), StagedBlobStore(staging), Moshi.Builder().build())
        notices = ObjectBoxReplaceNoticeStore(ReplaceNoticePersistenceManager(WikiDatabase(boxStore)))
    }

    @AfterEach
    fun close() {
        boxStore.close()
        directory.deleteRecursively()
    }

    private fun stage(id: String, content: String = id, owner: UploadOwner = anna, documents: List<LinkingPage> = emptyList()): StagedUpload {
        val pending = store.write(content.byteInputStream())
        val upload = StagedUpload(
            reservationId = id, owner = owner, path = "bilder/$id.png", sha256 = pending.blob.sha256, size = pending.blob.size,
            mimeType = "image/png", documents = documents, createdAt = id.hashCode().toLong(),
        )
        store.add(upload, pending)
        return upload
    }

    @Test
    fun `the same bytes are stored once and stay until the last file that has them is gone`() {
        val a = stage("a", content = "same")
        stage("b", content = "same")
        assertEquals(1, staging.listFiles().orEmpty().size)

        store.remove("a")
        assertTrue(store.bytesOf(a).isFile)
        store.remove("b")
        assertFalse(store.bytesOf(a).exists())
    }

    @Test
    fun `a file keeps every field through the database`() {
        val page = LinkingPage("page", "actor-1", "garten/beete.md", "../bilder/a.png")
        stage("a", documents = listOf(page))

        store.update("a") { it.copy(state = StagedState.Registered, finalPath = "bilder/a-2.png", namedAt = 77, received = 4, failures = 2, retryAt = 99) }

        val read = store.get("a")!!
        assertEquals(listOf(page), read.documents)
        assertEquals(StagedState.Registered, read.state)
        assertEquals("bilder/a-2.png", read.finalPath)
        assertEquals(77, read.namedAt)
        assertEquals(4, read.received)
        assertEquals(2, read.failures)
        assertEquals(99, read.retryAt)
    }

    @Test
    fun `a replace keeps its file, base and outcome through the database`() {
        stage("a")
        val superseded = Superseded("r2", "bilder/a-2.png", "a-2.png", "c".repeat(64), 3, 4, listOf("p1"), decidedAt = 8)
        val kept = KeptVersion("r1", "bilder/a.png", "d".repeat(64), 5, 6, "Bob")

        store.update("a") { it.copy(replace = ReplaceTarget("r1", "b".repeat(64)), keptBoth = kept, recreated = true, supersedes = superseded) }

        val read = store.get("a")!!
        assertEquals(ReplaceTarget("r1", "b".repeat(64)), read.replace)
        assertEquals(kept, read.keptBoth)
        assertTrue(read.recreated)
        assertEquals(superseded, read.supersedes)
    }

    @Test
    fun `nothing is done to a file whose new version waits, only of the same account`() {
        stage("a")
        store.update("a") { it.copy(replace = ReplaceTarget("r1", "b".repeat(64))) }
        val done = mutableListOf<String>()

        assertFalse(store.unlessReplaced(anna, "r1") { done += "r1" })
        assertTrue(store.unlessReplaced(anna, "r2") { done += "r2" })
        assertTrue(store.unlessReplaced(anna.copy(account = "ben"), "r1") { done += "r1 of ben" })

        assertEquals(listOf("r2", "r1 of ben"), done)
    }

    private fun notice(upload: StagedUpload, kind: ReplaceNoticeKind = ReplaceNoticeKind.KeptBoth, owner: UploadOwner = anna) = ReplaceNotice(
        owner = owner, kind = kind, replacedPath = upload.path, mine = ServerVersion("m", "bilder/a-2.png", upload.sha256, upload.size, 7),
        other = ServerVersion("r1", upload.path, null, 5, 6), changedBy = "Bob", createdAt = 9,
    )

    @Test
    fun `a notice keeps every field and the bytes of the own version, until it is resolved`() {
        val upload = stage("a")
        val id = notices.add(notice(upload))
        store.remove("a")
        store.sweep()

        val kept = notice(upload).copy(id = id)
        assertEquals(kept, notices.get(kept))
        val again = upload.copy(reservationId = "again", replace = ReplaceTarget("r1", "b".repeat(64)))
        assertEquals(AddedReplace.Added, store.addReplace(again, null, emptyList()))
        store.remove("again")
        assertTrue(store.bytesOf(upload).isFile)

        notices.remove(kept)
        store.releaseBytes(upload.sha256)
        assertFalse(store.bytesOf(upload).exists())
        assertEquals(AddedReplace.BytesGone, store.addReplace(again, null, emptyList()), "without its bytes a file can't be sent")
        assertNull(store.get("again"))
        assertNull(store.get("a"))
    }

    @Test
    fun `a notice about a file brought back keeps no bytes, and a later one about the same version replaces it`() {
        val upload = stage("a")
        val first = notice(upload, ReplaceNoticeKind.Recreated).let { it.copy(id = notices.add(it)) }
        store.remove("a")
        assertFalse(store.bytesOf(upload).exists())

        notices.add(first.copy(id = 0))
        assertNull(notices.get(first))
    }

    @Test
    fun `a notice is found and changed only with its owner and file, and one per file the version stands next to`() {
        val upload = stage("a")
        val one = notice(upload).let { it.copy(id = notices.add(it), mineShared = true) }
        val two = one.copy(id = 0, other = one.other!!.copy(id = "r2")).let { it.copy(id = notices.add(it)) }
        assertNotNull(notices.get(one))

        assertNull(notices.update(one.copy(owner = UploadOwner("wiki:443", "ben"))) { it.copy(changedBy = null) })
        assertFalse(notices.remove(one.copy(mine = one.mine.copy(id = "elsewhere"))))
        assertNull(notices.update(two) { it.copy(changedBy = null) }!!.changedBy)
        assertEquals("Bob", notices.get(one)!!.changedBy)
        assertTrue(notices.get(two)!!.mineShared)
    }

    private fun replace(id: String, base: String = "b", createdAt: Long = 0) =
        stage(id).copy(replace = ReplaceTarget("r1", base), createdAt = createdAt).also { new -> store.update(id) { new } }

    private fun next(content: String) = store.write(content.byteInputStream()).let { bytes ->
        bytes to StagedUpload(
            reservationId = "next", owner = anna, path = "bilder/a.png", sha256 = bytes.blob.sha256, size = bytes.blob.size,
            mimeType = "image/png", replace = ReplaceTarget("r1", "b"), createdAt = 9,
        )
    }

    @Test
    fun `a new version takes the place of the earlier one at once, or nothing changes`() {
        val earlier = replace("a")
        val states = mutableListOf<List<String>>()
        val (bytes, upload) = next("newer")

        assertFailsWith<IllegalStateException> {
            store.addReplace(upload, bytes, listOf(earlier)) { error("the process ends here") }
        }
        assertEquals(listOf("a"), store.ofOwner(anna).map { it.reservationId })
        assertTrue(store.bytesOf(earlier).isFile, "the earlier version can still be sent")

        val (again, _) = next("newer")
        assertEquals(AddedReplace.Added, store.addReplace(upload, again, listOf(earlier)) { states += store.ofOwner(anna).map { it.reservationId } })
        assertEquals(listOf(listOf("next")), states)
        assertEquals("newer", store.bytesOf(upload).readText())
        assertFalse(store.bytesOf(earlier).exists())
    }

    @Test
    fun `a new version is not added when the earlier one changed meanwhile`() {
        val earlier = replace("a")
        val (bytes, upload) = next("newer")

        // it arrived, or is kept next to the file, or builds on another version by now
        assertEquals(AddedReplace.EarlierChanged, store.addReplace(upload, bytes, emptyList()))
        store.update("a") { it.copy(replace = ReplaceTarget("r1", "other")) }
        assertEquals(AddedReplace.EarlierChanged, store.addReplace(upload, bytes, listOf(earlier)))
        store.update("a") { it.copy(keptBoth = KeptVersion("r1", "bilder/a.png", "d", 5, 6)) }
        assertEquals(AddedReplace.EarlierChanged, store.addReplace(upload, bytes, listOf(earlier)))
        assertEquals(listOf("a"), store.ofOwner(anna).map { it.reservationId })

        assertEquals(AddedReplace.Added, store.addReplace(upload, bytes, emptyList()))
        assertEquals(setOf("a", "next"), store.ofOwner(anna).map { it.reservationId }.toSet())
    }

    @Test
    fun `notices go with the server they belong to, and to the account that signs in first`() {
        val upload = stage("a")
        val other = UploadOwner("other:443", "anna")
        val here = notice(upload).let { it.copy(id = notices.add(it.copy(owner = UploadOwner("wiki:443", "")))) }
        val there = notice(upload, owner = other).let { it.copy(id = notices.add(it)) }
        assertNull(notices.get(here))

        ScopeStagedFiles.adopt(boxStore, "wiki:443", "anna")
        assertEquals(here, notices.get(here))

        ScopeStagedFiles.forgetServer(boxStore, staging, "wiki:443")
        assertNull(notices.get(here))
        assertEquals(there, notices.get(there))
    }

    @Test
    fun `pages that can not be read are kept as they are by a change`() {
        stage("a")
        val box = boxStore.boxFor<StagedUploadEntity>()
        box.put(box.all.single().apply { documentsJson = "{broken" })

        store.update("a") { it.copy(received = 4) }

        assertEquals("{broken", box.all.single().documentsJson)
        assertEquals(4, store.get("a")!!.received)
    }

    @Test
    fun `the links of other pages are stored apart, and wait with the file once it is done`() {
        val own = LinkingPage("page", "actor-1", "index.md", "a.png")
        stage("a", documents = listOf(own))
        // as an earlier version of the app wrote it
        assertNull(boxStore.boxFor<StagedUploadEntity>().all.single().addedLinksJson)
        val other = LinkingPage("other", "actor-2", "other.md", "a.png")
        store.update("a") { it.copy(addedLinks = listOf(other)) }

        val again = ObjectBoxStagedUploadStore(StagedUploadPersistenceManager(WikiDatabase(boxStore)), StagedBlobStore(staging), Moshi.Builder().build())
        assertEquals(listOf(own), again.get("a")!!.documents)
        assertEquals(listOf(other), again.get("a")!!.addedLinks)

        val sent = SentItemStore(SentItemPersistenceManager(WikiDatabase(boxStore)), Moshi.Builder().build())
        sent.add(SentItem.of(again.get("a")!!.copy(state = StagedState.Registered), now = 1))
        val third = other.copy(id = "third")
        sent.add(SentItem.of(again.get("a")!!.copy(state = StagedState.Registered, addedLinks = listOf(third)), now = 1))
        assertEquals(listOf(other, third), sent.ofOwner(anna).single().waiting)
    }

    @Test
    fun `the files linked from a page are those of the owner only`() {
        val page = LinkingPage("page", "actor-1", "index.md", "a.png")
        stage("mine", documents = listOf(page))
        stage("other-server", owner = UploadOwner("other:443", "anna"), documents = listOf(page))

        assertEquals(listOf("mine"), store.allWithLinkFrom(anna, "page").map { it.reservationId })
    }

    @Test
    fun `the sweep deletes old temporary files and bytes no file has, nothing else`() {
        val kept = stage("a")
        val stray = File(staging, "f".repeat(64)).apply { writeText("x") }
        val old = File(staging, ".old.tmp").apply { writeText("x"); setLastModified(0) }
        val young = File(staging, ".young.tmp").apply { writeText("x") }

        assertEquals(2, store.sweep())

        assertTrue(store.bytesOf(kept).isFile)
        assertTrue(young.exists(), "it may still be written")
        assertFalse(old.exists())
        assertFalse(stray.exists())
    }

    @Test
    fun `the files of another account are counted and discarded alone, shared bytes stay`() {
        stage("a", content = "shared")
        val bobs = stage("bob", content = "shared", owner = UploadOwner("wiki:443", "bob"))
        stage("bob2", content = "only-bob", owner = UploadOwner("wiki:443", "bob"))
        stage("bob-other", content = "other", owner = UploadOwner("other:443", "bob"))

        assertEquals(2, ScopeStagedFiles.of(boxStore, "wiki:443", "bob"))

        val registered = ScopeStagedFiles.forgetAccount(boxStore, staging, "wiki:443", "bob")

        assertEquals(emptyList(), registered, "the server knows none of them")
        assertEquals(setOf("a", "bob-other"), boxStore.boxFor<StagedUploadEntity>().all.mapTo(HashSet()) { it.reservationId })
        assertTrue(store.bytesOf(bobs).isFile, "anna's file has the same bytes")
        assertEquals(2, staging.listFiles().orEmpty().size)
    }

    @Test
    fun `discarding the files of another account names those the server registered`() {
        val bobs = stage("bob", owner = UploadOwner("wiki:443", "bob"))
        stage("bob-staged", owner = UploadOwner("wiki:443", "bob"))
        stage("bob-rejected", owner = UploadOwner("wiki:443", "bob"))
        stage("bob-other", owner = UploadOwner("other:443", "bob"))
        stage("annas", owner = anna)
        store.update("bob") { it.copy(state = StagedState.Registered, received = 3) }
        store.update("bob-rejected") { it.copy(state = StagedState.Rejected, reason = "blocked") }
        store.update("bob-other") { it.copy(state = StagedState.Registered) }
        store.update("annas") { it.copy(state = StagedState.Registered) }

        val registered = ScopeStagedFiles.forgetAccount(boxStore, staging, "wiki:443", "bob")

        assertEquals(listOf(RegisteredFile("bob", bobs.sha256)), registered)
        assertEquals(setOf("bob-other", "annas"), boxStore.boxFor<StagedUploadEntity>().all.mapTo(HashSet()) { it.reservationId })
    }

    @Test
    fun `files staged before the first sign-in go to the account that signed in`() {
        stage("before", owner = UploadOwner("wiki:443", ""))
        stage("other-server", owner = UploadOwner("other:443", ""))
        stage("bobs", owner = UploadOwner("wiki:443", "bob"))

        assertEquals(1, ScopeStagedFiles.adopt(boxStore, "wiki:443", "anna"))

        assertEquals(UploadOwner("wiki:443", "anna"), store.get("before")!!.owner)
        assertEquals(UploadOwner("other:443", ""), store.get("other-server")!!.owner)
        assertEquals(UploadOwner("wiki:443", "bob"), store.get("bobs")!!.owner)
        assertEquals(0, ScopeStagedFiles.adopt(boxStore, "wiki:443", "anna"))
    }

    @Test
    fun `adopted files the server registered for no account register again under a new id`() {
        stage("registered", owner = UploadOwner("wiki:443", ""))
        store.update("registered") { it.copy(state = StagedState.Registered, received = 4, finalPath = "a.png") }
        stage("staged", owner = UploadOwner("wiki:443", ""))

        assertEquals(2, ScopeStagedFiles.adopt(boxStore, "wiki:443", "anna"))

        assertNull(store.get("registered"))
        val again = store.ofOwner(UploadOwner("wiki:443", "anna")).single { it.reservationId != "staged" }
        assertEquals(StagedState.Staged, again.state)
        assertEquals(0, again.received)
        assertNull(again.finalPath)
        assertEquals(StagedState.Staged, store.get("staged")!!.state)
    }

    @Test
    fun `the existing storage counts and forgets only the files of one server`() {
        stage("a", content = "shared")
        stage("b", content = "own")
        stage("rejected", content = "rejected")
        store.update("rejected") { it.copy(state = StagedState.Rejected, reason = "too-large") }
        stage("full", content = "full")
        store.update("full") { it.copy(state = StagedState.Rejected, reason = "quota") }
        val other = stage("c", content = "shared", owner = UploadOwner("other:443", "anna"))
        stage("bob", content = "bob", owner = UploadOwner("wiki:443", "bob"))

        assertEquals(3, ScopeStagedFiles.waiting(boxStore, "wiki:443", "anna"), "a file rejected for good does not sync")
        assertEquals(1, ScopeStagedFiles.waiting(boxStore, "other:443", "anna"))
        assertEquals(1, ScopeStagedFiles.lostOnRemoval(emptyList(), boxStore, "other:443"))
        assertEquals(5, ScopeStagedFiles.lostOnRemoval(emptyList(), boxStore, "wiki:443"))

        ScopeStagedFiles.forgetServer(boxStore, staging, "wiki:443")

        assertEquals(listOf("c"), boxStore.boxFor<StagedUploadEntity>().all.map { it.reservationId })
        assertTrue(store.bytesOf(other).isFile, "the other server's file has the same bytes")
        assertEquals(1, staging.listFiles().orEmpty().size)
    }

    @Test
    fun `what a server has already is forgotten with the server, the account, and at the first sign-in`() {
        val sent = SentItemStore(SentItemPersistenceManager(WikiDatabase(boxStore)), Moshi.Builder().build())
        fun sentTo(origin: String, account: String) = UploadOwner(origin, account).also {
            sent.put(SentItem(reservationId = "$origin/$account", owner = it, type = "resource", path = "a.png", doneAt = 1, namedAt = 1))
        }
        val nobody = sentTo("wiki:443", "")
        val bob = sentTo("wiki:443", "bob")
        val other = sentTo("other:443", "bob")
        sentTo("wiki:443", "anna")

        // the server refuses it as another account's from now on
        ScopeStagedFiles.adopt(boxStore, "wiki:443", "anna")
        assertEquals(setOf("bob", "anna"), sent.ofOwner(nobody).mapTo(HashSet()) { it.owner.account })
        ScopeStagedFiles.forgetAccount(boxStore, staging, "wiki:443", "bob")
        assertTrue(sent.ofOwner(bob).isEmpty())
        assertEquals(1, sent.ofOwner(anna).size)
        ScopeStagedFiles.forgetServer(boxStore, staging, "wiki:443")
        assertTrue(sent.ofOwner(anna).isEmpty())
        assertEquals(1, sent.ofOwner(other).size)
        ScopeStagedFiles.forgetAll(boxStore, staging)
        assertTrue(sent.ofOwner(other).isEmpty())
    }

    @Test
    fun `a scope of its own forgets everything`() {
        stage("a")
        ScopeStagedFiles.forgetAll(boxStore, staging)

        assertTrue(boxStore.boxFor<StagedUploadEntity>().all.isEmpty())
        assertFalse(staging.exists())
        assertNull(store.get("a"))
    }
}
