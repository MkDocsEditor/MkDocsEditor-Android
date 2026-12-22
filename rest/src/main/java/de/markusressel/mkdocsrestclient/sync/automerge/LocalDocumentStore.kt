package de.markusressel.mkdocsrestclient.sync.automerge

import com.squareup.moshi.JsonClass
import de.markusressel.mkdocsrestclient.moshi
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber

/**
 * The local copy of a document, persisted so that offline edits survive app restarts.
 */
class StoredDocument(
    /** Automerge save() of the document */
    val documentState: ByteArray,
    /** actor id (32 hex chars) used for local changes of this copy */
    val actorId: String,
    /** epoch of the server document lineage this copy belongs to */
    val epoch: String,
    /** heads (hex) the server is known to have, see the sync protocol */
    val serverHeads: List<String>,
    /** heads (hex) of [documentState], so reading them needs no parsing. Null in old copies. */
    val heads: List<String>? = null,
    /** the server this copy syncs with, null in old copies that were not written since */
    val origin: String? = null,
    /**
     * [serverHeads] can't be the base of a rebase: the heads the server adopted for a page created on this device are not
     * in the copy (docs/offline-resources.md section 7 of the backend, "After the answer"). The next connection rebases
     * onto the text of the server, so the result is exactly the local text.
     */
    val serverHeadsUnusable: Boolean = false,
    /**
     * When the user made the newest edit of this copy that the server is not known to have, in milliseconds since the
     * epoch. Changes of others and a rebase don't count. Null when there is none, or when an older version of the app made
     * it.
     */
    val lastEditAt: Long? = null,
    /**
     * Who made the changes of this copy before [actorId], oldest first: each session with edits is another actor. What the text
     * links to registers with all of them, as the server corrects only the links of the actors it is told.
     */
    val formerActors: List<String> = emptyList(),
) {
    /** a page created on this device that the server did not register yet, see [PlaceholderEpoch] */
    val isUnregistered: Boolean get() = PlaceholderEpoch.isPlaceholder(epoch)

    /** @return true if both servers are known and differ; an old copy without an origin counts as this server's */
    fun isFromOtherServer(server: String?): Boolean = origin != null && server != null && origin != server

    /** true when the copy holds changes the server is not known to have */
    val hasUnsyncedChanges: Boolean
        get() = serverHeadsUnusable ||
            (heads ?: AutomergeTextDocument.load(documentState).use { it.headsHex }).toSet() != serverHeads.toSet()
}

/**
 * The epoch of the copy of a page created on this device, until the server registered the page and answered with a real
 * one. It never reaches the server: such a page does not connect, its registration sends the text.
 */
object PlaceholderEpoch {
    private const val PREFIX = "local:"

    /** @param pageId the id of the page, which is its reservation id */
    fun of(pageId: String): String = PREFIX + pageId

    fun isPlaceholder(epoch: String): Boolean = epoch.startsWith(PREFIX)
}

/**
 * What the server answered to the registration of a page created on this device
 *
 * @param epoch the lineage the server started for it
 * @param heads the heads (hex) of the state the server adopted; later edits are not part of them
 */
data class PageAdoption(val epoch: String, val heads: List<String>)

private val NO_UNSYNCED_IDS: StateFlow<Set<String>> = MutableStateFlow(emptySet())

/**
 * The text of a local copy that had to give way to the server's, kept until the user discards it, see
 * [LocalDocumentStore.keepText]
 *
 * @param keptAt when, in milliseconds since the epoch
 * @param ofDamagedCopy the copy itself could not be read: this is what the device had stored of it elsewhere
 * @param typedAt the text has edits that got lost before they reached the server, found long after that: when the user
 * typed them, in milliseconds since the epoch. Null for every other text.
 */
class KeptText(
    val documentId: String,
    val text: String,
    val keptAt: Long,
    val origin: String? = null,
    val ofDamagedCopy: Boolean = false,
    val typedAt: Long? = null,
) {
    /** when the user typed it, as far as that is known: a text is kept soon after it, unless it has a [typedAt] */
    val writtenAt: Long get() = typedAt ?: keptAt

    // a whole page does not belong in a log
    override fun toString() = "KeptText($documentId, ${text.length} characters, $keptAt)"
}

