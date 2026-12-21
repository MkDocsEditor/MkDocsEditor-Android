package de.markusressel.mkdocseditor.data.persistence

import de.markusressel.mkdocseditor.data.persistence.entity.StagedUploadEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StagedUploadPersistenceManagerTest : PersistenceTestBase() {

    private val staged by lazy { StagedUploadPersistenceManager(database) }

    private fun upload(id: String, origin: String = "wiki:443", account: String = "anna", sha256: String = "sha-$id", createdAt: Long = 0) =
        StagedUploadEntity(reservationId = id, origin = origin, account = account, sha256 = sha256, state = "staged", createdAt = createdAt)

    @Test
    fun `the files of an owner come oldest first, those of others not`() {
        staged.put(upload("new", createdAt = 2))
        staged.put(upload("old", createdAt = 1))
        staged.put(upload("bob", account = "bob"))
        staged.put(upload("other", origin = "other:443"))

        assertEquals(listOf("old", "new"), staged.ofOwner("wiki:443", "anna").map { it.reservationId })
    }

    @Test
    fun `a change and a removal find the file by its reservation id`() {
        staged.put(upload("a"))

        staged.update("a") { it.state = "registered" }
        assertEquals("registered", staged.byReservationId("a")?.state)

        assertEquals("a", staged.remove("a")?.reservationId)
        assertNull(staged.byReservationId("a"))
        assertNull(staged.remove("a"))
    }

    @Test
    fun `bytes are referenced as long as a file has them`() {
        staged.put(upload("a", sha256 = "same"))
        staged.put(upload("b", sha256 = "same"))

        staged.remove("a")
        assertTrue(staged.isBlobReferenced("same"))
        staged.remove("b")
        assertFalse(staged.isBlobReferenced("same"))
    }

    @Test
    fun `counting and deleting in a scope can be limited to a server`() {
        staged.put(upload("a"))
        staged.put(upload("b", account = "bob"))
        staged.put(upload("c", origin = "other:443", sha256 = "other"))

        assertEquals(3, StagedUploadPersistenceManager.countIn(boxStore, origin = null, account = null))
        assertEquals(1, StagedUploadPersistenceManager.countIn(boxStore, origin = "wiki:443", account = "anna"))

        assertEquals(setOf("other"), StagedUploadPersistenceManager.deleteIn(boxStore, origin = "other:443"))
        assertEquals(listOf("a"), staged.ofOwner("wiki:443", "anna").map { it.reservationId })
        assertEquals(2, StagedUploadPersistenceManager.countIn(boxStore, origin = null, account = null))
    }
}
