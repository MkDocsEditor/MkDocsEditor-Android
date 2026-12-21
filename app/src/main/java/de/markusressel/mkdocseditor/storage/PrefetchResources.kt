package de.markusressel.mkdocseditor.storage

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocsrestclient.reference.LinkedResourceModel
import kotlinx.coroutines.CancellationException

/** How a prefetch run ended */
enum class PrefetchOutcome {
    /** every file that fits is on the device */
    Complete,

    /** the budget is used up by the files of newer pages */
    Full,

    /** some downloads failed; worth another try later */
    SomeFailed,

    /** nothing to do: prefetch is off, nobody is signed in, the server can't list the files, or another server or
     * account was selected meanwhile */
    Skipped,
}

/**
 * Downloads the files pages link to into the [ResourceFiles] of one server and account, those of the most recently
 * changed pages first (docs/offline-resources.md section 18 in the backend):
 *
 * - images up to [ResourceFiles.MAX_ORIGINAL_BYTES] as they are, larger ones as a still of
 *   [ResourceVariant.THUMBNAIL_PX] (the original loads when it is opened);
 * - 3D models as their still;
 * - other kinds only with [allKinds].
 *
 * The files of newer pages stay while making room; above the budget, the files shown least recently go first. A file
 * larger than the whole budget is left out. Prefetched files do not count as shown; among them, those of the pages
 * changed longest ago go first. A download that is shorter or longer than the server's size is not kept.
 *
 * @param downloadOriginal writes the file as it is into the given file, as it arrives; throws when it fails
 * @param downloadStill a still the server renders, with its edge in pixels; throws when it fails
 * @param stillSelected false once another server or account is selected: the files would land in the wrong place
 */
class PrefetchResources(
    private val files: ResourceFiles,
    private val budget: ResourceBudget,
    private val allKinds: Boolean,
    private val downloadOriginal: suspend (LinkedResourceModel, target: java.io.File) -> Unit,
    private val downloadStill: suspend (LinkedResourceModel, sizePx: Int) -> ByteArray,
    private val stillSelected: () -> Boolean,
) {
    suspend fun run(resources: List<LinkedResourceModel>): PrefetchOutcome {
        if (!budget.prefetch) return PrefetchOutcome.Skipped
        val limit = budget.bytes
        // the budget may be smaller than when these files were kept
        if (limit != null && !files.evict(limit)) Timber.w { "The kept files are above the budget" }
        var total = files.totalBytes()
        val keep = mutableSetOf<String>()
        var failures = 0
        var failuresInARow = 0
        for (resource in resources) {
            val variant = variantOf(resource) ?: continue
            val key = ResourceFiles.keyOf(resource.id, resource.modtime)
            if (files.has(resource.id, resource.modtime, variant)) {
                keep += key
                continue
            }
            // a still is small, its size is known after the download
            val expected = if (variant is ResourceVariant.Original) resource.filesize else 0L
            // it would push out everything else, and still not fit
            if (limit != null && expected > limit) continue
            if (limit != null && total + expected > limit) {
                if (!files.evict(limit - expected, keep)) return PrefetchOutcome.Full
                total = files.totalBytes()
            }
            if (!stillSelected()) return PrefetchOutcome.Skipped
            val incoming = files.incoming()
            try {
                when (variant) {
                    is ResourceVariant.Original -> downloadOriginal(resource, incoming)
                    is ResourceVariant.Still -> incoming.writeBytes(downloadStill(resource, variant.sizePx))
                }
                failuresInARow = 0
                // complete, as the server announced it, but not the size of the list: the file changed since, and
                // this is not the version of the list. The next run takes the new one.
                if (variant is ResourceVariant.Original && incoming.length() != resource.filesize) {
                    Timber.i { "${resource.path ?: resource.id} changed on the server meanwhile, not kept" }
                    continue
                }
                if (!stillSelected()) return PrefetchOutcome.Skipped
                keep += key
                files.moveIn(
                    resource.id, resource.modtime, variant, incoming,
                    shown = null, keep = keep, linkedAt = resource.lastPageModtime?.time,
                ) ?: if (files.isRemoved) return PrefetchOutcome.Skipped else continue
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e) { "Could not prefetch ${resource.path ?: resource.id}" }
                failures++
                // offline, or the server is gone: the rest would fail too
                if (++failuresInARow >= MAX_FAILURES_IN_A_ROW) return PrefetchOutcome.SomeFailed
                continue
            } finally {
                if (incoming.exists() && !incoming.delete()) Timber.w { "Could not delete the download ${incoming.name}" }
            }
            total = files.totalBytes()
            if (limit != null && total > limit) return PrefetchOutcome.Full
        }
        return if (failures > 0) PrefetchOutcome.SomeFailed else PrefetchOutcome.Complete
    }

    private fun variantOf(resource: LinkedResourceModel): ResourceVariant? = when {
        resource.model -> if (resource.thumbnail) ResourceVariant.Still(ResourceVariant.STILL_PX) else null
        resource.kind == KIND_IMAGE && resource.filesize <= ResourceFiles.MAX_ORIGINAL_BYTES -> ResourceVariant.Original(resource.name)
        resource.kind == KIND_IMAGE -> if (resource.thumbnail) ResourceVariant.Still(ResourceVariant.THUMBNAIL_PX) else null
        allKinds -> ResourceVariant.Original(resource.name)
        else -> null
    }

    companion object {
        private const val KIND_IMAGE = "image"
        internal const val MAX_FAILURES_IN_A_ROW = 3
    }
}

/**
 * One run of prefetch: reads the list of the server and hands it to [prefetch]
 *
 * @param list `GET /references/resources/`
 */
internal suspend fun prefetchFrom(
    budget: ResourceBudget,
    list: suspend () -> com.github.kittinunf.result.Result<List<LinkedResourceModel>, com.github.kittinunf.fuel.core.FuelError>,
    prefetch: suspend (List<LinkedResourceModel>) -> PrefetchOutcome,
): PrefetchOutcome {
    if (!budget.prefetch) return PrefetchOutcome.Skipped
    val resources = list().fold(
        success = { it },
        failure = { error ->
            when (error.response.statusCode) {
                // not signed in, or a server without the list
                401, 403, 404 -> return PrefetchOutcome.Skipped
                else -> throw error
            }
        },
    )
    return prefetch(resources)
}
