package de.markusressel.mkdocseditor.storage

import com.github.ajalt.timberkt.Timber
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** The forms in which a file of the server is kept on the device */
sealed class ResourceVariant {
    /** the file as it is on the server, under its own name */
    data class Original(val name: String) : ResourceVariant()

    /** a still the server renders: of a large image ([THUMBNAIL_PX]) or of a 3D model ([STILL_PX]) */
    data class Still(val sizePx: Int) : ResourceVariant()

    internal val fileName: String
        get() = when (this) {
            is Original -> name
            is Still -> "$STILL_PREFIX$sizePx"
        }

    companion object {
        /** the edge of the still that stands in for an image above [ResourceFiles.MAX_ORIGINAL_BYTES] */
        const val THUMBNAIL_PX = 1024

        /** the edge of the still of a 3D model in the preview, as in the web client */
        const val STILL_PX = 256

        internal const val STILL_PREFIX = "thumb-"
    }
}

/**
 * The files of the server kept on this device for one server and account (docs/offline-resources.md section 18 in the
 * backend): what was opened, shown in the preview or prefetched. Each version of a file has its own directory
 * `<id>@<modtime>`, so a file that changed on the server is never taken for the new version; keeping a version drops
 * the older ones.
 *
 * Above the budget the files shown least recently go first. The time a file was last shown is kept in a file of its
 * own in the version's directory, because Android does not keep access times reliably; prefetched files that were
 * never shown have none and go first, those linked only from pages nobody changed for the longest time before others.
 *
 * Downloads go into a file of [incoming] outside the lock and are moved in when complete. All instances for one
 * directory share a lock, and a directory removed with [remove] takes no files any more.
 *
 * @param root the directory of this scope
 * @param budgetBytes how much may be kept, null for no limit
 */
