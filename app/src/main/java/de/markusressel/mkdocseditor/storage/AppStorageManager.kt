package de.markusressel.mkdocseditor.storage

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import android.content.Context
import java.nio.file.Path
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeBytes

/**
 * Manages all files within the internal app storage
 */
@Singleton
class AppStorageManager @Inject constructor(
    private val context: Context,
) {

    /**
     * Checks if a file exists within local app storage
     *
     * @param id a unique id of the file
     * @param name the name of the file
     */
    fun exists(id: String, name: String): Boolean {
        return getFile(id, name).exists()
    }

    /**
     * Get a file by name
     *
     * @param id a unique id of the file
     * @param name the name of the file
     */
    fun getFile(id: String, name: String): Path {
        return Path(context.filesDir.absolutePath, "resources", id, name)
    }

    /**
     * Write data to a file
     *
     * @param id a unique id of the file
     * @param name the name of the file
     * @param data the data to write
     * @param override whether to override an existing file
     * @return the path to the file
     * @throws FileAlreadyExistsException if the file already exists and override is false
     */
    fun writeToFile(id: String, name: String, data: ByteArray, override: Boolean = false): Path {
        val path = getFile(id, name)
        if (path.exists() && override.not()) throw FileAlreadyExistsException(path.toFile())
        path.parent?.createDirectories()
        // a new version replaces the file at once, so a kill while writing never leaves half a file behind
        val temporary = path.resolveSibling(".${path.fileName}.tmp")
        temporary.writeBytes(data)
        Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return path
    }

    /**
     * Copies a file into the storage, replacing the one that is there
     *
     * @return the path to the file
     */
    fun copyToFile(id: String, name: String, source: java.io.File): Path {
        val path = getFile(id, name)
        path.parent?.createDirectories()
        val temporary = path.resolveSibling(".${path.fileName}.tmp")
        Files.copy(source.toPath(), temporary, StandardCopyOption.REPLACE_EXISTING)
        Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return path
    }

}