/**
 * There is a local copy of a document, but it can't be read
 *
 * @param damaged the stored bytes are no copy, so every try fails. False when they could not be read at all: that can work
 * again in a moment, and nothing may take the place of the copy because of it.
 */
class UnreadableCopyException(documentId: String, val damaged: Boolean, cause: Throwable) :
    IOException("The local copy of $documentId is ${if (damaged) "damaged" else "not readable now"}", cause)

/**
 * Persists the local copies of documents.
 */
interface LocalDocumentStore {
    /**
     * @return null when there is no copy
     * @throws UnreadableCopyException when there is one that can't be read
     */
    fun load(documentId: String): StoredDocument?

    /** true when a copy of the document is stored, without reading it */
    fun contains(documentId: String): Boolean = load(documentId) != null

    /**
     * @throws IOException when the copy could not be written, without space on the device for example. The store keeps it in
     * memory then: whoever loads the copy next gets it, and it is written as soon as that works.
     */
    fun save(documentId: String, document: StoredDocument)

    /**
     * Replaces a copy with what [change] makes of the stored one, null when there is none. Nobody else writes the copy in
     * between, so [change] sees everything that was written before it, like the answer of the server in [adopt].
     */
    fun update(documentId: String, change: (StoredDocument?) -> StoredDocument) = save(documentId, change(load(documentId)))

    /** the ids of the copies with changes the server is not known to have, see [scanUnsynced] */
    val unsyncedIds: StateFlow<Set<String>>
        get() = NO_UNSYNCED_IDS

    /**
     * those of [unsyncedIds] the server did not register yet: their text goes with the registration, not through a
     * connection. See [StoredDocument.isUnregistered]
     */
    val unregisteredIds: StateFlow<Set<String>>
        get() = NO_UNSYNCED_IDS

    /** Reads all copies once to fill [unsyncedIds], so this is not called on the main thread */
    fun scanUnsynced() {}

    /** @return the store that keeps serving the same data, for a session that must outlive a switch of the server */
    fun pinned(): LocalDocumentStore = this

    /**
     * The ids of all stored documents
     */
    fun ids(): List<String>

    /**
     * Moves the copy of a document out of the way into a backup, so that it is not lost when
     * another copy takes its id
     */
    fun keepAside(documentId: String)

    /** Stores a new page with [text] that the server does not know yet. The page has a new actor. */
    fun create(documentId: String, text: String, origin: String?) = save(documentId, newStoredPage(documentId, text, origin))

    /**
     * Writes the answer of the server to the registration of a page into its copy. A copy that is registered already
     * stays as it is. Parses the copy, so this is not called on the main thread.
     *
     * @return the copy as it is now, null when there is none
     */
    fun adopt(documentId: String, adoption: PageAdoption): StoredDocument? {
        val copy = load(documentId) ?: return null
        if (!copy.isUnregistered) return copy
        return copy.adopted(adoption).also { save(documentId, it) }
    }

    /**
     * Deletes the copy of a page created on this device. A session that still has the page open can't write it again:
     * no other page ever gets this id.
     */
    fun discard(documentId: String)

    /**
     * Keeps the text of a copy that had to give way, for the user to look at, until [discardKeptTexts]. Each call adds
     * one, earlier ones stay. A text that is kept already is not added again. Kept texts never go by age: only the user knows
     * whether one is still needed.
     */
    fun keepText(text: KeptText)

    /** @return the texts kept for a document, oldest first */
    fun keptTexts(documentId: String): List<KeptText>

    /** @param only the texts that go, null for all of the document */
    fun discardKeptTexts(documentId: String, only: List<KeptText>? = null)

    /** the ids of the documents with kept texts, see [keepText]. Filled by [scanUnsynced] too. */
    val keptTextIds: StateFlow<Set<String>>
        get() = NO_UNSYNCED_IDS
}

/** @return the copy, null when there is none or it can't be read. Only for what does not replace the copy. */
fun LocalDocumentStore.loadOrNull(documentId: String): StoredDocument? = try {
    load(documentId)
} catch (e: Exception) {
    Timber.e(e, "Unreadable local copy of $documentId")
    null
}

