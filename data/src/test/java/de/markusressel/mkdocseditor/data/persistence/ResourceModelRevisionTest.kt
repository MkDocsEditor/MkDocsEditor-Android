package de.markusressel.mkdocseditor.data.persistence

import de.markusressel.mkdocseditor.data.persistence.entity.ResourceEntity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ResourceModelRevisionTest : PersistenceTestBase() {

    @Test
    fun `the revision of a model is stored, and a resource without one reads null`() {
        val box = resources.standardOperation()
        box.put(ResourceEntity(id = "r1", name = "halter.scad", modelRevision = "abc-1"))
        box.put(ResourceEntity(id = "r2", name = "foto.png"))

        val stored = box.all.associateBy { it.id }
        assertEquals("abc-1", stored.getValue("r1").modelRevision)
        assertNull(stored.getValue("r2").modelRevision)

        // a new tree replaces it
        box.put(ResourceEntity(id = "r1", name = "halter.scad", modelRevision = "abc-2"))
        assertEquals("abc-2", box.all.single { it.id == "r1" }.modelRevision)
    }
}
