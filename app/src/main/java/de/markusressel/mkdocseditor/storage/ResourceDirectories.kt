package de.markusressel.mkdocseditor.storage

import com.github.ajalt.timberkt.Timber
import java.io.File

/**
 * Where the kept files of each server scope live in the app's files: `resource-files` for the existing storage,
 * `resource-files-<directory>` for the others, next to the scope's database and local copies
 *
 * @param existing the name of the scope directory of the existing storage
 */
class ResourceDirectories(private val filesDir: File, private val existing: String) {

    fun of(directory: String): File =
        File(filesDir, if (directory == existing) RESOURCES else "$RESOURCES_PREFIX$directory")

    /** a removed server's files: gone, and no download that ends afterwards brings them back */
    fun forget(directory: String) = ResourceFiles.remove(of(directory))

    /**
     * At the start: drops the files of scopes no server uses, the folder of all servers together from before files
     * were kept per server (only a cache), and downloads a kill interrupted
     *
     * @param used the scope directories still in use
     */
    fun deleteUnused(used: Set<String>, now: Long = System.currentTimeMillis()) {
        delete(File(filesDir, LEGACY_RESOURCES))
        filesDir.listFiles { file -> file.name.startsWith(RESOURCES_PREFIX) }
            ?.filter { it.name.removePrefix(RESOURCES_PREFIX) !in used }
            ?.forEach(::delete)
        // old enough that no download of this start writes them
        val staleBefore = now - STALE_DOWNLOAD_MS
        used.forEach { directory ->
            File(of(directory), INCOMING).listFiles { file -> file.lastModified() < staleBefore }?.forEach(::delete)
        }
    }

    private fun delete(file: File) {
        if (file.exists() && !file.deleteRecursively()) Timber.w { "Could not delete $file" }
    }

    private companion object {
        const val RESOURCES = "resource-files"
        const val RESOURCES_PREFIX = "resource-files-"
        const val LEGACY_RESOURCES = "resources"
        const val INCOMING = ".incoming"
        const val STALE_DOWNLOAD_MS = 24 * 60 * 60_000L
    }
}
