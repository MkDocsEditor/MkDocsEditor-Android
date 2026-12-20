package de.markusressel.mkdocseditor.feature.editor

import de.markusressel.mkdocseditor.feature.editor.domain.imageGenerationOf
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals

class ImageGenerationTest {

    private fun tree(photoFolder: String? = null, photoTime: Long = 0, pages: Int = 1): WikiTree {
        val photo = resourceData("photo", "photo.png").copy(modtime = Date(photoTime))
        val documents = (1..pages).map { documentData("page$it") }
        return WikiTree(
            if (photoFolder == null) {
                sectionData("root", documents = documents, resources = listOf(photo))
            } else {
                sectionData("root", documents = documents, subsections = listOf(sectionData(photoFolder, resources = listOf(photo))))
            }
        )
    }

    @Test
    fun `missing images load again when a file is moved or replaced, not when only pages change`() = runTest {
        val trees = MutableStateFlow<WikiTree?>(tree())
        val generations = mutableListOf<Int>()
        val collecting = launch(UnconfinedTestDispatcher(testScheduler)) { imageGenerationOf(trees).toList(generations) }

        trees.value = tree(pages = 2)
        trees.value = tree(photoFolder = "img")
        trees.value = tree(photoFolder = "img", photoTime = 1000)
        collecting.cancel()

        assertEquals(listOf(0, 1, 2), generations)
    }
}