/** @return the text of the copy, see [loadOrNull] */
fun LocalDocumentStore.textOrNull(documentId: String): String? = try {
    loadOrNull(documentId)?.let { copy -> AutomergeTextDocument.load(copy.documentState).use { it.text } }
} catch (e: Exception) {
    Timber.e(e, "Unreadable text in the local copy of $documentId")
    null
}

/** @return this text with lines that end with `\n` only: the server takes no page with a `\r` */
fun String.withLineFeeds(): String = if ('\r' in this) replace("\r\n", "\n").replace('\r', '\n') else this

/** The server takes this many links to an item, and one is of the newest actor */
private const val MAX_FORMER_ACTORS = 99

/** @return these actors of a copy and the one that made its changes until now */
fun List<String>.withFormer(actorId: String): List<String> = (this - actorId + actorId).takeLast(MAX_FORMER_ACTORS)

/**
 * @param lastEditAt when the user wrote [text], see [StoredDocument.lastEditAt]
 * @return the copy of a page created on this device, see [LocalDocumentStore.create]
 */
fun newStoredPage(documentId: String, text: String, origin: String?, lastEditAt: Long? = null): StoredDocument {
    val actorId = randomActorId(SecureRandom())
    return AutomergeTextDocument.create(text.withLineFeeds(), actorId.hexToBytes()).use { document ->
        StoredDocument(
            documentState = document.save(),
            actorId = actorId,
            epoch = PlaceholderEpoch.of(documentId),
            serverHeads = emptyList(),
            heads = document.headsHex,
            origin = origin,
            lastEditAt = lastEditAt,
        )
    }
}

/** @return this copy of an unregistered page with the lineage the server started for it */
fun StoredDocument.adopted(adoption: PageAdoption): StoredDocument {
    val usable = AutomergeTextDocument.load(documentState).use { it.hasAdoptedHeads(adoption) }
    return StoredDocument(
        documentState = documentState,
        actorId = actorId,
        epoch = adoption.epoch,
        serverHeads = if (usable) adoption.heads else emptyList(),
        heads = heads,
        origin = origin,
        serverHeadsUnusable = !usable,
        lastEditAt = lastEditAt,
        formerActors = formerActors,
    )
}

/** whether the copy has the state the server adopted; it always should */
internal fun AutomergeTextDocument.hasAdoptedHeads(adoption: PageAdoption): Boolean {
    val usable = adoption.heads.isNotEmpty() && hasHeads(adoption.heads)
    if (!usable) Timber.e("The copy of a new page lacks the heads the server adopted: ${adoption.heads}")
    return usable
}

/**
 * Stores each document as one JSON file in [directory]. Writes are atomic
 * (temporary file plus rename), so a crash never leaves a half written copy.
 */
