package de.markusressel.mkdocsrestclient.sync.automerge

import de.markusressel.mkdocsrestclient.sync.text.TextDiff
import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import de.markusressel.mkdocsrestclient.sync.text.applySplices
import de.markusressel.mkdocsrestclient.sync.text.isAscendingIn
import org.automerge.AmValue
import org.automerge.ChangeHash
import org.automerge.Cursor
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import org.automerge.Patch
import org.automerge.PatchAction
import org.automerge.PatchLog
import org.automerge.SyncState
import org.automerge.Transaction
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import timber.log.Timber

/**
 * An Automerge document holding the text of one markdown file in the
 * [CONTENT_KEY] text object of its root map.
 *
 * All text positions in this API are UTF-16 indices (Kotlin [String] indices).
 * Automerge itself counts Unicode code points; this class converts between the two.
 *
 * The content object is never replaced, local changes are always applied as splices.
 * Not thread safe: use one instance from one thread at a time.
 *
 * Automerge keeps the document in native memory, which the garbage collector never frees: [close] does. A closed document
 * can't be used any more.
 */
class AutomergeTextDocument private constructor(
    val document: Document,
    private val contentId: ObjectId,
) : AutoCloseable {

    /**
     * The current text of the document
     */
    val text: String
        get() = document.text(contentId).orElse("")

    val heads: Array<ChangeHash>
        get() = document.heads

    /**
     * The heads as hex strings, for persisting them
     */
    val headsHex: List<String>
        get() = document.heads.map { it.toHex() }

    /** The current state of the document */
    val version: DocumentVersion
        get() = DocumentVersion(headsHex)

    /**
     * Applies an edit made on the text of an earlier state in one change. The change has that
     * state as its parent, so it is concurrent to everything that happened since, and Automerge
     * merges them the same way on all copies.
     *
     * @param splices the edit, relative to [baseText], the text of [base]
     * @return the state of the change: [baseText] with the edit
     * @throws IllegalArgumentException if this document has no state [base]
     */
    fun applySplicesAt(base: DocumentVersion, baseText: String, splices: List<TextSplice>): DocumentVersion {
        if (splices.isEmpty()) {
            return base
        }
        if (base == version) {
            applyLocalSplices(baseText, splices)
            return version
        }
        val heads = base.toHeads(baseText)
        val patchLog = PatchLog()
        try {
            val hash = document.startTransactionAt(patchLog, heads).use { tx ->
                spliceAll(tx, baseText, splices)
                tx.commit()
            }
            return DocumentVersion(listOf(hash.orElseThrow().bytes.toHex()))
        } finally {
            freeNative("a patch log", patchLog::free)
        }
    }

    /**
     * The heads of a state that should have this text. Heads of another copy (a new epoch) are
     * not always an error for Automerge, they can just give some other text.
     */
    private fun DocumentVersion.toHeads(expectedText: String): Array<ChangeHash> {
        val heads = headsHex.map { RestoredChangeHash(it.hexToBytes()) as ChangeHash }.toTypedArray()
        val text = try {
            document.text(contentId, heads).orElse(null)
        } catch (e: RuntimeException) {
            if (e.isAutomergePanic()) throw e
            null
        }
        require(text == expectedText) { "Unknown document state $this" }
        return heads
    }

    /**
     * The text of the document at the given heads (hex)
     */
    fun textAt(headsHex: List<String>): String {
        val heads = headsHex.map { RestoredChangeHash(it.hexToBytes()) as ChangeHash }.toTypedArray()
        return document.text(contentId, heads).orElse("")
    }

    val actorId: ByteArray
        get() = document.actorId

    /**
     * Applies a new editor text to the document as minimal splices in one change.
     *
     * @return the splices that were applied (relative to the previous text)
     */
    fun applyLocalText(newText: String): List<TextSplice> {
        val oldText = text
        val splices = TextDiff.diff(oldText, newText)
        applyLocalSplices(oldText, splices)
        return splices
    }

    /**
     * Applies the given splices (relative to the current text) in one change.
     */
    fun applyLocalSplices(splices: List<TextSplice>) {
        applyLocalSplices(text, splices)
    }

    private fun applyLocalSplices(oldText: String, splices: List<TextSplice>) {
        if (splices.isEmpty()) {
            return
        }
        document.startTransaction().use { tx ->
            spliceAll(tx, oldText, splices)
            tx.commit()
        }
    }

    private fun spliceAll(tx: Transaction, oldText: String, splices: List<TextSplice>) {
        if (splices.isAscendingIn(oldText.length)) {
            // counts the code points as it goes: copying the text for each of thousands of splices takes seconds
            var oldPosition = 0
            var oldCodePoints = 0
            var delta = 0
            var codePointDelta = 0
            splices.forEach { splice ->
                val oldIndex = splice.index - delta
                oldCodePoints += oldText.codePointCount(oldPosition, oldIndex)
                val deleteCount = oldText.codePointCount(oldIndex, oldIndex + splice.deleteCount)
                tx.spliceText(contentId, (oldCodePoints + codePointDelta).toLong(), deleteCount.toLong(), splice.insert)
                oldCodePoints += deleteCount
                oldPosition = oldIndex + splice.deleteCount
                codePointDelta += splice.insert.codePointCount(0, splice.insert.length) - deleteCount
                delta += splice.insert.length - splice.deleteCount
            }
            return
        }
        var current = oldText
        splices.forEach { splice ->
            val start = current.codePointCount(0, splice.index)
            val deleteCount = current.codePointCount(splice.index, splice.index + splice.deleteCount)
            tx.spliceText(contentId, start.toLong(), deleteCount.toLong(), splice.insert)
            current = splice.applyTo(current)
        }
    }

    /**
     * Receives a sync message from a peer.
     *
     * @return the resulting changes of the text, as splices relative to the text before
     */
    fun receiveSyncMessage(syncState: SyncState, message: ByteArray): List<TextSplice> {
        return trackTextChanges { patchLog ->
            document.receiveSyncMessage(syncState, patchLog, message)
        }
    }

    /**
     * Generates the next sync message for a peer, or null if there is nothing to send.
     */
    fun generateSyncMessage(syncState: SyncState): ByteArray? {
        return document.generateSyncMessage(syncState).orElse(null)
    }

    /**
     * Merges all changes of another copy of this document.
     *
     * @return the resulting changes of the text, as splices relative to the text before
     */
    fun merge(other: AutomergeTextDocument): List<TextSplice> {
        return trackTextChanges { patchLog ->
            document.merge(other.document, patchLog)
        }
    }

    /**
     * Creates an Automerge cursor for a UTF-16 position in the current text.
     * The cursor keeps pointing at the same character across concurrent edits.
     */
    fun makeCursor(index: Int): String {
        val current = text
        var clamped = index.coerceIn(0, current.length)
        // a position between the two halves of a surrogate pair means that character: counted from there, its first
        // half would be a code point of its own, and one behind the last character is out of bounds for Automerge
        if (clamped in 1 until current.length && current[clamped].isLowSurrogate() && current[clamped - 1].isHighSurrogate()) {
            clamped--
        }
        if (clamped == current.length) {
            // automerge-java cannot create a cursor behind the last character
            return if (clamped == 0) CURSOR_START else CURSOR_END
        }
        val codePointIndex = current.codePointCount(0, clamped)
        return document.makeCursor(contentId, codePointIndex.toLong()).toString()
    }

    /**
     * @return the actors (hex) who wrote the characters of [part], wherever the text has it. automerge-java has no call for
     * that, but a cursor names the operation that inserted the character: `<counter>@<actor>`.
     * @param current the [text], for a caller that has it already: reading it takes long for a large page
     */
    fun writersOf(part: String, current: String = text): Set<String> {
        if (part.isEmpty()) return emptySet()
        val writers = mutableSetOf<String>()
        val length = part.codePointCount(0, part.length)
        var at = current.indexOf(part)
        var counted = 0
        var codePoints = 0
        while (at >= 0) {
            codePoints += current.codePointCount(counted, at)
            counted = at
            repeat(length) { writers += document.makeCursor(contentId, (codePoints + it).toLong()).toString().substringAfter('@') }
            at = current.indexOf(part, at + part.length)
        }
        return writers
    }

    /**
     * Resolves an Automerge cursor to a UTF-16 position in the current text.
     *
     * @return the position, or null if the cursor cannot be resolved (yet)
     */
    fun lookupCursor(cursor: String): Int? {
        when (cursor) {
            CURSOR_START -> return 0
            CURSOR_END -> return text.length
        }
        return try {
            val codePointIndex = document.lookupCursorIndex(contentId, Cursor.fromString(cursor)).toInt()
            val current = text
            current.offsetByCodePoints(0, codePointIndex.coerceIn(0, current.codePointCount(0, current.length)))
        } catch (e: Exception) {
            if (e.isAutomergePanic()) throw e
            null
        }
    }

    /** heads (hex) this document is known to have, they never go away */
    private val knownHeads = HashSet<String>()

    /**
     * Whether this document has every change of the heads (hex). automerge-java has no call for it, and a fork at the
     * heads panics in its native code for some histories (automerge 0.8.0, MissingOps), which breaks the document. So
     * each head is checked on its own: at an unknown one the content is missing, it is in every change after the first.
     */
    fun hasHeads(headsHex: List<String>): Boolean {
        if (knownHeads.containsAll(headsHex)) return true
        val known = headsHex.all { hex ->
            try {
                document.get(ObjectId.ROOT, CONTENT_KEY, arrayOf<ChangeHash>(RestoredChangeHash(hex.hexToBytes()))).isPresent
            } catch (e: RuntimeException) {
                if (e.isAutomergePanic()) throw e
                false
            }
        }
        if (known) knownHeads.addAll(headsHex)
        return known
    }

    /**
     * Where a position of an earlier state of the text is now: before the same character, also when people edited since.
     * The state must be one this document has, see [hasHeads].
     *
     * @param headsHex the earlier state
     * @param index in Unicode code points of the text at [headsHex], as the server counts
     * @return a UTF-16 position in the current text
     */
    fun positionSince(headsHex: List<String>, index: Int): Int {
        val heads = headsHex.map { RestoredChangeHash(it.hexToBytes()) as ChangeHash }.toTypedArray()
        val length = document.length(contentId, heads).toInt()
        if (length == 0) return 0
        val clamped = index.coerceIn(0, length)
        val codePoint = try {
            // there is no cursor behind the last character: the one of the last character, and behind it
            if (clamped == length) {
                document.lookupCursorIndex(contentId, document.makeCursor(contentId, (length - 1).toLong(), heads)).toInt() + 1
            } else {
                document.lookupCursorIndex(contentId, document.makeCursor(contentId, clamped.toLong(), heads)).toInt()
            }
        } catch (e: RuntimeException) {
            if (e.isAutomergePanic()) throw e
            return positionOfCodePoint(index)
        }
        return positionOfCodePoint(codePoint)
    }

    /**
     * What a change inserted, as ranges of the current text. The patches of a diff are sequential, so they are placed
     * in the text of the change first, then followed to the text of now like [positionSince].
     *
     * @param baseHex the heads before the change
     * @param changeHex the hash of the change
     * @return UTF-16 ranges, start included and end excluded, in the order of the text
     */
    fun insertedSince(baseHex: List<String>, changeHex: String): List<IntRange> {
        val base = baseHex.map { RestoredChangeHash(it.hexToBytes()) as ChangeHash }.toTypedArray()
        val change = arrayOf(RestoredChangeHash(changeHex.hexToBytes()) as ChangeHash)
        // code point ranges in the text at the change, as [start, end)
        val ranges = mutableListOf<IntArray>()
        document.diff(base, change).forEach { patch ->
            when (val action = patch.action) {
                is PatchAction.SpliceText -> {
                    val at = action.index.toInt()
                    val length = action.text.codePointCount(0, action.text.length)
                    ranges.forEach { range ->
                        if (range[0] >= at) range[0] += length
                        if (range[1] > at || (range[1] == at && range[0] > at)) range[1] += length
                    }
                    // next to an inserted range it is one range
                    val touching = ranges.firstOrNull { it[1] == at }
                    if (touching != null) touching[1] += length else ranges += intArrayOf(at, at + length)
                }

                is PatchAction.DeleteList -> {
                    val at = action.index.toInt()
                    val end = at + action.length.toInt()
                    fun moved(position: Int) = when {
                        position <= at -> position
                        position >= end -> position - (end - at)
                        else -> at
                    }
                    ranges.forEach { range ->
                        range[0] = moved(range[0])
                        range[1] = moved(range[1])
                    }
                    ranges.removeAll { it[0] >= it[1] }
                }

                else -> Unit
            }
        }
        val current = text
        return ranges.sortedBy { it[0] }.mapNotNull { (start, end) ->
            val from = positionSince(listOf(changeHex), start)
            // the cursor of the last inserted character, and behind it
            val last = positionSince(listOf(changeHex), end - 1)
            val to = if (last < current.length) last + Character.charCount(current.codePointAt(last)) else last
            if (to > from) from until to else null
        }
    }

    /**
     * @return the code point index of a UTF-16 position in [text], clamped to it. A position between the two halves of
     * a surrogate pair means that character.
     */
    fun codePointIndex(text: String, position: Int): Int {
        var clamped = position.coerceIn(0, text.length)
        if (clamped in 1 until text.length && text[clamped].isLowSurrogate() && text[clamped - 1].isHighSurrogate()) {
            clamped--
        }
        return text.codePointCount(0, clamped)
    }

    /** @return the UTF-16 position of a code point index in the current text, clamped to it */
    fun positionOfCodePoint(index: Int): Int {
        val current = text
        return current.offsetByCodePoints(0, index.coerceIn(0, current.codePointCount(0, current.length)))
    }

    fun save(): ByteArray = document.save()

    private var closed = false

    /** Frees the memory once, see [freeNative] */
    override fun close() {
        if (closed) return
        closed = true
        freeNative("a document", document::free)
    }

    /**
     * automerge-java tells neither the patches nor the changes apart by actor, so this reads the actor from the header
     * of each encoded change.
     *
     * @return the actor ids (hex) of the changes that came after [heads], null if they could not be read
     */
    fun actorsSince(heads: Array<ChangeHash>): Set<String>? = try {
        changeActors(document.encodeChangesSince(heads))
    } catch (e: RuntimeException) {
        if (e.isAutomergePanic()) throw e
        null
    } catch (e: DataFormatException) {
        null
    }

    /** @return the changes that came after [headsHex], which this document must have */
    internal fun changesSince(headsHex: List<String>): List<ChangeHeader> =
        changeHeaders(document.encodeChangesSince(headsHex.map { RestoredChangeHash(it.hexToBytes()) as ChangeHash }.toTypedArray()))

    /**
     * Runs an operation that changes the document and converts its patches to splices.
     */
    private fun trackTextChanges(operation: (PatchLog) -> Unit): List<TextSplice> {
        val before = text
        val patchLog = PatchLog()
        try {
            operation(patchLog)
            val splices = patchesToSplices(before, document.makePatches(patchLog))
            val after = text
            return if (before.applySplices(splices) == after) {
                splices
            } else {
                // should not happen, but never let the editor diverge from the document
                TextDiff.diff(before, after)
            }
        } finally {
            freeNative("a patch log", patchLog::free)
        }
    }

    private fun patchesToSplices(before: String, patches: List<Patch>): List<TextSplice> {
        var current = before
        val result = mutableListOf<TextSplice>()
        patches.filter { it.obj == contentId }.forEach { patch ->
            val splice = when (val action = patch.action) {
                is PatchAction.SpliceText -> {
                    val index = current.offsetByCodePoints(0, action.index.toInt())
                    TextSplice(index = index, deleteCount = 0, insert = action.text)
                }

                is PatchAction.DeleteList -> {
                    val start = current.offsetByCodePoints(0, action.index.toInt())
                    val end = current.offsetByCodePoints(start, action.length.toInt())
                    TextSplice(index = start, deleteCount = end - start, insert = "")
                }

                else -> null
            }
            if (splice != null) {
                result.add(splice)
                current = splice.applyTo(current)
            }
        }
        return result
    }

    /**
     * automerge-java's ChangeHash has no public constructor
     */
    private class RestoredChangeHash(bytes: ByteArray) : ChangeHash(bytes)

    companion object {
        const val CONTENT_KEY = "content"

        /**
         * Cursor strings for the start and the end of the text. Automerge cursors point
         * at characters, so there is no cursor behind the last character.
         */
        const val CURSOR_START = "start"
        const val CURSOR_END = "end"

        private fun ChangeHash.toHex(): String = bytes.toHex()

        /**
         * Loads a document from the output of [save].
         *
         * @param actorId the actor id to use for local changes, or null for a random one.
         * Never use the same actor id for two copies of a document that can change
         * concurrently.
         */
        fun load(bytes: ByteArray, actorId: ByteArray? = null): AutomergeTextDocument {
            val loaded = Document.load(bytes)
            val document = if (actorId != null) {
                loaded.fork(actorId).also { freeNative("a loaded document", loaded::free) }
            } else {
                loaded
            }
            return fromDocument(document)
        }

        /**
         * A new document with [text], for a page created on this device. This is the one case where a client creates the
         * root key [CONTENT_KEY]: the server adopts the whole history as a new lineage (docs/offline-resources.md
         * section 7 in the backend), so there is no second one to conflict with.
         *
         * @param actorId the actor of the copy, never shared with another copy
         */
        fun create(text: String, actorId: ByteArray): AutomergeTextDocument {
            val document = Document(actorId)
            document.startTransaction().use { tx ->
                val content = tx.set(ObjectId.ROOT, CONTENT_KEY, ObjectType.TEXT)
                if (text.isNotEmpty()) tx.spliceText(content, 0, 0, text)
                tx.commit()
            }
            return fromDocument(document)
        }

        /**
         * Wraps an existing document.
         *
         * @throws IllegalArgumentException if the document has no [CONTENT_KEY] text
         */
        fun fromDocument(document: Document): AutomergeTextDocument {
            val content = document.get(ObjectId.ROOT, CONTENT_KEY).orElse(null)
            require(content is AmValue.Text) { "Document has no \"$CONTENT_KEY\" text object" }
            return AutomergeTextDocument(document, content.id)
        }
    }
}

