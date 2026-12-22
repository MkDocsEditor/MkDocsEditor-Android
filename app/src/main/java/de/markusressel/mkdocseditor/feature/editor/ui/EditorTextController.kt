package de.markusressel.mkdocseditor.feature.editor.ui

import de.markusressel.mkdocseditor.feature.editor.domain.PageInsertion
import de.markusressel.mkdocseditor.feature.editor.domain.AuthorRuns
import de.markusressel.mkdocseditor.feature.editor.domain.toAuthorRuns
import de.markusressel.mkdocsrestclient.reference.AuthorshipModel
import androidx.compose.runtime.State
import de.markusressel.mkdocsrestclient.sync.automerge.RemoteSelection
import de.markusressel.mkdocsrestclient.sync.automerge.AgentReveal
import de.markusressel.mkdocseditor.feature.editor.domain.splitAgentText
import androidx.compose.runtime.mutableStateOf
import de.markusressel.kodeeditor.library.compose.layout.KodeEditorLayout
import de.markusressel.kodeeditor.library.compose.reveal.KodeEditorReveal
import androidx.compose.ui.text.TextRange
import de.markusressel.kodeeditor.library.compose.state.KodeEditorListener
import de.markusressel.kodeeditor.library.compose.state.KodeEditorState
import de.markusressel.mkdocseditor.feature.editor.domain.FormatAction
import de.markusressel.mkdocseditor.feature.editor.domain.FormatEdit
import de.markusressel.mkdocseditor.feature.editor.domain.MarkdownFormatting
import de.markusressel.mkdocseditor.feature.editor.domain.MarkdownTables
import de.markusressel.mkdocseditor.feature.editor.domain.ReferenceLinks
import de.markusressel.mkdocsrestclient.sync.automerge.DocumentVersion
import de.markusressel.mkdocsrestclient.sync.automerge.EditableTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.RemotePeer
import de.markusressel.mkdocsrestclient.sync.automerge.RemoteGhost
import de.markusressel.mkdocsrestclient.sync.automerge.RemotePosition
import de.markusressel.mkdocsrestclient.sync.automerge.withLineFeeds
import de.markusressel.mkdocsrestclient.sync.text.TextDiff
import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import timber.log.Timber
import de.markusressel.kodeeditor.library.compose.state.TextSplice as EditorSplice

/**
 * The text of the editor: connects the [KodeEditorState] to the open document, and applies the
 * edits of the formatting actions and pickers.
 *
 * The state takes every change synchronously, so the editor and the document show the same text
 * at the end of each call: an edit of the user goes into the document within the call that made
 * it, and a change of the document goes into the editor within the call that reports it. All
 * calls must come from the main thread.
 *
 * @param editModeActive whether the user may edit right now
 * @param onPeersChanged the other users changed
 * @param onSelectionChanged the user moved the selection
 * @param onEdited an edit that does not come from the user typing in the editor was applied
 * @param onLocalEdit the user changed the text, by typing or with an action
 * @param onEditRefused an edit of the user or of an action went away again, because no document took it
 * @param onDocumentChanged the text changed in any way
 * @param formatTables whether a table is formatted when the cursor leaves it (setting "Format tables")
 * @param post runs a block later on the main thread, for an edit that follows an edit of the user
 */