class FileDocumentStore(
    private val directory: File,
) : LocalDocumentStore {

    @JsonClass(generateAdapter = true)
    internal data class StoredDocumentJson(
        val documentId: String,
        val documentState: String,
        val actorId: String,
        val epoch: String,
        val serverHeads: List<String>,
        val heads: List<String>? = null,
        val origin: String? = null,
        val serverHeadsUnusable: Boolean = false,
        val lastEditAt: Long? = null,
        val formerActors: List<String> = emptyList(),
    )

    @JsonClass(generateAdapter = true)
    internal data class KeptTextsJson(
        val documentId: String,
        val texts: List<KeptTextJson>,
    )

    @JsonClass(generateAdapter = true)
    internal data class KeptTextJson(
        val text: String,
        val keptAt: Long,
        val origin: String? = null,
        val ofDamagedCopy: Boolean = false,
        val typedAt: Long? = null,
    )

    /**
     * The backups were looked through for lost edits, see [offerLostTexts]
     *
     * @param pending the names of the backups that could not be looked at yet
     * @param lines while there are such: the lost lines of each page that the user was told of
     */
    @JsonClass(generateAdapter = true)
    internal data class OfferedJson(val pending: Set<String>, val lines: Map<String, Set<String>>)

    private val offeredAdapter = moshi.adapter(OfferedJson::class.java)

    private val keptAdapter = moshi.adapter(KeptTextsJson::class.java)

    private val _keptTextIds = MutableStateFlow<Set<String>>(emptySet())
    override val keptTextIds: StateFlow<Set<String>> = _keptTextIds.asStateFlow()

    private val _unsyncedIds = MutableStateFlow<Set<String>>(emptySet())
    override val unsyncedIds: StateFlow<Set<String>> = _unsyncedIds.asStateFlow()

    private val _unregisteredIds = MutableStateFlow<Set<String>>(emptySet())
    override val unregisteredIds: StateFlow<Set<String>> = _unregisteredIds.asStateFlow()

    /** see [offerLostTexts] */
    private val offerLock = Any()

    /** see [discard] */
    private val discardedIds = mutableSetOf<String>()

    /** the copies that could not be written, see [LocalDocumentStore.save]. Each one has everything of its file. */
    private val unwritten = ConcurrentHashMap<String, StoredDocument>()

    /** those of [unwritten] whose file could not be read: they lack what is in there, so it goes to the backups */
    private val unread = mutableSetOf<String>()

    private val adapter = moshi.adapter(StoredDocumentJson::class.java)

    @Synchronized
    override fun contains(documentId: String): Boolean = unwritten.containsKey(documentId) || fileFor(documentId).exists()

    override fun load(documentId: String): StoredDocument? {
        unwritten[documentId]?.let { return it }
        val file = fileFor(documentId)
        if (!file.exists()) {
            return null
        }
        val content = try {
            file.readText()
        } catch (e: IOException) {
            throw UnreadableCopyException(documentId, damaged = false, e)
        }
        return try {
            parse(content)
        } catch (e: Exception) {
            throw UnreadableCopyException(documentId, damaged = true, e)
        }
    }

    private fun parse(content: String): StoredDocument = copyOf(parseJson(content))

    private fun parseJson(content: String) = adapter.fromJson(content) ?: throw IOException("The copy is empty")

    private fun copyOf(json: StoredDocumentJson) =
        StoredDocument(
            documentState = Base64.getDecoder().decode(json.documentState),
            actorId = json.actorId,
            epoch = json.epoch,
            serverHeads = json.serverHeads,
            heads = json.heads,
            origin = json.origin,
            serverHeadsUnusable = json.serverHeadsUnusable,
            lastEditAt = json.lastEditAt,
            formerActors = json.formerActors,
        )

    override fun scanUnsynced() {
        scanCopies()
        val pending = offerLostTexts() ?: return
        pruneBackups(pending)
    }

    /** Tries again to write the copies that could not be written, see [save] */
    @Synchronized
    fun writeUnwritten() {
        unwritten.toMap().forEach { (documentId, document) ->
            try {
                save(documentId, document)
            } catch (e: IOException) {
                Timber.e(e, "The copy of $documentId still can't be written")
            }
        }
    }

    @Synchronized
    private fun scanCopies() {
        writeUnwritten()
        val unregistered = mutableSetOf<String>()
        val unsynced = ids().filterTo(mutableSetOf()) { id ->
            val copy = loadOrNull(id) ?: return@filterTo false
            if (copy.isUnregistered) unregistered += id
            isUnsynced(id, copy)
        }
        // first, so an unregistered page never passes as one to upload
        _unregisteredIds.value = unregistered
        _unsyncedIds.value = unsynced
        _keptTextIds.value = keptFiles().mapNotNullTo(mutableSetOf()) { readKept(it)?.documentId }
    }

    /**
     * Looks once through the backups for edits that got lost without a word, see [lostText], and keeps their texts for the
     * user. The backups stay as they are. Parses copies, so no page waits for it: only [offerLock] is held.
     *
     * What can't be read now is looked at again the next time, and only that: the user can have dismissed the others.
     *
     * @return the names of the backups that still have to be looked at, null when that is not known
     */
    private fun offerLostTexts(): Set<String>? = synchronized(offerLock) {
        val stored = try {
            readOffered()
        } catch (e: IOException) {
            Timber.e(e, "Could not read which backups were looked through")
            return null
        }
        if (stored?.pending?.isEmpty() == true) return emptySet()
        val lines = stored?.lines.orEmpty().mapValuesTo(mutableMapOf()) { (_, lines) -> lines.toMutableSet() }
        // each backup of a page often has the lines of the one before
        val backups = backups().filter { stored == null || it.name in stored.pending }.sortedByDescending { it.lastModified() }
        val pending = backups.mapTo(mutableSetOf()) { it.name }
        backups.forEach { backup ->
            try {
                val isOffered = offerLostText(backup, lines)
                pending -= backup.name
                // at once: the app can end before it is through
                if (isOffered) storeOffered(pending, lines)
            } catch (e: IOException) {
                Timber.e(e, "Could not look for lost edits in $backup, trying again later")
            } catch (e: Exception) {
                Timber.e(e, "Could not look for lost edits in $backup")
                pending -= backup.name
            }
        }
        if (stored == null || pending != stored.pending) storeOffered(pending, lines)
        return pending
    }

    private fun offeredFile() = File(File(directory, KEPT_DIRECTORY), OFFERED_FILE)

    /** @return null when the backups were never looked through */
    private fun readOffered(): OfferedJson? {
        val file = offeredFile()
        if (!file.exists()) return null
        val content = file.readText()
        return try {
            offeredAdapter.fromJson(content)
        } catch (e: Exception) {
            // an offer that comes twice is better than none
            Timber.e(e, "Looking through all backups again, $file is damaged")
            null
        }
    }

    private fun storeOffered(pending: Set<String>, lines: Map<String, Set<String>>) {
        // the lines are only needed for backups that are looked at later
        val json = OfferedJson(pending.toSet(), if (pending.isEmpty()) emptyMap() else lines)
        try {
            writeAtomically(offeredFile(), offeredAdapter.toJson(json))
        } catch (e: IOException) {
            Timber.e(e, "Could not store which backups were looked through")
        }
    }

    /**
     * @param offered the lost lines of each page that are in a text for the user already
     * @return whether the user has a text more
     * @throws IOException when the backup or the copy of its page can't be read, or the text not be stored
     */
    private fun offerLostText(backup: File, offered: MutableMap<String, MutableSet<String>>): Boolean {
        val content = backup.readText()
        val json = try {
            parseJson(content)
        } catch (e: Exception) {
            // no later try can read it either
            Timber.w(e, "The backup $backup is damaged")
            return false
        }
        val documentId = json.documentId
        val replaced = copyOf(json)
        val lost = load(documentId)?.let { replaced.lostText(it) } ?: return false
        val earlier = offered[documentId].orEmpty()
        if (earlier.containsAll(lost.lines)) return false
        // the app told of it when it happened, or ended before it was through with all backups
        val isKept = keptTexts(documentId).any { it.text == lost.text }
        // older versions did not store when the edit was made, but they wrote the copy right after it
        val typedAt = replaced.lastEditAt ?: backup.lastModified()
        if (!isKept) keepText(KeptText(documentId, lost.text, System.currentTimeMillis(), replaced.origin, typedAt = typedAt))
        // not before the text is stored: that can fail
        offered[documentId] = (earlier + lost.lines).toMutableSet()
        return !isKept
    }

    @Synchronized
    override fun keepText(text: KeptText) {
        val earlier = readKept(keptFileFor(text.documentId))?.texts.orEmpty()
        // the step after this one failed, and all of it runs again
        if (earlier.any { it.text == text.text && it.origin == text.origin && it.ofDamagedCopy == text.ofDamagedCopy }) return
        writeKept(KeptTextsJson(text.documentId, earlier + KeptTextJson(text.text, text.keptAt, text.origin, text.ofDamagedCopy, text.typedAt)))
        Timber.w("Kept the text of the local copy of ${text.documentId}")
    }

    private fun writeKept(json: KeptTextsJson) {
        writeAtomically(keptFileFor(json.documentId), keptAdapter.toJson(json))
        _keptTextIds.update { it + json.documentId }
    }

    private fun writeAtomically(file: File, content: String) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(content)
        if (!temp.renameTo(file)) {
            temp.delete()
            throw IOException("Could not write $file")
        }
    }

    @Synchronized
    override fun keptTexts(documentId: String): List<KeptText> =
        readKept(keptFileFor(documentId))?.texts.orEmpty().map {
            KeptText(documentId, it.text, it.keptAt, it.origin, it.ofDamagedCopy, it.typedAt)
        }

    @Synchronized
    override fun discardKeptTexts(documentId: String, only: List<KeptText>?) {
        if (only != null) {
            val given = only.map { it.text to it.keptAt }.toSet()
            val kept = readKept(keptFileFor(documentId)) ?: return
            val remaining = kept.texts.filter { (it.text to it.keptAt) !in given }
            if (remaining.isNotEmpty()) return writeKept(KeptTextsJson(documentId, remaining))
        }
        keptFileFor(documentId).delete()
        _keptTextIds.update { it - documentId }
    }

    private fun keptFiles(): List<File> =
        File(directory, KEPT_DIRECTORY).listFiles { file -> file.isFile && file.name.endsWith(".json") }?.toList().orEmpty()

    private fun keptFileFor(documentId: String) = File(File(directory, KEPT_DIRECTORY), fileFor(documentId).name)

    private fun readKept(file: File): KeptTextsJson? {
        if (!file.exists()) return null
        return try {
            keptAdapter.fromJson(file.readText())
        } catch (e: Exception) {
            Timber.e(e, "Unreadable kept text $file")
            null
        }
    }

    /**
     * Backups of copies that another copy replaced are deleted after a while, like the server drops old epochs
     *
     * @param pending the names of those that stay, because nobody looked yet for lost edits in them
     */
    @Synchronized
    private fun pruneBackups(pending: Set<String>, now: Long = System.currentTimeMillis()) {
        backups().filter { it.name !in pending && now - it.lastModified() > BACKUP_MAX_AGE_MS }.forEach { backup ->
            if (backup.delete()) Timber.i("Deleted the old backup $backup") else Timber.w("Could not delete $backup")
        }
    }

    private fun isUnsynced(documentId: String, document: StoredDocument): Boolean = try {
        document.hasUnsyncedChanges
    } catch (e: Exception) {
        Timber.e(e, "Unreadable local copy of $documentId")
        false
    }

    private fun trackUnsynced(documentId: String, unsynced: Boolean, unregistered: Boolean = false) {
        // in this order an unregistered page never passes as one to upload
        if (unregistered) _unregisteredIds.update { it + documentId }
        _unsyncedIds.update { ids -> if (unsynced) ids + documentId else ids - documentId }
        if (!unregistered) _unregisteredIds.update { it - documentId }
    }

    @Synchronized
    override fun save(documentId: String, document: StoredDocument) {
        if (documentId in discardedIds) {
            Timber.i("Not storing the discarded page $documentId")
            return
        }
        val unsynced = isUnsynced(documentId, document)
        try {
            write(documentId, document, unsynced)
            unwritten.remove(documentId)
        } catch (e: IOException) {
            unwritten[documentId] = document
            throw e
        } finally {
            trackUnsynced(documentId, unsynced, document.isUnregistered)
        }
    }

    private fun write(documentId: String, document: StoredDocument, unsynced: Boolean) {
        directory.mkdirs()
        val json = StoredDocumentJson(
            documentId = documentId,
            documentState = Base64.getEncoder().encodeToString(document.documentState),
            actorId = document.actorId,
            epoch = document.epoch,
            serverHeads = document.serverHeads,
            heads = document.heads,
            origin = document.origin,
            serverHeadsUnusable = document.serverHeadsUnusable,
            lastEditAt = document.lastEditAt.takeIf { unsynced },
            formerActors = document.formerActors,
        )
        val target = fileFor(documentId)
        val temp = File(directory, target.name + ".tmp")
        temp.writeText(adapter.toJson(json))
        if (documentId in unread) {
            moveAside(target)
            unread -= documentId
        }
        if (!temp.renameTo(target)) {
            temp.delete()
            throw IOException("Could not write $target")
        }
    }

    /** A damaged copy goes to the backups first: whoever writes has the text, which must not get lost because of it */
    @Synchronized
    override fun update(documentId: String, change: (StoredDocument?) -> StoredDocument) {
        val stored = try {
            load(documentId)
        } catch (e: UnreadableCopyException) {
            if (!e.damaged) {
                // it may be gone from the memory of the caller after this
                unwritten[documentId] = change(null)
                unread += documentId
                throw e
            }
            Timber.e(e, "Replacing the damaged copy of $documentId")
            keepAside(documentId)
            null
        }
        save(documentId, change(stored))
    }

    /** under the lock, so no save comes between reading and writing the copy */
    @Synchronized
    override fun adopt(documentId: String, adoption: PageAdoption): StoredDocument? = super.adopt(documentId, adoption)

    @Synchronized
    override fun discard(documentId: String) {
        discardedIds += documentId
        unwritten.remove(documentId)
        val file = fileFor(documentId)
        if (file.exists() && !file.delete()) throw IOException("Could not delete $file")
        trackUnsynced(documentId, false)
        discardKeptTexts(documentId)
    }

    @Synchronized
    override fun ids(): List<String> {
        val files = directory.listFiles { file -> file.isFile && file.name.endsWith(".json") }.orEmpty()
        return (unwritten.keys + files.mapNotNull { file ->
            try {
                adapter.fromJson(file.readText())?.documentId
            } catch (e: Exception) {
                Timber.e(e, "Unreadable local copy $file")
                null
            }
        }).distinct().sorted()
    }

    /**
     * Copies of documents that another copy replaced, kept so that no edit is ever lost
     */
    @Synchronized
    fun backups(): List<File> = File(directory, BACKUP_DIRECTORY).listFiles()?.sortedBy { it.name } ?: emptyList()

    @Synchronized
    override fun keepAside(documentId: String) {
        // its file is older
        unwritten[documentId]?.let { save(documentId, it) }
        moveAside(fileFor(documentId))
        trackUnsynced(documentId, false)
    }

    private fun moveAside(file: File) {
        if (!file.exists()) return
        val backups = File(directory, BACKUP_DIRECTORY).apply { mkdirs() }
        val backup = File(backups, "${file.nameWithoutExtension}-${System.currentTimeMillis()}.json")
        if (!file.renameTo(backup)) {
            throw IOException("Could not keep $file aside")
        }
        Timber.w("Kept the local copy $file aside as $backup")
    }

    /** @param origin only look at copies of this server, null for all copies. @return the ids with unsynced changes */
    @Synchronized
    fun unsyncedOf(origin: String?): List<String> = ids().filter { id ->
        loadOrNull(id)?.let { (origin == null || it.origin == origin) && isUnsynced(id, it) } == true
    }

    /**
     * @param origin only count texts kept from copies of this server, null for all
     * @return the ids of the documents that would lose kept texts (see [keepText]) or unsynced edits with this store
     */
    @Synchronized
    fun pagesToLose(origin: String?): Set<String> {
        val kept = keptFiles().mapNotNull { readKept(it) }
            .filter { kept -> origin == null || kept.texts.any { it.origin == origin } }
            .map { it.documentId }
        return unsyncedOf(origin).toSet() + kept
    }

    /** Deletes the copies of a removed server. Copies of other servers and old ones without an origin stay. */
    @Synchronized
    fun deleteCopiesOf(origin: String) {
        ids().filter { loadOrNull(it)?.origin == origin }.forEach { id ->
            unwritten.remove(id)
            fileFor(id).delete()
            trackUnsynced(id, false)
        }
        // like pagesToLose counts them: each text of that server
        keptFiles().forEach { file ->
            val kept = readKept(file) ?: return@forEach
            val remaining = kept.texts.filter { it.origin != origin }
            when {
                remaining.isEmpty() -> discardKeptTexts(kept.documentId)
                remaining.size < kept.texts.size -> writeKept(KeptTextsJson(kept.documentId, remaining))
            }
        }
    }

    /** Deletes all copies and backups in this store */
    @Synchronized
    fun deleteAll() {
        unwritten.clear()
        directory.deleteRecursively()
        _unsyncedIds.value = emptySet()
        _keptTextIds.value = emptySet()
    }

    private fun fileFor(documentId: String): File {
        val name = if (documentId.matches(SAFE_NAME)) {
            documentId
        } else {
            MessageDigest.getInstance("SHA-256").digest(documentId.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }
        return File(directory, "$name.json")
    }

    companion object {
        private val SAFE_NAME = Regex("[A-Za-z0-9_-]{1,100}")
        private const val BACKUP_DIRECTORY = "replaced"
        private const val KEPT_DIRECTORY = "kept"

        /** what is known about the backups, see [OfferedJson] */
        private const val OFFERED_FILE = "lost-texts-offered"

        /** the 183 days the server keeps an old epoch, docs/sync-protocol.md of the backend */
        private val BACKUP_MAX_AGE_MS = TimeUnit.DAYS.toMillis(183)
    }
}
