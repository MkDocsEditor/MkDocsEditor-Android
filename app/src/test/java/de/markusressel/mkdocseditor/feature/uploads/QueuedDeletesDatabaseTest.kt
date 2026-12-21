package de.markusressel.mkdocseditor.feature.uploads

import com.squareup.moshi.Moshi
import de.markusressel.mkdocseditor.data.persistence.QueuedDeletePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.data.persistence.entity.MyObjectBox
import de.markusressel.mkdocseditor.feature.uploads.data.FileVersion
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingSource
import de.markusressel.mkdocseditor.feature.uploads.data.ObjectBoxQueuedDeleteStore
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteState
import de.markusressel.mkdocseditor.feature.uploads.data.ServerVersion
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import io.objectbox.BoxStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.nio.file.Files
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** [ObjectBoxQueuedDeleteStore] on a real database */
class QueuedDeletesDatabaseTest {

    private val anna = UploadOwner("wiki:443", "anna")
    private val ben = UploadOwner("wiki:443", "ben")
    private lateinit var directory: File
    private lateinit var boxStore: BoxStore
    private lateinit var store: ObjectBoxQueuedDeleteStore

    @BeforeEach
    fun open() {
        directory = Files.createTempDirectory("queued-deletes-test").toFile()
        boxStore = MyObjectBox.builder().directory(File(directory, "db")).build()
        store = ObjectBoxQueuedDeleteStore(QueuedDeletePersistenceManager(WikiDatabase(boxStore)), Moshi.Builder().build())
    }

    @AfterEach
    fun close() {
        boxStore.close()
        directory.deleteRecursively()
    }

    private fun delete(owner: UploadOwner = anna, resourceId: String = "r1", createdAt: Long = 1) = QueuedDelete(
        owner = owner, resourceId = resourceId, path = "garten/$resourceId.jpg", name = "$resourceId.jpg", sha256 = null,
        modtime = Date(5), filesize = 10, seenPages = null, createdAt = createdAt,
    )

    @Test
    fun `every field comes back as it was stored`() {
        val full = delete().copy(
            sha256 = "a".repeat(64), seenPages = listOf("p1"), state = QueuedDeleteState.Changed, currentSha256 = "b".repeat(64),
            currentVersion = FileVersion(Date(9), 12), anyVersion = true, newPages = listOf(LinkingSource("p2", "p2.md")),
            failures = 2, retryAt = 77, confirmLinksAtSend = true, sameAs = ServerVersion("r3", "garten/r3.jpg", "c".repeat(64), 10, 8),
        )
        val id = store.add(full)

        assertEquals(full.copy(id = id), store.get(full.copy(id = id)))
    }

    @Test
    fun `unknown links and no current version stay unknown`() {
        val id = store.add(delete())

        val stored = store.get(delete().copy(id = id))!!
        assertNull(stored.seenPages)
        assertNull(stored.currentVersion)
    }

    @Test
    fun `a file deleted again replaces its record, per account`() {
        store.add(delete(createdAt = 1))
        store.add(delete(owner = ben, createdAt = 2))
        val again = store.add(delete(createdAt = 3))

        assertEquals(listOf(again), store.ofOwner(anna).map { it.id })
        assertEquals(1, store.ofOwner(ben).size)
    }

    @Test
    fun `an update changes the record, a removed one is gone`() {
        val queued = delete().copy(id = store.add(delete()))

        store.update(queued) { it.copy(state = QueuedDeleteState.MoreLinks, newPages = listOf(LinkingSource("p3", "p3.md"))) }
        assertEquals(QueuedDeleteState.MoreLinks, store.get(queued)!!.state)

        store.remove(queued)
        assertNull(store.get(queued))
        assertNull(store.update(queued) { it })
    }

    @Test
    fun `a record of another wiki with the same id is not found, changed or removed`() {
        val here = delete().copy(id = store.add(delete()))

        listOf(here.copy(owner = UploadOwner("other:443", "anna")), here.copy(owner = ben), here.copy(resourceId = "r2")).forEach { other ->
            assertNull(store.get(other))
            assertNull(store.update(other) { it.failed(0) })
            assertFalse(store.remove(other))
        }

        assertEquals(here, store.get(here))
    }
}
