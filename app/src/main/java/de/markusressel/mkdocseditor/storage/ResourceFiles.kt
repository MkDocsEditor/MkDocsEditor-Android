package de.markusressel.mkdocseditor.storage

import com.github.ajalt.timberkt.Timber
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Date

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
 * `<id>@<modtime>`, so a file that changed on the server is never taken for the new version; writing a version drops
 * the older ones.
 *
 * Above the budget the files shown least recently go first. The time a file was last shown is kept in a file of its
 * own in the version's directory, because Android does not keep access times reliably.
 *
 * @param root the directory of this scope
 * @param budgetBytes how much may be kept, null for no limit
 */
class ResourceFiles(
    val root: File,
    private val budgetBytes: () -> Long?,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    /** the file of a version, which need not exist */
    fun file(id: String, modtime: Date, variant: ResourceVariant): File =
        File(File(root, keyOf(id, modtime)), variant.fileName)

    /** whether a version of a file is kept */
    fun has(id: String, modtime: Date, variant: ResourceVariant): Boolean = file(id, modtime, variant).isFile

    /**
     * Keeps a version of a file, replacing it at once, so a kill while writing never leaves half a file behind. Older
     * versions of the file go, and above the budget the files shown least recently.
     *
     * @param keep versions that must stay while making room, see [evict]
     */
    fun write(id: String, modtime: Date, variant: ResourceVariant, data: ByteArray, keep: Set<String> = emptySet()): File =
        put(id, modtime, variant, keep) { temporary -> temporary.writeBytes(data) }

    /** as [write], from a file */
    fun copy(id: String, modtime: Date, variant: ResourceVariant, source: File, keep: Set<String> = emptySet()): File =
        put(id, modtime, variant, keep) { temporary ->
            Files.copy(source.toPath(), temporary.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

    private fun put(id: String, modtime: Date, variant: ResourceVariant, keep: Set<String>, fill: (File) -> Unit): File {
        val key = keyOf(id, modtime)
        val target = file(id, modtime, variant)
        synchronized(lock) {
            target.parentFile?.mkdirs()
            val temporary = File(target.parentFile, ".${target.name}.tmp")
            fill(temporary)
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            if (!File(target.parentFile, SHOWN_FILE).exists()) writeShown(target.parentFile!!, now())
            dropOlderVersions(id, key)
            budgetBytes()?.let { evict(it, keep + key) }
        }
        return target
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
    fun totalBytes(): Long = synchronized(lock) { versions().sumOf { sizeOf(it) } }

    /**
     * Drops the versions shown least recently until at most [budgetBytes] are kept
     *
     * @param keep the keys ([keyOf]) of versions that stay in any case
     * @return whether the budget is met
     */
    fun evict(budgetBytes: Long, keep: Set<String> = emptySet()): Boolean = synchronized(lock) {
        val versions = versions().map { Triple(it, sizeOf(it), shownAt(it)) }
        var total = versions.sumOf { it.second }
        if (total <= budgetBytes) return true
        for ((directory, size, _) in versions.filter { it.first.name !in keep }.sortedBy { it.third }) {
            if (!directory.deleteRecursively()) Timber.w { "Could not delete the kept file ${directory.name}" }
            total -= size
            if (total <= budgetBytes) break
        }
        total <= budgetBytes
    }

    /** drops everything kept */
    fun clear() = synchronized(lock) {
        if (!root.deleteRecursively()) Timber.w { "Could not delete all kept files in $root" }
    }

    private fun dropOlderVersions(id: String, key: String) {
        root.listFiles { file -> file.name.startsWith("$id@") && file.name != key }
            ?.forEach { if (!it.deleteRecursively()) Timber.w { "Could not delete the old version ${it.name}" } }
    }

    private fun versions(): List<File> = root.listFiles { file -> file.isDirectory }.orEmpty().toList()

    private fun sizeOf(directory: File): Long =
        directory.listFiles { file -> file.name != SHOWN_FILE }.orEmpty().sumOf { it.length() }

    private fun shownAt(directory: File): Long {
        val file = File(directory, SHOWN_FILE)
        if (!file.exists()) return 0
        return try {
            file.readText().trim().toLong()
        } catch (e: Exception) {
            Timber.w(e) { "Unreadable time of ${directory.name}, it goes first" }
            0
        }
    }

    private fun writeShown(directory: File, time: Long) {
        try {
            File(directory, SHOWN_FILE).writeText(time.toString())
        } catch (e: IOException) {
            Timber.w(e) { "Could not note when ${directory.name} was shown" }
        }
    }

    companion object {
        /** images up to this size are kept as they are, larger ones as a still of [ResourceVariant.THUMBNAIL_PX] */
        const val MAX_ORIGINAL_BYTES = 10L * 1000 * 1000

        private const val SHOWN_FILE = ".shown"
        private const val SHOWN_RESOLUTION_MS = 5 * 60_000L

        /** the directory of a version; ids are at most 64 characters of `[0-9a-z-]` (docs/stable-ids.md) */
        fun keyOf(id: String, modtime: Date): String = "$id@${modtime.time}"
    }
}