/**
 * Whether this is a panic of the native code of Automerge, which automerge-java turns into a RuntimeException. The
 * document is broken afterwards: every later call on it panics too. So one must never be caught and ignored.
 */
fun Throwable.isAutomergePanic(): Boolean = this is RuntimeException && message?.startsWith("Rust panic") == true

/**
 * Frees something that Automerge keeps in native memory. That fails for what a panic broke, and for a document with an open
 * transaction. Then the memory is lost, but whoever closes something can go on. A second try would end the process after a
 * panic: forget the reference before, so that nobody frees it again.
 */
internal fun freeNative(what: String, free: () -> Unit) {
    try {
        free()
    } catch (e: Exception) {
        Timber.e(e, "Could not free the native memory of $what")
    }
}

/**
 * Whether Automerge refused changes because the document has others of the same actor with the same numbers. The two sides
 * can never be merged.
 */
internal fun Throwable.isDuplicateSeq(): Boolean = this is RuntimeException && message?.contains("duplicate seq") == true

/**
 * Lower case hex representation of these bytes
 */
fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/**
 * Parses a hex string (as created by [toHex])
 */
fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "invalid hex string: $this" }
    return ByteArray(length / 2) { i -> substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}

/** The first bytes of each chunk of the Automerge binary format */
private val CHUNK_MAGIC = byteArrayOf(0x85.toByte(), 0x6f, 0x4a, 0x83.toByte())
private const val CHUNK_CHANGE = 1
private const val CHUNK_COMPRESSED_CHANGE = 2
private const val HASH_LENGTH = 32

