package de.markusressel.mkdocsrestclient.sync.automerge

import com.squareup.moshi.JsonClass
import de.markusressel.mkdocsrestclient.moshi
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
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
) {
    /** @return true if both servers are known and differ; an old copy without an origin counts as this server's */
    fun isFromOtherServer(server: String?): Boolean = origin != null && server != null && origin != server

    /** true when the copy holds changes the server is not known to have */
    val hasUnsyncedChanges: Boolean
        get() = (heads ?: AutomergeTextDocument.load(documentState).headsHex).toSet() != serverHeads.toSet()
}

private val NO_UNSYNCED_IDS: StateFlow<Set<String>> = MutableStateFlow(emptySet())

/**
 * The text of a local copy that had to give way to the server's, kept until the user discards it, see
 * [LocalDocumentStore.keepText]
 *
 * @param keptAt when, in milliseconds since the epoch
 */
class KeptText(val documentId: String, val text: String, val keptAt: Long, val origin: String? = null) {
    // a whole page does not belong in a log
    override fun toString() = "KeptText($documentId, ${text.length} characters, $keptAt)"
}

/**
 * Persists the local copies of documents.
 */
interface LocalDocumentStore {
    fun load(documentId: String): StoredDocument?

    /** true when a copy of the document is stored, without reading it */
    fun contains(documentId: String): Boolean = load(documentId) != null

    fun save(documentId: String, document: StoredDocument)

    /** the ids of the copies with changes the server is not known to have, see [scanUnsynced] */
    val unsyncedIds: StateFlow<Set<String>>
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
     * Moves a stored document to a new id (after the document moved or was renamed on the
     * server). A copy is never lost:
     *
     * - without a copy at the new id, the copy moves;
     * - a copy of the same lineage (epoch) at the new id, for example from an interrupted
     *   earlier move, is merged with the moved copy;
     * - a copy of another lineage at the new id is kept aside as a backup, and the moved copy
     *   takes its place (the server document at the new id is the moved one).
     */
    fun move(fromDocumentId: String, toDocumentId: String)

    /**
     * Moves the copy of a document out of the way into a backup, so that it is not lost when
     * another copy takes its id
     */
    fun keepAside(documentId: String)

    /**
     * Keeps the text of a copy that had to give way, for the user to look at, until [discardKeptTexts]. Each call adds
     * one, earlier ones stay. Kept texts never go by age: only the user knows whether one is still needed.
     */
    fun keepText(text: KeptText)

    /** @return the texts kept for a document, oldest first */
    fun keptTexts(documentId: String): List<KeptText>

    fun discardKeptTexts(documentId: String)

