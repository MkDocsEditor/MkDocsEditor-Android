package de.markusressel.mkdocseditor.feature.model.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** how many rendered models stay on disk */
private const val MAX_MODEL_FILES = 5

/**
 * The models the server rendered, as STL files in the cache with their ETag beside them. They cost no memory until a
 * page shows one, and outlive the process; Android may delete them when space runs low.
 */
@Singleton
internal class ModelFiles(private val dir: File) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(File(context.cacheDir, "models"))

    /** the ETag of the stored model of [resourceId], null if there is none */
    @Synchronized
    fun etag(resourceId: String): String? = try {
        etagFile(resourceId).takeIf { it.exists() && modelFile(resourceId).exists() }?.readText()
    } catch (e: IOException) {
        null
    }

    @Synchronized
    fun read(resourceId: String): ByteArray? = try {
        modelFile(resourceId).takeIf { it.exists() }?.readBytes()
    } catch (e: IOException) {
        null
    }

    /** stores a model with its ETag; a model without one is never asked for again, so it is not stored */
    @Synchronized
    fun write(resourceId: String, bytes: ByteArray, etag: String?) {
        remove(resourceId)
        if (etag == null) return
        try {
            dir.mkdirs()
            val temporary = File(dir, "${name(resourceId)}.tmp")
            temporary.writeBytes(bytes)
            if (!temporary.renameTo(modelFile(resourceId))) return
            etagFile(resourceId).writeText(etag)
        } catch (e: IOException) {
            remove(resourceId)
            return
        }
        // the oldest go first
        dir.listFiles { file -> file.name.endsWith(".stl") }.orEmpty()
            .sortedByDescending { it.lastModified() }
            .drop(MAX_MODEL_FILES)
            .forEach { removeFiles(it.nameWithoutExtension) }
    }

    @Synchronized
    fun remove(resourceId: String) = removeFiles(name(resourceId))

    private fun removeFiles(name: String) {
        File(dir, "$name.stl").delete()
        File(dir, "$name.etag").delete()
    }

    private fun modelFile(resourceId: String) = File(dir, "${name(resourceId)}.stl")
    private fun etagFile(resourceId: String) = File(dir, "${name(resourceId)}.etag")

    /** an id as a file name */
    private fun name(resourceId: String) = resourceId.replace(Regex("[^A-Za-z0-9_-]"), "_")
}
