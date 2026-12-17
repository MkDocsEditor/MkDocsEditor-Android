package de.markusressel.mkdocseditor.feature.editor

import de.markusressel.mkdocseditor.feature.editor.domain.modelVersionsOf
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.res
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.section
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ModelGenerationTest {

    private fun tree(model: String? = "a", photoTime: Long = 0, stlTime: Long = 0) = WikiTree(
        section(
            "root", "",
            subsections = listOf(
                section(
                    "teile", "teile",
                    resources = listOf(
                        res("r1", "halter.scad").copy(modelRevision = model),
                        res("r2", "halter.stl").copy(modtime = Date(stlTime)),
                        res("r3", "foto.png").copy(modtime = Date(photoTime)),
                    ),
                )
            ),
        )
    )

    @Test
    fun `the stills of the preview load again when a model changes, not for other files`() {
        val generation = modelVersionsOf(tree())
        assertEquals(generation, modelVersionsOf(tree()))
        assertEquals(generation, modelVersionsOf(tree(photoTime = 1000)))
        assertNotEquals(generation, modelVersionsOf(tree(model = "b")))
        assertNotEquals(generation, modelVersionsOf(tree(stlTime = 1000)))
    }
}