/**
 * @param hash of the change (hex)
 * @param dependencies the hashes of the changes it builds on
 */
internal class ChangeHeader(val hash: String, val dependencies: List<String>, val actorId: String)

/** @return the actor of each change, see [changeHeaders] */
internal fun changeActors(bytes: ByteArray): Set<String> = changeHeaders(bytes).mapTo(mutableSetOf()) { it.actorId }

/**
 * Reads the start of each change from concatenated change chunks, see the Automerge binary format: magic bytes,
 * checksum, chunk type, length, and then the dependencies and the actor of the change. The hash is that of the uncompressed
 * chunk, from its type on.
 *
 * @throws IllegalArgumentException if the bytes are not such chunks
 */
internal fun changeHeaders(bytes: ByteArray): List<ChangeHeader> {
    val headers = mutableListOf<ChangeHeader>()
    val reader = ByteReader(bytes)
    while (!reader.atEnd) {
        require(CHUNK_MAGIC.all { it == reader.byte() }) { "not an Automerge chunk" }
        reader.skip(4) // checksum
        val type = reader.byte().toInt()
        val contents = reader.bytes(reader.uLeb().toInt())
        val change = when (type) {
            CHUNK_CHANGE -> contents
            CHUNK_COMPRESSED_CHANGE -> inflate(contents)
            else -> throw IllegalArgumentException("chunk type $type is no change")
        }
        val header = ByteReader(change)
        val dependencies = List(header.uLeb().toInt()) { header.bytes(HASH_LENGTH).toHex() }
        headers += ChangeHeader(hashOfChange(change), dependencies, actorId = header.bytes(header.uLeb().toInt()).toHex())
    }
    return headers
}

