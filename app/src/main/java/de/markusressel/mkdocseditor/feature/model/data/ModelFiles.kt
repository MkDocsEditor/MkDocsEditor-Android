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
 * page shows one, and outlive the process; Android may delete them when space runs low. Two wikis can have a file with
 * the same id, so everything here names the wiki too (`BoundWiki.key`).
 */
@Singleton
internal class ModelFiles(private val dir: File) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(File(context.cacheDir, "models"))

    /** the ETag of the stored model of [resourceId], null if there is none */
    @Synchronized
    fun etag(wiki: String, resourceId: String): String? = try {
        etagFile(wiki, resourceId).takeIf { it.exists() && modelFile(wiki, resourceId).exists() }?.readText()
    } catch (e: IOException) {
        null
    }

    @Synchronized
    fun read(wiki: String, resourceId: String): ByteArray? = try {
        modelFile(wiki, resourceId).takeIf { it.exists() }?.readBytes()
    } catch (e: IOException) {
        null
    }

    /** stores a model with its ETag; a model without one is never asked for again, so it is not stored */
    @Synchronized
    fun write(wiki: String, resourceId: String, bytes: ByteArray, etag: String?) {
        remove(wiki, resourceId)
        if (etag == null) return
        try {
            dir.mkdirs()
            val temporary = File(dir, "${name(wiki, resourceId)}.tmp")
            temporary.writeBytes(bytes)
            if (!temporary.renameTo(modelFile(wiki, resourceId))) return
            etagFile(wiki, resourceId).writeText(etag)
        } catch (e: IOException) {
            remove(wiki, resourceId)
            return
        }
        // the oldest go first
        dir.listFiles { file -> file.name.endsWith(".stl") }.orEmpty()
            .sortedByDescending { it.lastModified() }
            .drop(MAX_MODEL_FILES)
            .forEach { removeFiles(it.nameWithoutExtension) }
    }

    @Synchronized
    fun remove(wiki: String, resourceId: String) = removeFiles(name(wiki, resourceId))

    private fun removeFiles(name: String) {
        File(dir, "$name.stl").delete()
        File(dir, "$name.etag").delete()
    }

    private fun modelFile(wiki: String, resourceId: String) = File(dir, "${name(wiki, resourceId)}.stl")
    private fun etagFile(wiki: String, resourceId: String) = File(dir, "${name(wiki, resourceId)}.etag")

    /** an id as a file name */
    private fun name(wiki: String, resourceId: String) = "$wiki-$resourceId".replace(Regex("[^A-Za-z0-9_-]"), "_")
}
