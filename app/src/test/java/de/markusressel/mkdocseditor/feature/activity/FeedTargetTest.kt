package de.markusressel.mkdocseditor.feature.activity

import de.markusressel.mkdocseditor.feature.activity.ui.FeedTarget
import de.markusressel.mkdocseditor.feature.activity.ui.target
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.section
import de.markusressel.mkdocsrestclient.dashboard.FeedEntryModel
import de.markusressel.mkdocsrestclient.dashboard.FeedKind
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FeedTargetTest {

    private val tree = WikiTree(section("root", "root", subsections = listOf(section("s-garten", "Garten"))))

    private fun entry(kind: String, itemType: String, path: String, documentId: String? = null) =
        FeedEntryModel(id = "e", time = Date(0), kind = kind, itemType = itemType, documentId = documentId, path = path)

    @Test
    fun `a page opens while it is there, a page that is gone does not`() {
        assertEquals(FeedTarget.Document("d1"), entry(FeedKind.EDITED, "document", "Garten/Beet.md", "d1").target(tree))
        assertNull(entry(FeedKind.DELETED, "document", "Weg.md").target(tree))
    }

    @Test
    fun `a folder is found by its path, as the feed names no id for it`() {
        assertEquals(FeedTarget.Section("s-garten"), entry(FeedKind.CREATED, "section", "Garten").target(tree))
        assertNull(entry(FeedKind.CREATED, "section", "Weg").target(tree))
        assertNull(entry(FeedKind.CREATED, "section", "Garten").target(null))
        // a new folder of the same name is another one
        assertNull(entry(FeedKind.DELETED, "section", "Garten").target(tree))
    }
}