private fun hashOfChange(contents: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(CHUNK_CHANGE.toByte())
    var length = contents.size
    do {
        val more = length ushr 7 != 0
        digest.update((length and 0x7f or if (more) 0x80 else 0).toByte())
        length = length ushr 7
    } while (more)
    return digest.digest(contents).toHex()
}

/**
 * The newest state that two copies of one lineage share
 *
 * @param known heads (hex) both sides are thought to have
 * @param later the changes one side has after them
 * @return its heads, null when [other] lacks the known ones
 */
internal fun commonHeads(known: List<String>, later: List<ChangeHeader>, other: AutomergeTextDocument): List<String>? {
    if (known.isEmpty() || !other.hasHeads(known)) return null
    val common = later.filter { other.hasHeads(listOf(it.hash)) }
    // what a common change builds on is common too
    val followed = common.flatMapTo(mutableSetOf()) { it.dependencies }
    return (known + common.map { it.hash }).filter { it !in followed }
}

/** The first byte of an encoded sync state */
private const val SYNC_STATE_TYPE: Byte = 0x43

/**
 * The heads both sides of a sync share: those the peer reported, once this side has all of them. automerge-java has no
 * call for them, so they are read from the encoded sync state, which starts with them (Automerge's `sync::State::encode`:
 * the type byte, then the number of hashes and the hashes).
 *
 * @return the heads (hex), null if the encoded state could not be read
 */
