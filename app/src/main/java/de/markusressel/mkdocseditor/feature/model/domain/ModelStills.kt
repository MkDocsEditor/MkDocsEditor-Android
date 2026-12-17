package de.markusressel.mkdocseditor.feature.model.domain

import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.model.data.ModelCache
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
private const val MODEL_STILL_SIZE_PX = 256

/** how long the preview waits for a still before it shows the tile; the still shows with the next render */
internal const val MODEL_STILL_TIMEOUT_MS = 4_000L

/** a still that failed is not asked for again for this long */
internal const val MODEL_STILL_RETRY_MS = 60_000L

/**
 * The PNG stills of 3D models for the preview of one screen, rendered by the server. The preview asks for them on
 * every render, so a still is loaded once at a time, a failure waits [MODEL_STILL_RETRY_MS], and the still of an
 * OpenSCAD file is checked with the server once per screen. [close] ends the loads when the screen goes away.
 */
internal class ModelStills(
    private val restClient: IMkDocsRestClient,
    private val cache: ModelCache,
    private val scope: CoroutineScope,
    private val now: () -> Long,
) {
    @Inject
    constructor(restClient: IMkDocsRestClient, cache: ModelCache) :
        this(restClient, cache, CoroutineScope(SupervisorJob() + Dispatchers.IO), System::currentTimeMillis)

    /** the OpenSCAD files whose still the server confirmed on this screen */
    private val checked = ConcurrentHashMap.newKeySet<String>()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val loading = ConcurrentHashMap<String, Deferred<ByteArray?>>()

    /**
     * @return the still, or null when there is none (rendering off, a failed render, offline) or it takes longer than
     * [timeoutMs]
     */
    suspend fun get(resource: ResourceData, timeoutMs: Long = MODEL_STILL_TIMEOUT_MS): ByteArray? {
        val openScad = isOpenScad(resource.name)
        // an .stl changes only with the file
        val key = if (openScad) resource.id else "${resource.id}@${resource.modtime.time}"
        val cached = cache.stills[key]
        if (cached != null && (!openScad || key in checked)) return cached.bytes
        failedAt[key]?.let { if (now() - it < MODEL_STILL_RETRY_MS) return cached?.bytes }

        val load = loading.computeIfAbsent(key) {
            scope.async(start = CoroutineStart.LAZY) { load(resource, key) }.also { load ->
                load.invokeOnCompletion { loading.remove(key, load) }
            }
        }
        load.start()
        // until the load ends, the last still
        val finished = withTimeoutOrNull(timeoutMs) { load.await() to true } ?: return cached?.bytes
        return finished.first
    }

    private suspend fun load(resource: ResourceData, key: String): ByteArray? {
        val cached = cache.stills[key]
        return restClient.getResourceThumbnail(resource.id, MODEL_STILL_SIZE_PX, cached).fold(
            success = { still ->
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
                if (e.response.statusCode == -1) cached?.bytes else null.also { cache.stills.remove(key) }
            },
        )
    }

    fun close() = scope.cancel()
}
