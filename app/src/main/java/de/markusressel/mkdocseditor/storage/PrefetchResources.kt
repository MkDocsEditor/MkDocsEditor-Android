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
 * The files of newer pages stay while making room; above the budget, the files shown least recently go first.
 *
 * @param downloadOriginal the file as it is; throws when it fails
 * @param downloadStill a still the server renders, with its edge in pixels; throws when it fails
 * @param stillSelected false once another server or account is selected: the files would land in the wrong place
 */
class PrefetchResources(
    private val files: ResourceFiles,
    private val budget: ResourceBudget,
    private val allKinds: Boolean,
    private val downloadOriginal: suspend (LinkedResourceModel) -> ByteArray,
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
            if (limit != null && total + expected > limit) {
                if (expected > limit || !files.evict(limit - expected, keep)) return PrefetchOutcome.Full
                total = files.totalBytes()
            }
            if (!stillSelected()) return PrefetchOutcome.Skipped
            val bytes = try {
                when (variant) {
                    is ResourceVariant.Original -> downloadOriginal(resource)
                    is ResourceVariant.Still -> downloadStill(resource, variant.sizePx)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e) { "Could not prefetch ${resource.path ?: resource.id}" }
                failures++
                // offline, or the server is gone: the rest would fail too
                if (++failuresInARow >= MAX_FAILURES_IN_A_ROW) return PrefetchOutcome.SomeFailed
                continue
            }
            failuresInARow = 0
            if (!stillSelected()) return PrefetchOutcome.Skipped
            keep += key
            files.write(resource.id, resource.modtime, variant, bytes, keep)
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
