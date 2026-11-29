package de.markusressel.mkdocsrestclient.dashboard

import de.markusressel.mkdocsrestclient.toEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DashboardModelsTest {

    @Test
    fun `a feed page of the backend is read with all its fields`() {
        val page = """
            {"entries": [
              {"id": "e1", "time": "2026-11-06T10:00:00Z", "kind": "edited", "itemType": "document", "documentId": "d1",
               "path": "guide/setup.md", "authors": [
                 {"accountId": "a1", "username": "anna", "displayName": "Anna", "color": "#1971c2", "avatar": "0123456789abcdef"},
                 {"displayName": "External change", "color": "#868e96", "avatar": null}
               ], "summary": {"linesAdded": 3, "linesRemoved": 1, "headings": ["Setup"]}},
              {"id": "e2", "time": "2026-11-06T09:00:00Z", "kind": "moved", "itemType": "section",
               "path": "b/guide", "oldPath": "guide", "authors": []}
            ], "next": "c2"}
        """.trimIndent().toEntity<FeedPageModel>()

        assertEquals("c2", page.next)
        val edited = page.entries[0]
        assertEquals(FeedKind.EDITED, edited.kind)
        assertEquals(listOf("Setup"), edited.summary?.headings)
        assertNull(edited.authors[1].accountId)
        val moved = page.entries[1]
        assertNull(moved.documentId)
        assertEquals("guide", moved.oldPath)
        assertNull(moved.summary)
    }

    @Test
    fun `the changed lines of an edit are read, and are null from an older backend`() {
        val page = """
            {"entries": [
              {"id": "e1", "time": "2026-11-06T10:00:00Z", "kind": "edited", "itemType": "document", "path": "a.md",
               "summary": {"linesAdded": 3, "linesRemoved": 1, "headings": ["Setup"], "textHash": "9f2c1a0b7d3e4f55",
                 "ranges": [{"line": 12, "count": 3, "heading": "Setup", "headingOccurrence": 1, "offset": 4},
                            {"line": 2, "count": 0, "heading": null, "headingOccurrence": 0, "offset": 1}]}},
              {"id": "e2", "time": "2026-11-06T10:00:00Z", "kind": "edited", "itemType": "document", "path": "a.md",
               "summary": {"linesAdded": 0, "linesRemoved": 0, "headings": [], "textHash": "9f2c1a0b7d3e4f55", "ranges": []}},
              {"id": "e3", "time": "2026-11-06T10:00:00Z", "kind": "edited", "itemType": "document", "path": "a.md",
               "summary": {"linesAdded": 1, "linesRemoved": 0, "headings": [], "ranges": null}}
            ]}
        """.trimIndent().toEntity<FeedPageModel>()

        val summary = page.entries[0].summary!!
        assertEquals("9f2c1a0b7d3e4f55", summary.textHash)
        assertEquals(
            listOf(FeedRangeModel(12, 3, "Setup", 1, 4), FeedRangeModel(2, 0, null, 0, 1)),
            summary.ranges,
        )
        assertEquals(emptyList(), page.entries[1].summary?.ranges)
        assertNull(page.entries[2].summary?.ranges)
        assertNull(page.entries[2].summary?.textHash)
    }

    @Test
    fun `pins and feed entries have the title of their page`() {
        val pins = """
            {"family": [{"documentId": "d1", "path": "guide/setup.md", "name": "setup", "title": "Getting started",
              "pinnedAt": "2026-11-06T10:00:00Z", "pinnedBy": {"displayName": "Anna", "color": "#1971c2"}}]}
        """.trimIndent().toEntity<PinsModel>()
        val feed = """
            {"entries": [
              {"id": "e1", "time": "2026-11-06T10:00:00Z", "kind": "edited", "itemType": "document", "documentId": "d1",
               "title": "Getting started", "path": "guide/setup.md"},
              {"id": "e2", "time": "2026-11-06T09:00:00Z", "kind": "deleted", "itemType": "document",
               "title": null, "path": "old.md"}
            ]}
        """.trimIndent().toEntity<FeedPageModel>()

        assertEquals("Getting started", pins.family.single().title)
        assertEquals("Getting started", feed.entries[0].title)
        assertNull(feed.entries[1].title)
    }

    @Test
    fun `pins and feed entries of a backend without page-meta have no title`() {
        val pins = """
            {"family": [{"documentId": "d1", "path": "index.md", "name": "index", "pinnedAt": "2026-11-06T10:00:00Z",
              "pinnedBy": {"displayName": "Anna", "color": "#1971c2"}}]}
        """.trimIndent().toEntity<PinsModel>()
        val feed = """
            {"entries": [{"id": "e1", "time": "2026-11-06T10:00:00Z", "kind": "edited", "itemType": "document",
              "path": "index.md"}]}
        """.trimIndent().toEntity<FeedPageModel>()

        assertNull(pins.family.single().title)
        assertNull(feed.entries.single().title)
    }

    @Test
    fun `a stored dashboard reads back the same`() {
        val pins = """
            {"family": [{"documentId": "d1", "path": "index.md", "name": "index", "pinnedAt": "2026-11-06T10:00:00Z",
              "pinnedBy": {"accountId": "a1", "username": "anna", "displayName": "Anna", "color": "#1971c2"}}],
             "personal": []}
        """.trimIndent().toEntity<PinsModel>()
        val snapshot = DashboardSnapshotModel(pins = pins, feed = FeedPageModel(next = "c1"))

        assertEquals(snapshot, DashboardSnapshotModel.parse(snapshot.toJson()))
        assertNull(DashboardSnapshotModel.parse("not json"))
    }

    @Test
    fun `the filters of the feed become query parameters, an empty filter none`() {
        val dashboard = FeedFilter(
            kinds = setOf(FeedKind.MOVED, FeedKind.EDITED, FeedKind.CREATED),
            itemType = "document",
            exists = true,
            authors = setOf(FeedAuthorClass.ME, FeedAuthorClass.EXTERNAL),
        )
        assertEquals(
            listOf("kind" to "created,edited,moved", "itemType" to "document", "exists" to "true", "author" to "external,me"),
            dashboard.parameters(),
        )
        assertEquals(emptyList(), FeedFilter().parameters())
    }
}
