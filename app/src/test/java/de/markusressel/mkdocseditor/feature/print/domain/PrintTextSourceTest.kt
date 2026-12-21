package de.markusressel.mkdocseditor.feature.print.domain

import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.StoredDocument
import kotlinx.coroutines.test.runTest
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

class PrintTextSourceTest {

    private val store = InMemoryDocumentStore()
    private var server: String? = "server text"
    private var stored: String? = "stored text"
    private var serverAsked = 0

    private val source = PrintTextSource(
        localDocumentStore = store,
        storedText = { stored?.let { StoredText(it, modtime = 0) } },
        serverText = { serverAsked++; server?.let { ServerText.Text(it) } ?: ServerText.Unavailable(UnavailableReason.OFFLINE) },
    )

    /** a local copy with [text]; the server is known to have all of it unless [unsynced] */
    private fun localCopy(text: String, unsynced: Boolean, origin: String? = ORIGIN) {
        val document = Document()
        document.startTransaction().use { tx ->
            val content = tx.set(ObjectId.ROOT, AutomergeTextDocument.CONTENT_KEY, ObjectType.TEXT)
            tx.spliceText(content, 0, 0, text)
            tx.commit()
        }
        val automerge = AutomergeTextDocument.fromDocument(document)
        store.save(
            DOCUMENT,
            StoredDocument(
                documentState = automerge.save(),
                actorId = "00".repeat(16),
                epoch = "e1",
                serverHeads = if (unsynced) emptyList() else automerge.headsHex,
                heads = automerge.headsHex,
                origin = origin,
            ),
        )
    }

    @Test
    fun `the editor text wins, and nothing else is read`() = runTest {
        localCopy("local text", unsynced = true)

        assertEquals("typed just now", source.load(DOCUMENT, ORIGIN, liveText = "typed just now"))
        assertEquals(0, serverAsked)
    }

    @Test
    fun `a local copy with changes the server does not have wins over the server`() = runTest {
        localCopy("offline edits", unsynced = true)

        assertEquals("offline edits", source.load(DOCUMENT, ORIGIN, liveText = null))
        assertEquals(0, serverAsked)
    }

    @Test
    fun `a synced local copy can be months old, so the server's text wins`() = runTest {
        localCopy("months old", unsynced = false)

        assertEquals("server text", source.load(DOCUMENT, ORIGIN, liveText = null))
    }

    @Test
    fun `offline the stored text, which the background sync keeps up to date, wins over a synced local copy`() = runTest {
        localCopy("months old", unsynced = false)
        server = null

        assertEquals("stored text", source.load(DOCUMENT, ORIGIN, liveText = null))
    }

    @Test
    fun `offline without a stored text the local copy is printed`() = runTest {
        localCopy("months old", unsynced = false)
        server = null
        stored = null

        assertEquals("months old", source.load(DOCUMENT, ORIGIN, liveText = null))
    }

    @Test
    fun `a page that was never opened comes from the server`() = runTest {
        stored = null

        assertEquals("server text", source.load(DOCUMENT, ORIGIN, liveText = null))
    }

    @Test
    fun `the local copy of another server with the same id is never printed`() = runTest {
        localCopy("other server's edits", unsynced = true, origin = "other.example.com:443")
        server = null
        stored = null

        assertNull(source.load(DOCUMENT, ORIGIN, liveText = null))
    }

    @Test
    fun `an old local copy without a server counts as this server's`() = runTest {
        localCopy("offline edits", unsynced = true, origin = null)

        assertEquals("offline edits", source.load(DOCUMENT, ORIGIN, liveText = null))
    }

    @Test
    fun `nothing anywhere`() = runTest {
        server = null
        stored = null

        assertNull(source.load(DOCUMENT, ORIGIN, liveText = null))
    }

    @Test
    fun `each source is only read when the ones before it gave nothing`() = runTest {
        val text = printText(
            live = null,
            local = { LocalText("edits", unsynced = true) },
            server = { fail("the server is not needed") },
            stored = { fail("the stored text is not needed") },
        )

        assertEquals("edits", text)
    }

    @Test
    fun `an empty page is a page, not a missing one`() = runTest {
        assertEquals("", printText(live = "", local = { fail("not needed") }, server = { "old" }, stored = { "older" }))
    }

    private companion object {
        const val DOCUMENT = "d1"
        const val ORIGIN = "wiki.example.com:443"
    }
}