internal fun sharedHeads(state: SyncState): List<String>? = parseSharedHeads(state.encode())

/** see [sharedHeads] */
internal fun parseSharedHeads(encodedState: ByteArray): List<String>? = try {
    val reader = ByteReader(encodedState)
    require(reader.byte() == SYNC_STATE_TYPE) { "not a sync state" }
    val count = reader.uLeb()
    // a broken count must not allocate more than the bytes can hold
    require(count in 0..(reader.remaining / HASH_LENGTH).toLong()) { "$count heads do not fit" }
    List(count.toInt()) { reader.bytes(HASH_LENGTH).toHex() }
} catch (e: IllegalArgumentException) {
    Timber.w(e, "Could not read the shared heads of a sync state")
    null
}

/** The first byte of a sync message: version 1, or version 2 that may carry compressed changes */
private val SYNC_MESSAGE_TYPES = setOf<Byte>(0x42, 0x43)

/**
 * The heads of the sender of a sync message. It starts with them (Automerge's `sync::Message::encode`: the type byte,
 * then the number of hashes and the hashes).
 *
 * @return the heads (hex), null if the message could not be read
 */
internal fun parseSyncMessageHeads(message: ByteArray): List<String>? = try {
    val reader = ByteReader(message)
    require(reader.byte() in SYNC_MESSAGE_TYPES) { "not a sync message" }
    val count = reader.uLeb()
    require(count in 0..(reader.remaining / HASH_LENGTH).toLong()) { "$count heads do not fit" }
    List(count.toInt()) { reader.bytes(HASH_LENGTH).toHex() }
} catch (e: IllegalArgumentException) {
    Timber.w(e, "Could not read the heads of a sync message")
    null
}

private fun inflate(bytes: ByteArray): ByteArray {
    val inflater = Inflater(true)
    try {
        inflater.setInput(bytes)
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (!inflater.finished()) {
            val count = inflater.inflate(buffer)
            require(count > 0 || inflater.finished()) { "truncated compressed change" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    } finally {
        inflater.end()
    }
}

private class ByteReader(private val bytes: ByteArray) {
    private var position = 0

    val atEnd: Boolean
        get() = position >= bytes.size

    val remaining: Int
        get() = bytes.size - position

    fun byte(): Byte {
        require(position < bytes.size) { "unexpected end" }
        return bytes[position++]
    }

    fun skip(count: Int) {
        require(count >= 0 && position + count <= bytes.size) { "unexpected end" }
        position += count
    }

    fun bytes(count: Int): ByteArray {
        val start = position
        skip(count)
        return bytes.copyOfRange(start, position)
    }

    fun uLeb(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val byte = byte().toInt()
            result = result or ((byte and 0x7f).toLong() shl shift)
            if (byte and 0x80 == 0) return result
            shift += 7
            require(shift < 64) { "LEB128 too long" }
        }
    }
}
