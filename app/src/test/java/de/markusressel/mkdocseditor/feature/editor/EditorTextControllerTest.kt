package de.markusressel.mkdocseditor.feature.editor

import de.markusressel.mkdocseditor.feature.editor.domain.AuthorRun
import de.markusressel.mkdocsrestclient.reference.AuthorshipModel
import de.markusressel.mkdocsrestclient.reference.AuthorshipRunModel
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.TextRange
import de.markusressel.mkdocseditor.feature.editor.domain.FormatAction
import de.markusressel.mkdocseditor.feature.editor.ui.EditorTextController
import de.markusressel.mkdocseditor.feature.editor.ui.MAX_REVEAL_LENGTH
import de.markusressel.mkdocsrestclient.sync.automerge.AgentReveal
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.DocumentVersion
import de.markusressel.mkdocsrestclient.sync.automerge.EditableTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.RemotePeer
import de.markusressel.mkdocsrestclient.sync.automerge.RemoteSelection
import de.markusressel.mkdocsrestclient.sync.automerge.withLineFeeds
import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EditorTextControllerTest {

    private class TestDocument(text: String, override val localAuthor: String? = null) : EditableTextDocument {
        val automerge: AutomergeTextDocument = run {
            val document = Document()
            document.startTransaction().use { tx ->
                val content = tx.set(ObjectId.ROOT, AutomergeTextDocument.CONTENT_KEY, ObjectType.TEXT)
                tx.spliceText(content, 0, 0, text)
                tx.commit()
            }
            AutomergeTextDocument.fromDocument(document)
        }
        override val text: String get() = automerge.text
        override val version: DocumentVersion get() = automerge.version
        override fun applyLocalEdit(base: DocumentVersion, baseText: String, splices: List<TextSplice>) =
            automerge.applySplicesAt(base, baseText, splices)


        /** what a sync message from another user does */
        fun remoteEdit(newText: String): List<TextSplice> {
            val other = AutomergeTextDocument.fromDocument(automerge.document.fork())
            other.applyLocalText(newText)
            return automerge.merge(other)
        }
    }

    private var editMode = true
    private var edits = 0
    private val selections = mutableListOf<TextRange>()

    private fun controller() = EditorTextController(
        editModeActive = { editMode },
        onSelectionChanged = { selections += it },
        onEdited = { edits++ },
    )

    private val posted = ArrayDeque<() -> Unit>()

    private fun runPosted() {
        while (posted.isNotEmpty()) posted.removeFirst()()
    }

    private fun formattingController(formatTables: Boolean = true) = EditorTextController(
        editModeActive = { editMode },
        formatTables = { formatTables },
        post = { posted += it },
    )

    private val table = "| a | b |\n|-|-|\n| x | y |\n\nafter"
    private val formattedTable = "| a   | b   |\n|-----|-----|\n| x   | y   |\n\nafter"

    @Test
    fun `text pasted with carriage returns shows like the document has it`() {
        val automerge = TestDocument("ab")
        // as a document session does it
        val document = object : EditableTextDocument by automerge {
            override val text get() = automerge.text
            override val version get() = automerge.version
            override fun applyLocalEdit(base: DocumentVersion, baseText: String, splices: List<TextSplice>) =
                automerge.applyLocalEdit(base, baseText, splices.map { TextSplice(it.index, it.deleteCount, it.insert.withLineFeeds()) })
        }
        val controller = controller()
        controller.bind(document)
        controller.select(1, 1)
        controller.editorState.replaceSelection("1\r\n2\r3")

        assertEquals("a1\n2\n3b", automerge.text)
        assertEquals("a1\n2\n3b", controller.text)
        assertEquals(TextRange(6), controller.selection)
        controller.editorState.replaceSelection("!")
        assertEquals("a1\n2\n3!b", automerge.text)
        assertEquals(automerge.text, controller.text)
    }

    @Test
    fun `a table is formatted when the cursor leaves it, and the cursor stays where it is`() {
        val document = TestDocument(table)
        val controller = formattingController()
        controller.bind(document)
        controller.select(2, 2)
        runPosted()
        assertEquals(table, document.text)

        controller.select(table.length - 2, table.length - 2)
        runPosted()
        assertEquals(formattedTable, document.text)
        assertEquals(formattedTable, controller.text)
        assertEquals(TextRange(formattedTable.length - 2), controller.selection)
    }

    @Test
    fun `a new line after the last row formats the table`() {
        val text = "| a | b |\n|-|-|\n| x | y |"
        val document = TestDocument(text)
        val controller = formattingController()
        controller.bind(document)
        controller.select(text.length, text.length)
        controller.editorState.replaceSelection("\n")
        runPosted()
        assertEquals("| a   | b   |\n|-----|-----|\n| x   | y   |\n", document.text)
        assertEquals(TextRange(document.text.length), controller.selection)
    }

    @Test
    fun `a table is not formatted while the cursor moves inside it, nor with the setting off`() {
        val document = TestDocument(table)
        val controller = formattingController()
        controller.bind(document)
        controller.select(2, 2)
        controller.select(20, 20)
        runPosted()
        assertEquals(table, document.text)

        val off = formattingController(formatTables = false)
        val other = TestDocument(table)
        off.bind(other)
        off.select(2, 2)
        off.select(table.length, table.length)
        runPosted()
        assertEquals(table, other.text)
    }

    @Test
    fun `a URL pasted over selected text becomes a reference link`() {
        val text = "| Sylvia | Buch |\n|---|---|\n\nmore"
        val document = TestDocument(text)
        val controller = formattingController(formatTables = false)
        controller.bind(document)
        val start = text.indexOf("Buch")
        controller.select(start, start + 4)
        controller.editorState.replaceSelection("https://example.com/buch")
        runPosted()
        val expected = "| Sylvia | [Buch][buch] |\n|---|---|\n\n[buch]: https://example.com/buch\n\nmore"
        assertEquals(expected, document.text)
        assertEquals(expected, controller.text)
        assertEquals(TextRange(start + "[Buch][buch]".length), controller.selection)
    }

    @Test
    fun `deleting the text above a table does not format a table the cursor was never in`() {
        val text = "first line\nsecond line\n\n" + table
        val document = TestDocument(text)
        val controller = formattingController()
        controller.bind(document)
        // the end of the selection, in the text before the delete, is in the table after it
        controller.select(0, 23)
        controller.editorState.replaceSelection("")
        runPosted()
        assertEquals(text.substring(23), document.text)
    }

    @Test
    fun `a table another user has a cursor in is not formatted`() {
        val document = TestDocument(table)
        val controller = formattingController()
        controller.bind(document)
        controller.onPeersChanged(listOf(RemotePeer("c1", "anna", null, null, listOf(RemoteSelection(20, 20)))))
        controller.select(2, 2)
        controller.select(table.length, table.length)
        runPosted()
        assertEquals(table, document.text)
    }

    @Test
    fun `putting the URL back over a made reference link keeps the URL`() {
        val text = "a [Buch][buch]\n\n[buch]: https://example.com/buch"
        val document = TestDocument(text)
        val controller = formattingController()
        controller.bind(document)
        controller.select(2, 14)
        controller.editorState.replaceSelection("https://example.com/buch")
        runPosted()
        assertEquals("a https://example.com/buch\n\n[buch]: https://example.com/buch", document.text)
    }

    @Test
    fun `typed text over a selection stays as it is`() {
        val document = TestDocument("a Buch")
        val controller = formattingController()
        controller.bind(document)
        controller.select(2, 6)
        controller.editorState.replaceSelection("h")
        runPosted()
        assertEquals("a h", document.text)
    }

    @Test
    fun `a bound document shows up in the editor`() {
        val controller = controller()
        controller.bind(TestDocument("hello"))
        assertEquals("hello", controller.editorState.text)
        assertEquals("hello", controller.text)
    }

    @Test
    fun `typing goes into the document, but not outside of the edit mode`() {
        val document = TestDocument("hello")
        val controller = controller()
        controller.bind(document)
        controller.select(5, 5)

        controller.editorState.replaceSelection("!")
        assertEquals("hello!", document.text)
        assertEquals(0, edits)

        editMode = false
        controller.editorState.replaceSelection("?")
        assertEquals("hello!", document.text)
        assertEquals("hello!", controller.text)
    }

    @Test
    fun `typing counts as a local edit, a remote change does not`() {
        var localEdits = 0
        val document = TestDocument("hello")
        val controller = EditorTextController(editModeActive = { true }, onLocalEdit = { localEdits++ })
        controller.bind(document)
        controller.select(5, 5)

        controller.editorState.replaceSelection("!")
        assertEquals(1, localEdits)

        controller.onRemoteChange("hello! there", listOf(TextSplice(6, 0, " there")))
        assertEquals(1, localEdits)
    }

    @Test
    fun `formatting wraps the selection, and counts as an edit`() {
        val document = TestDocument("one two")
        val controller = controller()
        controller.bind(document)
        controller.select(4, 7)
        assertEquals("two", controller.selectedText)

        controller.applyFormat(FormatAction.Bold)

        assertEquals("one **two**", document.text)
        assertEquals(1, edits)
    }

    @Test
    fun `a selection outside of the text stays inside of it`() {
        val controller = controller()
        controller.bind(TestDocument("abc"))
        controller.select(-5, 99)
        assertEquals(TextRange(0, 3), controller.selection)
    }

    @Test
    fun `markdown replaces the selection, or goes after it`() {
        val document = TestDocument("abc")
        val controller = controller()
        controller.bind(document)

        controller.select(1, 2)
        controller.insertAtSelection("X")
        assertEquals("aXc", document.text)

        controller.select(0, 1)
        controller.insertAfterSelection("Y")
        assertEquals("aYXc", document.text)
        assertEquals(2, edits)
    }

    @Test
    fun `a replaced range keeps the rest of the text`() {
        val document = TestDocument("[a](old.md) b")
        val controller = controller()
        controller.bind(document)
        controller.replace(4, 10, "new.md")
        assertEquals("[a](new.md) b", document.text)
    }

    @Test
    fun `a remote change shows up at once, also while the user types`() {
        val document = TestDocument("hello")
        val controller = controller()
        controller.bind(document)
        controller.select(5, 5)
        controller.editorState.replaceSelection("!")

        val splices = document.remoteEdit("remote hello!")
        controller.onRemoteChange(document.text, splices)

        assertEquals("remote hello!", controller.text)
        assertEquals(TextRange(13), controller.selection)
        controller.editorState.replaceSelection("?")
        assertEquals("remote hello!?", document.text)
    }

    @Test
    fun `an editor that differs from the document after a remote change takes its text`() {
        val document = TestDocument("hello")
        val controller = controller()
        controller.bind(document)

        val splices = document.remoteEdit("hello world")
        controller.onRemoteChange(document.text, splices.drop(1) + TextSplice(0, 0, "wrong"))

        assertEquals("hello world", controller.text)
    }

    @Test
    fun `only the user moves the reported selection`() {
        val document = TestDocument("hello")
        val controller = controller()
        controller.bind(document)
        assertTrue(selections.isEmpty())

        controller.select(5, 5)
        assertEquals(listOf(TextRange(5)), selections)

        val splices = document.remoteEdit(">> hello")
        controller.onRemoteChange(document.text, splices)
        assertEquals(TextRange(8), controller.selection)
        assertEquals(listOf(TextRange(5)), selections)

        controller.select(0, 0)
        assertEquals(listOf(TextRange(5), TextRange(0)), selections)
    }

    @Test
    fun `other users are kept until another document comes`() {
        val controller = controller()
        controller.bind(TestDocument("hello"))
        val peer = RemotePeer("client", "other", null, null, listOf(RemoteSelection(2, 3)))

        controller.onPeersChanged(listOf(peer))
        assertEquals(listOf(peer), controller.peers.value)

        controller.bind(TestDocument("other"))
        assertTrue(controller.peers.value.isEmpty())
    }

    @Test
    fun `a detached text is shown until the document has a text`() {
        val controller = controller()
        controller.showDetachedText("cached")
        assertEquals("cached", controller.text)

        controller.bind(TestDocument("server"))
        controller.showDetachedText("cached")
        assertEquals("server", controller.text)
    }

    private fun TestDocument.authorship(vararg runs: AuthorshipRunModel) = AuthorshipModel(
        heads = automerge.headsHex,
        runs = runs.toList(),
    )

    @Test
    fun `an answer for the current state shows, and moves with the next edit in the same call`() {
        val controller = controller()
        val document = TestDocument("abcd")
        controller.bind(document)

        assertTrue(controller.showAuthors(document.authorship(AuthorshipRunModel(0, 4, "1", "anna"))))
        assertEquals(listOf(AuthorRun(0, 4, "anna")), controller.authorRuns.value.runs)

        controller.select(2, 2)
        controller.editorState.replaceSelection("xy")

        assertEquals(
            listOf(AuthorRun(0, 2, "anna"), AuthorRun(2, 4, null), AuthorRun(4, 6, "anna")),
            controller.authorRuns.value.runs,
        )
    }

    @Test
    fun `an answer for another state of the text is not used`() {
        val controller = controller()
        val document = TestDocument("abcd")
        controller.bind(document)
        val old = document.authorship(AuthorshipRunModel(0, 4, "1", "anna"))

        controller.onRemoteChange("abcde", document.remoteEdit("abcde"))

        assertFalse(controller.showAuthors(old))
        assertTrue(controller.authorRuns.value.runs.isEmpty())
    }

    @Test
    fun `a remote change moves the authors with it`() {
        val controller = controller()
        val document = TestDocument("abcd")
        controller.bind(document)
        controller.showAuthors(document.authorship(AuthorshipRunModel(0, 4, "1", "anna")))

        controller.onRemoteChange("zabcd", document.remoteEdit("zabcd"))

        assertEquals(listOf(AuthorRun(0, 1, null), AuthorRun(1, 5, "anna")), controller.authorRuns.value.runs)
    }

    @Test
    fun `drawing an author color follows a color that arrives later`() {
        val controller = controller()
        val reads = mutableSetOf<Any>()
        val writes = mutableSetOf<Any>()

        Snapshot.observe(readObserver = { reads += it }) { controller.authorColors["anna"] }
        Snapshot.observe(writeObserver = { writes += it }) {
            controller.onAuthorColorsChanged(mapOf("anna" to "#e8590c"))
        }

        assertTrue(reads.intersect(writes).isNotEmpty())
        assertEquals("#e8590c", controller.authorColors["anna"])
    }

    @Test
    fun `the user's own typing gets their name at once, also before the first answer`() {
        val controller = controller()
        controller.bind(TestDocument("abcd", localAuthor = "anna"))
        controller.select(4, 4)

        controller.editorState.replaceSelection("ef")

        assertEquals(listOf(AuthorRun(4, 6, "anna")), controller.authorRuns.value.runs)
    }

    @Test
    fun `the user's typing joins their run, and splits the run of another author`() {
        val controller = controller()
        val document = TestDocument("abcd", localAuthor = "anna")
        controller.bind(document)
        controller.showAuthors(document.authorship(AuthorshipRunModel(0, 2, "1", "anna"), AuthorshipRunModel(2, 4, "2", "bob")))

        controller.select(2, 2)
        controller.editorState.replaceSelection("x")
        controller.select(4, 4)
        controller.editorState.replaceSelection("y")

        assertEquals(
            listOf(AuthorRun(0, 3, "anna"), AuthorRun(3, 4, "bob"), AuthorRun(4, 5, "anna"), AuthorRun(5, 6, "bob")),
            controller.authorRuns.value.runs,
        )
    }

    @Test
    fun `the answer of the backend replaces the runs of the instant guess`() {
        val controller = controller()
        val document = TestDocument("abcd", localAuthor = "anna")
        controller.bind(document)
        controller.select(4, 4)
        controller.editorState.replaceSelection("ef")

        assertTrue(controller.showAuthors(document.authorship(AuthorshipRunModel(0, 6, "1", "bob"))))

        assertEquals(listOf(AuthorRun(0, 6, "bob")), controller.authorRuns.value.runs)
    }

    @Test
    fun `a remote change of a known author gets their name, an unknown one waits for the backend`() {
        val controller = controller()
        val document = TestDocument("abcd")
        controller.bind(document)

        controller.onRemoteChange("zabcd", document.remoteEdit("zabcd"), author = "bob")
        controller.onRemoteChange("zabcdy", document.remoteEdit("zabcdy"), author = null)

        assertEquals(listOf(AuthorRun(0, 1, "bob"), AuthorRun(5, 6, null)), controller.authorRuns.value.runs)
    }

    @Test
    fun `the text of an agent is hidden in the call that applies it, and typing shows it`() {
        val document = TestDocument("hello world")
        val controller = controller()
        controller.bind(document)
        controller.revealAllowed = true
        controller.onPeersChanged(listOf(RemotePeer("agent-1", "bob", null, null, listOf(RemoteSelection(17, 17)))))

        RevealFrames(controller).use { frames ->
            val splices = document.remoteEdit("hello brave world")
            controller.onRemoteChange(document.text, splices, "bob", listOf(AgentReveal("agent-1", "i1", listOf(6 until 12))))

            assertEquals("hello brave world", controller.text)
            assertEquals(listOf(6 to 12), controller.editorState.rangeStyles.map { it.start to it.end })
            // the agent's cursor is at the head of what is shown
            assertEquals(listOf(RemoteSelection(6, 6)), controller.peers.value.single().selections)

            // 60 characters a second: one in two frames
            frames.advance(2 * RevealFrames.FRAME_MS)
            assertEquals(listOf(7 to 12), controller.editorState.rangeStyles.map { it.start to it.end })
            assertEquals(listOf(RemoteSelection(7, 7)), controller.peers.value.single().selections)

            controller.select(17, 17)
            controller.editorState.replaceSelection("!")
            assertEquals(emptyList(), controller.editorState.rangeStyles)
            frames.advance(RevealFrames.FRAME_MS)
            // back at the focus of the agent
            assertEquals(listOf(RemoteSelection(17, 17)), controller.peers.value.single().selections)
        }
    }

    @Test
    fun `between its chunks an agent without a focus keeps its cursor at the end of what it wrote`() {
        val document = TestDocument("hello world")
        val controller = controller()
        controller.bind(document)
        controller.revealAllowed = true
        controller.onPeersChanged(listOf(RemotePeer("agent-1", "bob", null, null, emptyList())))

        RevealFrames(controller).use { frames ->
            val splices = document.remoteEdit("hello brave world")
            controller.onRemoteChange(document.text, splices, "bob", listOf(AgentReveal("agent-1", "i1", listOf(6 until 12))))
            frames.advance(1000)

            assertEquals(emptyList(), controller.editorState.rangeStyles)
            assertEquals(listOf(RemoteSelection(12, 12)), controller.peers.value.single().selections)
        }
    }

    @Test
    fun `without animations the text of an agent shows at once`() {
        val document = TestDocument("hello world")
        val controller = controller()
        controller.bind(document)

        val splices = document.remoteEdit("hello brave world")
        controller.onRemoteChange(document.text, splices, "bob", listOf(AgentReveal("agent-1", "i1", listOf(6 until 12))))

        assertEquals("hello brave world", controller.text)
        assertEquals(emptyList(), controller.editorState.rangeStyles)
    }

    @Test
    fun `a long change of an agent shows at once`() {
        val document = TestDocument("hello world")
        val controller = controller()
        controller.bind(document)
        controller.revealAllowed = true
        val long = "x".repeat(MAX_REVEAL_LENGTH + 1)

        val splices = document.remoteEdit("hello $long world")
        controller.onRemoteChange(document.text, splices, "bob", listOf(AgentReveal("agent-1", "i1", listOf(6 until 6 + long.length))))

        assertEquals("hello $long world", controller.text)
        assertEquals(emptyList(), controller.editorState.rangeStyles)
    }

    @Test
    fun `turning the reveal off shows the rest at once`() {
        val document = TestDocument("hello world")
        val controller = controller()
        controller.bind(document)
        controller.revealAllowed = true

        val splices = document.remoteEdit("hello brave world")
        controller.onRemoteChange(document.text, splices, "bob", listOf(AgentReveal("agent-1", "i1", listOf(6 until 12))))
        controller.revealAllowed = false

        assertEquals(emptyList(), controller.editorState.rangeStyles)
    }
}