class ResourceFiles(
    val root: File,
    private val budgetBytes: () -> Long?,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock: Any = locks.getOrPut(root.absolutePath) { Any() }

    /** all bytes kept, read from the disk once, then kept up to date; guarded by [lock] */
    private var total: Long? = null

    /**
     * The file of a version to open, share or show, which need not exist. One kept under the name before a rename gets the
     * new name, so this is not for looking whether there is one, see [has]: another app may still read it by the old name.
     */
    fun file(id: String, modtime: Date, variant: ResourceVariant): File {
        val file = File(File(root, keyOf(id, modtime)), variant.fileName)
        if (variant is ResourceVariant.Original && !file.exists()) renameOriginal(file)
        return file
    }

    /** a rename changes neither the id nor the time of a file: the original in the directory of [target] has its bytes */
    private fun renameOriginal(target: File) = synchronized(lock) {
        val original = keptOriginalIn(target.parentFile)?.takeIf { it != target } ?: return@synchronized
        if (!original.renameTo(target)) Timber.w { "Could not give the kept ${original.name} its new name ${target.name}" }
    }

    /**
     * The original in the directory of a version, whatever its name. What else is there is none: the stills start with
     * [ResourceVariant.STILL_PREFIX], and the times it was shown and linked are in files that start with a dot. A file of the
     * wiki whose own name starts like that is not found after a rename, and is downloaded again.
     */
    private fun keptOriginalIn(directory: File?): File? =
        directory?.listFiles { file -> !file.name.startsWith(".") && !file.name.startsWith(ResourceVariant.STILL_PREFIX) }?.singleOrNull()

    /** whether a version of a file is kept, also under the name before a rename. Changes nothing on the disk. */
    fun has(id: String, modtime: Date, variant: ResourceVariant): Boolean {
        val directory = File(root, keyOf(id, modtime))
        return File(directory, variant.fileName).isFile || (variant is ResourceVariant.Original && keptOriginalIn(directory)?.isFile == true)
    }

    /**
     * A new file to download into, outside the lock; [moveIn] takes it, or the caller deletes it. When it was made
     * counts as the start of the download, see [drop].
     */
    fun incoming(): File {
        val directory = File(root, INCOMING)
        directory.mkdirs()
        return File(directory, UUID.randomUUID().toString()).also { starts[it.absolutePath] = sequence.incrementAndGet() }
    }

    /** whether the directory was removed with [remove]: it takes no files any more */
    val isRemoved: Boolean get() = root.absolutePath in removed

    /**
     * Keeps a complete file as a version, replacing it at once, so a kill while writing never leaves half a file
     * behind. Older versions of the file go, and above the budget the files shown least recently.
     *
     * @param source a file of [incoming]; it is moved, or deleted when the directory was removed meanwhile
     * @param shown when the file was shown, null for not shown (prefetched)
     * @param linkedAt for a prefetched file: the newest change of the pages that link to it, which decides among the
     *   files never shown which go first
     * @param keep versions that must stay while making room, see [evict]
     * @param startedAt when the download began, a value of the same sequence as [incoming] and [drop]; by default when
     *   [source] was made with [incoming], null for a file not made there
     * @return the kept file; null when the directory was removed meanwhile ([isRemoved]), or when the file was deleted
     *   on the server after the download began ([drop])
     */
    fun moveIn(
        id: String,
        modtime: Date,
        variant: ResourceVariant,
        source: File,
        shown: Long?,
        keep: Set<String> = emptySet(),
        linkedAt: Long? = null,
        startedAt: Long? = starts.remove(source.absolutePath),
    ): File? {
        val key = keyOf(id, modtime)
        val target = file(id, modtime, variant)
        try {
            synchronized(lock) {
                if (root.absolutePath in removed) return null
                // deleted on the server while it downloaded; a later download is of the file brought back (an undo)
                // a download whose start is unknown counts as begun before
                val droppedAt = dropped[root.absolutePath]?.get(id)
                if (droppedAt != null && (startedAt == null || startedAt <= droppedAt)) return null
                val directory = target.parentFile!!
                directory.mkdirs()
                val sizeBefore = if (target.isFile) target.length() else 0L
                val added = source.length()
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                if (shown != null) writeShown(directory, shown)
                if (linkedAt != null) writeTime(directory, LINKED_FILE, linkedAt)
                val older = dropOlderVersions(id, key)
                total = total?.let { it + added - sizeBefore - older }
                budgetBytes()?.let { evict(it, keep + key) }
                return target
            }
        } finally {
            if (source.exists() && !source.delete()) Timber.w { "Could not delete the download ${source.name}" }
        }
    }

    /** as [moveIn], from bytes in memory; for stills and small files */
    fun write(id: String, modtime: Date, variant: ResourceVariant, data: ByteArray, shown: Long?, keep: Set<String> = emptySet()): File? {
        val incoming = incoming()
        try {
            incoming.writeBytes(data)
        } catch (e: IOException) {
            incoming.delete()
            throw e
        }
        return moveIn(id, modtime, variant, incoming, shown, keep)
    }

    /** as [moveIn], from a copy of a file that stays where it is */
    fun copy(id: String, modtime: Date, variant: ResourceVariant, source: File, shown: Long?, keep: Set<String> = emptySet()): File? {
        val incoming = incoming()
        try {
            Files.copy(source.toPath(), incoming.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            incoming.delete()
            throw e
        }
        return moveIn(id, modtime, variant, incoming, shown, keep)
    }

    /**
     * Notes that a file was shown, so it stays longer than files nobody looked at for a while. Written at most every
     * few minutes per file: the preview loads files again while the user types.
     */
    fun markShown(id: String, modtime: Date) {
        val directory = File(root, keyOf(id, modtime))
        synchronized(lock) {
            if (!directory.isDirectory) return
            val time = now()
            if (time - shownAt(directory) >= SHOWN_RESOLUTION_MS) writeShown(directory, time)
        }
    }

    /** all bytes kept */
    fun totalBytes(): Long = synchronized(lock) { currentTotal() }

    /**
     * Drops the versions shown least recently until at most [budgetBytes] are kept
     *
     * @param keep the keys ([keyOf]) of versions that stay in any case
     * @return whether the budget is met
     */
    fun evict(budgetBytes: Long, keep: Set<String> = emptySet()): Boolean = synchronized(lock) {
        var current = currentTotal()
        if (current <= budgetBytes) return true
        // only when over the budget: this reads the time of every version
        val candidates = versions().filter { it.name !in keep }
            .map { Candidate(it, sizeOf(it), shownAt(it), readTime(it, LINKED_FILE)) }
            .sortedWith(compareBy({ it.shown }, { it.linked }))
        for ((directory, size) in candidates) {
            if (!directory.deleteRecursively()) {
                Timber.w { "Could not delete the kept file ${directory.name}" }
                continue
            }
            current -= size
            if (current <= budgetBytes) break
        }
        total = current
        current <= budgetBytes
    }

    /** drops every version of a file kept, after it was deleted on the server; a download that ends later is not kept */
    fun drop(id: String) = synchronized(lock) {
        dropped.getOrPut(root.absolutePath) { ConcurrentHashMap() }[id] = sequence.incrementAndGet()
        root.listFiles { file -> file.isDirectory && file.name.startsWith("$id@") }.orEmpty().forEach { version ->
            val size = sizeOf(version)
            if (version.deleteRecursively()) {
                total = total?.let { it - size }
            } else {
                Timber.w { "Could not delete the kept file ${version.name}" }
                // partly deleted: read the total from the disk again
                total = null
            }
        }
    }

    /** drops everything kept */
    fun clear() = synchronized(lock) {
        versions().forEach { if (!it.deleteRecursively()) Timber.w { "Could not delete the kept file ${it.name}" } }
        total = null
    }

    private data class Candidate(val directory: File, val size: Long, val shown: Long, val linked: Long)

    private fun currentTotal(): Long = total ?: versions().sumOf { sizeOf(it) }.also { total = it }

    /** @return the bytes dropped */
    private fun dropOlderVersions(id: String, key: String): Long =
        root.listFiles { file -> file.name.startsWith("$id@") && file.name != key }.orEmpty().sumOf { old ->
            val size = sizeOf(old)
            if (old.deleteRecursively()) size else 0L.also { Timber.w { "Could not delete the old version ${old.name}" } }
        }

    private fun versions(): List<File> =
        root.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }.orEmpty().toList()

    private fun sizeOf(directory: File): Long =
        directory.listFiles { file -> !file.name.startsWith(".") }.orEmpty().sumOf { it.length() }

    private fun shownAt(directory: File): Long = readTime(directory, SHOWN_FILE)

    private fun writeShown(directory: File, time: Long) = writeTime(directory, SHOWN_FILE, time)

    /** a time noted in the version's directory, 0 when there is none: it goes first */
    private fun readTime(directory: File, name: String): Long {
        val file = File(directory, name)
        if (!file.exists()) return 0
        return try {
            file.readText().trim().toLong()
        } catch (e: Exception) {
            Timber.w(e) { "Unreadable $name of ${directory.name}, it goes first" }
            0
        }
    }

    private fun writeTime(directory: File, name: String, time: Long) {
        try {
            File(directory, name).writeText(time.toString())
        } catch (e: IOException) {
            Timber.w(e) { "Could not note $name of ${directory.name}" }
        }
    }

    companion object {
        /** images up to this size are kept as they are, larger ones as a still of [ResourceVariant.THUMBNAIL_PX] */
        const val MAX_ORIGINAL_BYTES = 10L * 1000 * 1000

        private const val SHOWN_FILE = ".shown"
        private const val LINKED_FILE = ".linked"
        private const val INCOMING = ".incoming"
        private const val SHOWN_RESOLUTION_MS = 5 * 60_000L

        private val locks = ConcurrentHashMap<String, Any>()
        private val removed = ConcurrentHashMap.newKeySet<String>()

        /**
         * per directory, when files were deleted on the server, by id. An id can come back (a revert or an undo,
         * docs/stable-ids.md), so only downloads that began before the delete are refused.
         */
        private val dropped = ConcurrentHashMap<String, MutableMap<String, Long>>()

        /**
         * orders the starts of downloads ([incoming]) and the deletes ([drop]) in this process, unlike the wall clock,
         * which can go back; both are kept in memory only, like the downloads they compare
         */
        private val sequence = AtomicLong()

        /** when each file of [incoming] was made, by path, until [moveIn] takes it */
        private val starts = ConcurrentHashMap<String, Long>()

        /** the directory of a version; ids are at most 64 characters of `[0-9a-z-]` (docs/stable-ids.md) */
        fun keyOf(id: String, modtime: Date): String = "$id@${modtime.time}"

        /**
         * Deletes the directory of a scope that is gone for good (a removed server), so that a download that ends
         * afterwards does not bring it back
         */
        fun remove(root: File) {
            val path = root.absolutePath
            synchronized(locks.getOrPut(path) { Any() }) {
                removed += path
                if (!root.deleteRecursively()) Timber.w { "Could not delete all kept files in $root" }
            }
        }
    }
}