    /** the ids of the documents with kept texts, see [keepText]. Filled by [scanUnsynced] too. */
    val keptTextIds: StateFlow<Set<String>>
        get() = NO_UNSYNCED_IDS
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
    )

    private val keptAdapter = moshi.adapter(KeptTextsJson::class.java)

    private val _keptTextIds = MutableStateFlow<Set<String>>(emptySet())
    override val keptTextIds: StateFlow<Set<String>> = _keptTextIds.asStateFlow()

    private val _unsyncedIds = MutableStateFlow<Set<String>>(emptySet())
    override val unsyncedIds: StateFlow<Set<String>> = _unsyncedIds.asStateFlow()

    private val adapter = moshi.adapter(StoredDocumentJson::class.java)

    @Synchronized
    override fun contains(documentId: String): Boolean = fileFor(documentId).exists()

    override fun load(documentId: String): StoredDocument? {
        val file = fileFor(documentId)
        if (!file.exists()) {
            return null
        }
        val json = adapter.fromJson(file.readText()) ?: return null
        return StoredDocument(
            documentState = Base64.getDecoder().decode(json.documentState),
            actorId = json.actorId,
            epoch = json.epoch,
            serverHeads = json.serverHeads,
            heads = json.heads,
            origin = json.origin,
        )
    }

    @Synchronized
    override fun scanUnsynced() {
        _unsyncedIds.value = ids().filterTo(mutableSetOf()) { id -> load(id)?.let { isUnsynced(id, it) } == true }
        _keptTextIds.value = keptFiles().mapNotNullTo(mutableSetOf()) { readKept(it)?.documentId }
        pruneBackups()
    }

    @Synchronized
    override fun keepText(text: KeptText) {
        val earlier = readKept(keptFileFor(text.documentId))?.texts.orEmpty()
        writeKept(KeptTextsJson(text.documentId, earlier + KeptTextJson(text.text, text.keptAt, text.origin)))
        Timber.w("Kept the text of the local copy of ${text.documentId}")
    }

    private fun writeKept(json: KeptTextsJson) {
        val file = keptFileFor(json.documentId)
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(keptAdapter.toJson(json))
        if (!temp.renameTo(file)) {
            temp.delete()
            throw IOException("Could not write $file")
        }
        _keptTextIds.update { it + json.documentId }
    }

    @Synchronized
    override fun keptTexts(documentId: String): List<KeptText> =
        readKept(keptFileFor(documentId))?.texts.orEmpty().map { KeptText(documentId, it.text, it.keptAt, it.origin) }

    @Synchronized
    override fun discardKeptTexts(documentId: String) {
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

    /** Backups of copies that a move replaced are deleted after a while, like the server drops old epochs */
    private fun pruneBackups(now: Long = System.currentTimeMillis()) {
        backups().filter { now - it.lastModified() > BACKUP_MAX_AGE_MS }.forEach { backup ->
            if (backup.delete()) Timber.i("Deleted the old backup $backup") else Timber.w("Could not delete $backup")
        }
    }

    private fun isUnsynced(documentId: String, document: StoredDocument): Boolean = try {
        document.hasUnsyncedChanges
    } catch (e: Exception) {
        Timber.e(e, "Unreadable local copy of $documentId")
        false
    }

    private fun trackUnsynced(documentId: String, unsynced: Boolean) {
        _unsyncedIds.update { ids -> if (unsynced) ids + documentId else ids - documentId }
    }

    @Synchronized
    override fun save(documentId: String, document: StoredDocument) {
        directory.mkdirs()
        val json = StoredDocumentJson(
            documentId = documentId,
            documentState = Base64.getEncoder().encodeToString(document.documentState),
            actorId = document.actorId,
            epoch = document.epoch,
            serverHeads = document.serverHeads,
            heads = document.heads,
            origin = document.origin,
        )
        val target = fileFor(documentId)
        val temp = File(directory, target.name + ".tmp")
        temp.writeText(adapter.toJson(json))
        if (!temp.renameTo(target)) {
            temp.delete()
            throw IOException("Could not write $target")
        }
        trackUnsynced(documentId, isUnsynced(documentId, document))
    }

    @Synchronized
    override fun ids(): List<String> {
        val files = directory.listFiles { file -> file.isFile && file.name.endsWith(".json") } ?: return emptyList()
        return files.mapNotNull { file ->
            try {
                adapter.fromJson(file.readText())?.documentId
            } catch (e: Exception) {
                Timber.e(e, "Unreadable local copy $file")
                null
            }
        }.sorted()
    }

    @Synchronized
    override fun move(fromDocumentId: String, toDocumentId: String) {
        if (fromDocumentId == toDocumentId) return
        moveCopy(fromDocumentId, toDocumentId)
        // also when there was no copy to move, or it was kept aside; not when moving it failed, the texts stay with it
        moveKeptTexts(fromDocumentId, toDocumentId)
    }

    private fun moveCopy(fromDocumentId: String, toDocumentId: String) {
        val moved = load(fromDocumentId) ?: return
        val existing = load(toDocumentId)
        val result = when {
            existing == null -> moved
            existing.epoch == moved.epoch -> merge(existing, moved) ?: run {
                // keep both: the moved copy as a backup, the existing copy stays
                keepAside(fromDocumentId)
                return
            }

            else -> {
                keepAside(toDocumentId)
                moved
            }
        }
        // the new copy is complete on disk before the old one goes
        save(toDocumentId, result)
        fileFor(fromDocumentId).delete()
        trackUnsynced(fromDocumentId, false)
    }

    /** kept texts follow their document, those at the new id stay */
    private fun moveKeptTexts(fromDocumentId: String, toDocumentId: String) {
        val moved = keptTexts(fromDocumentId)
        if (moved.isEmpty()) return
        moved.forEach { keepText(KeptText(toDocumentId, it.text, it.keptAt, it.origin)) }
        discardKeptTexts(fromDocumentId)
    }

    /**
     * Copies of documents that were replaced by a move, kept so that no edit is ever lost
     */
    @Synchronized
    fun backups(): List<File> = File(directory, BACKUP_DIRECTORY).listFiles()?.sortedBy { it.name } ?: emptyList()

    /**
     * Merges two copies of the same lineage. Uses the actor id and server heads of [target],
     * which belongs to the new id.
     */
    private fun merge(target: StoredDocument, other: StoredDocument): StoredDocument? = try {
        val document = AutomergeTextDocument.load(target.documentState, target.actorId.hexToBytes())
        document.merge(AutomergeTextDocument.load(other.documentState))
        StoredDocument(
            documentState = document.save(),
            actorId = target.actorId,
            epoch = target.epoch,
            serverHeads = target.serverHeads.ifEmpty { other.serverHeads },
            heads = document.headsHex,
            origin = target.origin ?: other.origin,
        )
    } catch (e: Exception) {
        Timber.e(e, "Could not merge two local copies")
        null
    }

    @Synchronized
    override fun keepAside(documentId: String) {
        val file = fileFor(documentId)
        if (!file.exists()) return
        val backups = File(directory, BACKUP_DIRECTORY).apply { mkdirs() }
        val backup = File(backups, "${file.nameWithoutExtension}-${System.currentTimeMillis()}.json")
        if (!file.renameTo(backup)) {
            throw IOException("Could not keep $file aside")
        }
        trackUnsynced(documentId, false)
        Timber.w("Kept the local copy of $documentId aside as $backup")
    }

    /** @param origin only look at copies of this server, null for all copies. @return the ids with unsynced changes */
    @Synchronized
    fun unsyncedOf(origin: String?): List<String> = ids().filter { id ->
        load(id)?.let { (origin == null || it.origin == origin) && isUnsynced(id, it) } == true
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
        ids().filter { load(it)?.origin == origin }.forEach { id ->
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

        /** the 183 days the server keeps an old epoch, docs/sync-protocol.md of the backend */
        private val BACKUP_MAX_AGE_MS = TimeUnit.DAYS.toMillis(183)
    }
}
