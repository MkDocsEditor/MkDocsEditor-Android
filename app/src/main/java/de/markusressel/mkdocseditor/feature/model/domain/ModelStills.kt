package de.markusressel.mkdocseditor.feature.model.domain

import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.model.data.ModelCache
import de.markusressel.mkdocseditor.feature.resource.domain.version
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.storage.ResourceFiles
import de.markusressel.mkdocseditor.storage.ResourceVariant
import de.markusressel.mkdocsrestclient.CachedDownload
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/** the edge of the still of a 3D model in the preview, as in the web client */
private const val MODEL_STILL_SIZE_PX = ResourceVariant.STILL_PX

/** how long the preview waits for a still before it shows the tile; the still shows with the next render */
internal const val MODEL_STILL_TIMEOUT_MS = 4_000L

/** a still that failed is not asked for again for this long */
internal const val MODEL_STILL_RETRY_MS = 60_000L

/**
 * The PNG stills of 3D models for the preview of one screen, rendered by the server. The preview asks for them on
 * every render, so a still is loaded once at a time, and a failure waits [MODEL_STILL_RETRY_MS]. A still is loaded
 * again for a new revision of the model; from a server without revisions, the still of an OpenSCAD file is checked
 * with the server once per screen. [close] ends the loads when the screen goes away.
 *
 * Stills are also kept on the device ([ResourceStore]), where prefetch puts them too. The still of an .stl file kept
 * for its version is used without asking the server; that of an OpenSCAD file only offline, because the files it
 * includes can change it.
 */
internal class ModelStills(
    /** the stills of the wiki selected now, null without one. A still that loads stays with the wiki it was asked for. */
    private val source: suspend () -> Source?,
    private val cache: ModelCache,
    private val scope: CoroutineScope,
    private val now: () -> Long,
) {
    /**
     * The stills of one wiki
     *
     * @param wiki names it in [cache], see `BoundWiki.key`
     * @param readKept the still kept on the device for this version of the file
     * @param keep keeps a still on the device
     */
    class Source(
        val wiki: String,
        val client: IMkDocsRestClient,
        val readKept: (ResourceData) -> ByteArray? = { null },
        val keep: (ResourceData, ByteArray) -> Unit = { _, _ -> },
    )

    @Inject
    constructor(wikis: BoundWikis, cache: ModelCache) : this(cache, { wikis.current() })

    /** @param wiki the wiki of the models, null without one */
    constructor(cache: ModelCache, wiki: suspend () -> BoundWiki?) : this(
        source = { wiki()?.let { sourceOf(it.key, it.client, it.files) } },
        cache, CoroutineScope(SupervisorJob() + Dispatchers.IO), System::currentTimeMillis,
    )

    /** the OpenSCAD files whose still the server confirmed on this screen */
    private val checked = ConcurrentHashMap.newKeySet<String>()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val loading = ConcurrentHashMap<String, Deferred<ByteArray?>>()

    /**
     * @return the still, or null when there is none (rendering off, a failed render, offline) or it takes longer than
     * [timeoutMs]
     */
    suspend fun get(resource: ResourceData, timeoutMs: Long = MODEL_STILL_TIMEOUT_MS): ByteArray? {
        val source = source() ?: return null
        // the revision of the server changes with the model; without one, an OpenSCAD file also changes with the files
        // it includes, which only the server can tell
        val checkWithServer = resource.modelRevision == null && isOpenScad(resource.name)
        val key = "${source.wiki}/${resource.id}@${resource.version()}"
        val cached = cache.stills[key]
        if (cached != null && (!checkWithServer || key in checked)) return cached.bytes
        if (cached == null && !isOpenScad(resource.name)) {
            source.keptStill(resource)?.let { kept ->
                cache.stills[key] = CachedDownload(kept, etag = null)
                return kept
            }
        }
        failedAt[key]?.let { if (now() - it < MODEL_STILL_RETRY_MS) return cached?.bytes }

        val load = loading.computeIfAbsent(key) {
            scope.async(start = CoroutineStart.LAZY) { load(source, resource, key) }.also { load ->
                load.invokeOnCompletion { loading.remove(key, load) }
            }
        }
        load.start()
        // until the load ends, the last still
        val finished = withTimeoutOrNull(timeoutMs) { load.await() to true } ?: return cached?.bytes
        return finished.first
    }

    private suspend fun load(source: Source, resource: ResourceData, key: String): ByteArray? {
        val cached = cache.stills[key]
        return source.client.getResourceThumbnail(resource.id, MODEL_STILL_SIZE_PX, cached).fold(
            success = { still ->
                if (cache.stills[key]?.bytes?.contentEquals(still.bytes) != true) source.keepStill(resource, still.bytes)
                cache.stills[key] = still
                checked += key
                failedAt.remove(key)
                still.bytes
            },
            failure = { e ->
                Timber.w(e, "Could not load the still of a model")
                // right after signing in the still is there, without the wait
                if (e.response.statusCode != 401 && e.response.statusCode != 403) failedAt[key] = now()
                // offline the last still is better than none; an answer of the server replaces it
                if (e.response.statusCode == -1) cached?.bytes ?: source.keptStill(resource) else null.also { cache.stills.remove(key) }
            },
        )
    }

    private fun Source.keptStill(resource: ResourceData): ByteArray? = try {
        readKept(resource)
    } catch (e: Exception) {
        Timber.w(e, "Could not read the kept still of a model")
        null
    }

    private fun Source.keepStill(resource: ResourceData, bytes: ByteArray) = try {
        keep(resource, bytes)
    } catch (e: Exception) {
        Timber.w(e, "Could not keep the still of a model")
    }

    fun close() = scope.cancel()

    internal companion object {
        private val STILL = ResourceVariant.Still(MODEL_STILL_SIZE_PX)

        fun sourceOf(wiki: String, client: IMkDocsRestClient, files: ResourceFiles) = Source(
            wiki = wiki,
            client = client,
            readKept = { resource ->
                files.file(resource.id, resource.modtime, STILL).takeIf { it.isFile }?.readBytes()
                    ?.also { files.markShown(resource.id, resource.modtime) }
            },
            keep = { resource, bytes -> files.write(resource.id, resource.modtime, STILL, bytes, shown = System.currentTimeMillis()) },
        )
    }
}