internal class EditorTextController(
    private val editModeActive: () -> Boolean,
    private val onPeersChanged: () -> Unit = {},
    private val onSelectionChanged: (TextRange) -> Unit = {},
    private val onEdited: () -> Unit = {},
    private val onLocalEdit: () -> Unit = {},
    private val onEditRefused: () -> Unit = {},
    private val onDocumentChanged: () -> Unit = {},
    private val formatTables: () -> Boolean = { false },
    private val post: (() -> Unit) -> Unit = { it() },
) {
    /** what the editor shows */
    val editorState = KodeEditorState()

    private var document: EditableTextDocument = NoDocument

    /** counts what [onEditRefused] reports */
    private var refusedEdits = 0

    /**
     * The text of the current version of the document, which is the text of the editor before
     * the edit it reports. Reading it from the document takes too long for each key press.
     */
    private var documentText = ""

    /** an edit of an action, which does not depend on [editModeActive] */
    private var applyingAction = false

    /** the change at hand comes from the document, so the user did not move the selection */
    private var applyingDocument = false

    private var reportedSelection = editorState.selection

    /** the local edits of the change at hand, [reportedSelection] still refers to the text before them */
    private val pendingSplices = mutableListOf<EditorSplice>()

    /** the peers as the document reports them, see [peers] */
    private var reportedPeers = emptyList<RemotePeer>()

    private val _peers = mutableStateOf(emptyList<RemotePeer>())

    private val _agentReveals = mutableStateOf(emptyMap<String, KodeEditorReveal>())

    /**
     * The text of each agent that is typed out, by client id. The editor runs them with [KodeEditorReveal.keepRevealing]
     * while it is shown, and calls [onRevealsMoved] when they move.
     */
    val agentReveals: State<Map<String, KodeEditorReveal>> = _agentReveals

    /**
     * Whether live changes of agents may be typed out: the editor is shown and visible, the setting "Animate edits of
     * others" is on, and the system does not remove animations. Turned off, the rest shows at once.
     */
    var revealAllowed: Boolean = false
        set(value) {
            field = value
            if (!value) stopReveals()
        }

    /** the layout of the editor while it is shown, so the reveals show a folded part as a whole */
    var layout: KodeEditorLayout? = null
        set(value) {
            field = value
            agentReveals.value.values.forEach { it.layout = value }
        }

    /**
     * The other users, resolved against the text of the document. This is snapshot state and not
     * part of a flow: a flow would deliver it a frame after the text it belongs to.
     */
    val peers: State<List<RemotePeer>> = _peers

    private val _lastPositions = mutableStateOf(emptyMap<String, RemotePosition>())

    /** where accounts last were, by account. Like [peers] this is snapshot state. */
    val lastPositions: State<Map<String, RemotePosition>> = _lastPositions

    private val _ghosts = mutableStateOf(emptyList<RemoteGhost>())

    /** the cursors of users who have left, for a while. Like [peers] this is snapshot state. */
    val ghosts: State<List<RemoteGhost>> = _ghosts

    private val _presenceKnown = mutableStateOf(false)

    /** whether [peers] and [ghosts] say who is here. They are empty while disconnected, which says nothing about that. */
    val presenceKnown: State<Boolean> = _presenceKnown

    private val _authorRuns = mutableStateOf(AuthorRuns())

    /**
     * Who wrote what, moved within the call of each edit like [peers]. The user's own edits and those of a known remote
     * author get their author at once, the backend's answer replaces everything with the exact attribution.
     */
    val authorRuns: State<AuthorRuns> = _authorRuns

    private val _authorColors = mutableStateOf(emptyMap<String, String?>())

    /**
     * The colors of the users seen so far, by username. They stay when a user leaves. This is snapshot state, because a
     * color can arrive after the runs that use it, and those have to be drawn again then.
     */
    val authorColors: Map<String, String?>
        get() = _authorColors.value

    /** the text of the document */
    val text: String
        get() = editorState.text

    /** the selection in [text] */
    val selection: TextRange
        get() = editorState.selection

    /** the selected text, which the pickers use as link text */
    val selectedText: String
        get() {
            val selection = selection
            return text.substring(selection.min, selection.max)
        }

    init {
        editorState.addListener(object : KodeEditorListener {
            override fun onLocalEdit(splice: EditorSplice) {
                pendingSplices += splice
                applyToDocument(splice)
            }

            override fun onStateChanged() {
                val selection = editorState.selection
                val splices = pendingSplices.toList()
                pendingSplices.clear()
                if (selection == reportedSelection) return
                // the cursor before the edits, in the text after them
                val left = splices.fold(reportedSelection.end) { position, splice -> moved(position, splice) }
                reportedSelection = selection
                // a cursor in the text that is typed out shows it at once, the reveal does that itself
                if (!applyingDocument) {
                    onSelectionChanged(selection)
                    formatTableLeft(left, selection)
                }
            }
        })
    }

    /** Connects the editor to another document */
    fun bind(document: EditableTextDocument) {
        this.document = document
        stopReveals()
        _agentReveals.value = emptyMap()
        // a fade of the old document would show on the text of the new one
        editorState.finishAppearing()
        showInEditor { editorState.setText(document.text.orEmpty(), TextRange.Zero) }
        onPeersChanged(emptyList())
        onGhostsChanged(emptyList())
        onPresenceKnownChanged(false)
        forgetAuthors()
    }

    /** Disconnects the editor from its document, but keeps its text. It takes no edits until [goOnWith]. */
    fun detach() {
        document = NoDocument
        stopReveals()
        editorState.finishAppearing()
        onPeersChanged(emptyList())
        onGhostsChanged(emptyList())
        onPresenceKnownChanged(false)
    }

    /**
     * Connects the editor to a document of the page it shows already, after [detach]. The page can have changed since: only
     * what differs changes, so the selection and what the editor is scrolled to stay.
     */
    fun goOnWith(document: EditableTextDocument) {
        this.document = document
        val newText = document.text.orEmpty()
        val splices = TextDiff.diff(text, newText)
        if (splices.isNotEmpty()) onRemoteChange(newText, splices, appear = false)
    }

    /** Disconnects the editor from its document */
    fun unbind() = bind(NoDocument)

    /** Shows a text that does not come from the document, as long as there is no local copy */
    fun showDetachedText(text: String) {
        if (document.text != null) return
        showInEditor { editorState.setText(text) }
        forgetAuthors()
    }

    /** The whole text of the document changed */
    fun onTextReplaced() {
        stopReveals()
        showInEditor { editorState.setText(document.text ?: documentText) }
        forgetAuthors()
    }

    /** Runs of another state of the text can't be moved, so they only come back from the backend */
    private fun forgetAuthors() {
        _authorRuns.value = AuthorRuns()
        onDocumentChanged()
    }

    /**
     * @param model the answer of the backend
     * @return false if it describes another state than the current one, or does not fit the text
     */
    fun showAuthors(model: AuthorshipModel): Boolean {
        if (document.version?.hasHeads(model.heads) != true) return false
        _authorRuns.value = model.toAuthorRuns(documentText) ?: return false
        return true
    }

    private fun moveAuthors(start: Int, removed: Int, inserted: Int, author: String?) {
        _authorRuns.value = _authorRuns.value.applied(start, removed, inserted, author)
        onDocumentChanged()
    }

    /**
     * Another user changed the document. The inserted text fades in, if the editor animates that; typing of the user
     * never ends such a fade, many people can write at the same time.
     *
     * @param text the text of the document after the change
     * @param splices the change, each one refers to the text after the one before it
     * @param author who made all of [splices], null if not known
     * @param agentReveals live changes of agents among [splices], whose text is typed out if [revealAllowed]
     * @param appear whether the inserted text fades in
     */
    fun onRemoteChange(text: String, splices: List<TextSplice>, author: String? = null, agentReveals: List<AgentReveal> = emptyList(), appear: Boolean = true) {
        // a long change shows at once, after what the agent still types out
        val typedOut = agentReveals.filter { reveal ->
            val length = reveal.ranges.sumOf { it.last + 1 - it.first }
            (revealAllowed && length in 1..MAX_REVEAL_LENGTH).also { if (!it) _agentReveals.value[reveal.clientId]?.stop() }
        }
        val split = splitAgentText(text, splices, typedOut.groupBy({ it.clientId }, { it.ranges }).mapValues { it.value.flatten() })
        var fits = true
        showInEditor {
            editorState.applyRemote(
                split.splices.map { EditorSplice(it.index, it.deleteCount, it.insert) },
                appear = appear,
                appearTag = author.orEmpty(),
            )
            // in the same call, so the text of an agent never shows for a frame before it is hidden
            split.chunks.forEach { revealOf(it.clientId).insert(it.position, it.text) }
            // an edit on a wrong base text would change the wrong characters of the document
            if (editorState.text != text) {
                Timber.e("The editor differs from the document after a remote change")
                stopReveals()
                editorState.setText(text)
                fits = false
            }
        }
        if (split.chunks.isNotEmpty()) publishPeers()
        if (!fits) return forgetAuthors()
        splices.forEach { moveAuthors(it.index, it.deleteCount, it.insert.length, author) }
    }

    private fun revealOf(clientId: String): KodeEditorReveal = _agentReveals.value[clientId]
        ?: KodeEditorReveal(editorState, tag = "agent:$clientId").also {
            it.layout = layout
            _agentReveals.value += clientId to it
        }

    /** shows all text of agents that is still hidden */
    private fun stopReveals() = agentReveals.value.values.forEach { it.stop() }

    /** the reveals moved on, so the cursors of the agents move with them */
    fun onRevealsMoved() = publishPeers()

    fun onAuthorColorsChanged(colors: Map<String, String?>) {
        _authorColors.value = authorColors + colors
    }

    fun onLastPositionsChanged(positions: Map<String, RemotePosition>) {
        _lastPositions.value = positions
    }

    fun onGhostsChanged(ghosts: List<RemoteGhost>) {
        _ghosts.value = ghosts
        onPeersChanged()
    }

    fun removeGhost(instanceId: String) = onGhostsChanged(ghosts.value.filterNot { it.instanceId == instanceId })

    fun onPresenceKnownChanged(known: Boolean) {
        _presenceKnown.value = known
    }

    fun onPeersChanged(peers: List<RemotePeer>) {
        reportedPeers = peers
        // the reveals of agents that left, once they showed everything
        val reveals = agentReveals.value
        val gone = reveals.filter { (clientId, reveal) -> !reveal.isRevealing && peers.none { it.clientId == clientId } }
        if (gone.isNotEmpty()) _agentReveals.value = reveals - gone.keys
        _authorColors.value = authorColors + peers.associate { it.username to it.color }
        publishPeers()
    }

    /**
     * An agent that types out its text has its cursor at the head of what is shown, and no viewport to jump to. Between
     * its chunks the cursor is at its focus, or at the end of what it wrote when it has none, so it does not go away
     * with each pause (docs/collaboration.md of KodeEditor).
     */
    private fun publishPeers() {
        val reveals = agentReveals.value
        _peers.value = if (reveals.isEmpty()) reportedPeers else reportedPeers.map { peer ->
            val reveal = reveals[peer.clientId] ?: return@map peer
            val at = reveal.head ?: reveal.end?.takeIf { peer.selections.isEmpty() } ?: return@map peer
            peer.copy(selections = listOf(RemoteSelection(at, at)), viewport = null)
        }
        onPeersChanged()
    }

    fun select(start: Int, end: Int) {
        val length = text.length
        editorState.setSelection(TextRange(start.coerceIn(0, length), end.coerceIn(0, length)))
    }

    fun applyFormat(action: FormatAction) {
        val selection = selection
        apply(MarkdownFormatting.apply(action, text, selection.start, selection.end))
    }

    /** replaces the selection with Markdown from a picker */
    fun insertAtSelection(markdown: String) {
        val selection = selection
        apply(MarkdownFormatting.replaceSelection(text, selection.start, selection.end, markdown))
    }

    /** inserts Markdown after the selection, which stays part of the text */
    fun insertAfterSelection(markdown: String) {
        val end = selection.max
        apply(MarkdownFormatting.replaceSelection(text, end, end, markdown))
    }

    /** inserts several snippets after the selection */
    fun insertSnippets(snippets: List<String>) {
        apply(MarkdownFormatting.insertSnippets(text, selection.max, snippets))
    }

    /** appends snippets at the end of the text, each as a paragraph of its own; the cursor stays where it is */
    fun appendParagraphs(snippets: List<String>) {
        val selection = selection
        apply(MarkdownFormatting.appendParagraphs(text, selection.start, selection.end, snippets))
    }

    /** replaces a range of [text] */
    fun replace(start: Int, end: Int, replacement: String) {
        apply(MarkdownFormatting.replaceSelection(text, start, end, replacement))
    }

    /** Formats the table the cursor is in, for example before the edit mode ends */
    fun formatTableAtCursor() {
        if (!formatTables()) return
        val table = MarkdownTables.tableAt(text, selection.end) ?: return
        formatTable(table)
    }

    /**
     * Formats the table at [from] when the cursor moved out of it. Formatting while the cursor is inside would move it
     * under the fingers of the user.
     */
    private fun formatTableLeft(left: Int, to: TextRange) {
        if (!formatTables() || !editModeActive()) return
        val text = text
        val from = left.coerceAtMost(text.length)
        // still on the same line, which is the common case of typing
        if (text.indexOf('\n', minOf(from, to.end)).let { it < 0 || it >= maxOf(from, to.end) }) return
        val table = MarkdownTables.tableAt(text, from) ?: return
        if (to.start in table || to.end in table || othersIn(table)) return
        // not within the edit that moved the cursor
        post {
            if (this.text == text && selection.start !in table && selection.end !in table && !othersIn(table)) formatTable(table)
        }
    }

    /**
     * Whether another user has a cursor in [table]. Both would format it when they leave it at about the same time, and
     * the document would keep both edits, with the padding or the table twice. MkDocsEditor-Web does the same check.
     */
    private fun othersIn(table: MarkdownTables.TableRange) = reportedPeers.any { peer ->
        peer.selections.any { it.start <= table.end && it.end >= table.start }
    }

    /**
     * Like the other actions this restarts the keyboard. It runs after the cursor left the table, where no key repeat
     * or composition goes on in the table any more.
     */
    private fun formatTable(table: MarkdownTables.TableRange) {
        if (document.version == null) return
        val formatted = MarkdownTables.format(text, table) ?: return
        if (formatted != text.substring(table.start, table.end)) replaceKeepingSelection(table.start, table.end, formatted)
    }

    /**
     * Makes a reference link out of a URL the user pasted over selected text, so that tables stay narrow. It is a second
     * edit after the paste, which KodeEditor does in one step.
     *
     * @param before the text before the paste
     */
    private fun linkPastedUrl(before: String, splice: EditorSplice) {
        val replaced = before.substring(splice.start, splice.start + splice.removedLength)
        if (!ReferenceLinks.isLinkPaste(before, splice.start, replaced, splice.inserted)) return
        val pasted = text
        post {
            if (text != pasted) return@post
            val start = splice.start
            val end = start + splice.inserted.length
            val label = replaced.trim()
            val reference = ReferenceLinks.create(pasted, start, end, label, splice.inserted.trim())
            reference.definition?.let { replaceKeepingSelection(reference.definitionAt, reference.definitionAt, it) }
            val link = replaced.takeWhile { it.isWhitespace() } + reference.link + replaced.takeLastWhile { it.isWhitespace() }
            replace(start, end, link)
        }
    }

    /**
     * Changes the text to [newText] as one edit of the part that differs, so the rest of the text and the cursors in it
     * stay as they are. The selection stays where it is in the text around the change.
     */
    fun changeTo(newText: String) {
        val before = text
        var start = 0
        while (start < before.length && start < newText.length && before[start] == newText[start]) start++
        // never between the two halves of a character
        if (start > 0 && before[start - 1].isHighSurrogate()) start--
        var same = 0
        while (same < before.length - start && same < newText.length - start &&
            before[before.length - 1 - same] == newText[newText.length - 1 - same]
        ) same++
        if (same > 0 && before[before.length - same].isLowSurrogate()) same--
        val end = before.length - same
        val inserted = newText.substring(start, newText.length - same)
        if (start == end && inserted.isEmpty()) return
        replaceKeepingSelection(start, end, inserted)
    }

    /** the cursor or the selection, for links that come later, see [PageInsertion] */
    fun place(): PageInsertion.Place {
        val selection = selection
        return PageInsertion.Place(text, selection.min, selection.max)
    }

    /** Puts [insertion] into the text, the selection stays where it is. @return whether the document took it */
    fun insert(insertion: PageInsertion): Boolean {
        if (document.version == null) return false
        return isTaken { changeTo(insertion.insertInto(text)) }
    }

    /** @return whether the document took what [edit] changes */
    fun isTaken(edit: () -> Unit): Boolean {
        val before = refusedEdits
        edit()
        return refusedEdits == before
    }

    /** replaces a range of [text], the selection stays where it is in the text around it */
    private fun replaceKeepingSelection(start: Int, end: Int, inserted: String) {
        fun moved(position: Int) = when {
            position <= start -> position
            position >= end -> position + inserted.length - (end - start)
            else -> start + inserted.length
        }
        val selection = selection
        apply(FormatEdit(text.replaceRange(start, end, inserted), moved(selection.start), moved(selection.end)))
    }

    private fun apply(edit: FormatEdit) {
        applyingAction = true
        try {
            editorState.edit(edit.text, TextRange(edit.selectionStart, edit.selectionEnd))
        } finally {
            applyingAction = false
        }
        onEdited()
    }

    /** An edit the document refuses goes away again, so the user does not edit a text nobody keeps. */
    private fun applyToDocument(splice: EditorSplice) {
        val version = document.version.takeIf { applyingAction || editModeActive() }
        val applied = version != null && applyToDocument(version, splice)
        if (applied && '\r' in splice.inserted) {
            // the document has none, see DocumentSyncSession.applyLocalEdit
            val cursor = splice.start + splice.inserted.withLineFeeds().length
            showInEditor { editorState.setText(document.text.orEmpty(), TextRange(cursor)) }
            forgetAuthors()
            onLocalEdit()
        } else if (applied) {
            val before = documentText
            documentText = editorState.text
            moveAuthors(splice.start, splice.removedLength, splice.inserted.length, document.localAuthor)
            onLocalEdit()
            if (splice.removedLength > 0 && !applyingAction) linkPastedUrl(before, splice)
        } else {
            onTextReplaced()
            refusedEdits++
            onEditRefused()
        }
    }

    private fun applyToDocument(version: DocumentVersion, splice: EditorSplice): Boolean {
        val splices = listOf(TextSplice(splice.start, splice.removedLength, splice.inserted))
        return try {
            document.applyLocalEdit(version, documentText, splices) != null
        } catch (e: RuntimeException) {
            Timber.e(e, "Could not apply an edit to the document")
            false
        }
    }

    private inline fun showInEditor(change: () -> Unit) {
        // the text is set anew, so the selection refers to the new text
        pendingSplices.clear()
        applyingDocument = true
        try {
            change()
        } finally {
            applyingDocument = false
        }
        reportedSelection = editorState.selection
        documentText = editorState.text
    }
}

/** where [position] in the text before [splice] is in the text after it */
private fun moved(position: Int, splice: EditorSplice): Int = when {
    position <= splice.start -> position
    position >= splice.start + splice.removedLength -> position + splice.inserted.length - splice.removedLength
    else -> splice.start
}

/** a longer change of an agent shows at once */
internal const val MAX_REVEAL_LENGTH = 2048

/** There is no document open */
private object NoDocument : EditableTextDocument {
    override val text: String? = null
    override val version: DocumentVersion? = null
    override fun applyLocalEdit(base: DocumentVersion, baseText: String, splices: List<TextSplice>) = null
}
