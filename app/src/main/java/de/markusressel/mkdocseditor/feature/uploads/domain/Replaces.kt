package de.markusressel.mkdocseditor.feature.uploads.domain

import android.net.Uri
import androidx.annotation.StringRes
import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import com.squareup.moshi.JsonClass
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
import de.markusressel.mkdocseditor.feature.common.ui.userMessage
import de.markusressel.mkdocseditor.feature.editor.domain.UploadSource
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.uploads.data.AddedReplace
import de.markusressel.mkdocseditor.feature.uploads.data.PendingBlob
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteStore
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNoticeStore
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceTarget
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.data.base
import de.markusressel.mkdocseditor.feature.uploads.data.replacesOf
import de.markusressel.mkdocsrestclient.reservation.ReservationApi
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date
import java.util.UUID

/**
 * What replaces need of one server and account. None of it follows the selection, see [BoundWiki].
 */
internal class ReplaceWiki(
    val backend: BackendConfig,
    val owner: UploadOwner,
    val store: StagedUploadStore,
    val deletes: QueuedDeleteStore,
    val notices: ReplaceNoticeStore,
    val server: QueuedDeleteApi,
    val reservations: ReservationApi,
    /** the file of this version kept on the device, null if it is not */
    val keptFile: (id: String, modtime: Date, name: String) -> File?,
) {
    /** the staged versions that go in the place of this file, see [replacesOf] */
    suspend fun replacesOf(resourceId: String): List<StagedUpload> = withContext(Dispatchers.IO) { store.ofOwner(owner).replacesOf(resourceId) }
}

/**
 * The version of a file the user saw when tapping "Replace". The user looks for the new version in another app then, and
 * the file may change or move meanwhile, or the user may select another wiki: the replace is still about this one.
 *
 * @param path where the user knew the file, relative to the docs folder
 * @param sha256 the hash of the version the new one replaces, null while not known
 * @param staged set when the page showed a version of the user that had not reached the server: [sha256] is its base
 */
@JsonClass(generateAdapter = true)
internal data class ReplacedVersion(
    val owner: UploadOwner,
    val id: String,
    val name: String,
    val path: String,
    val modtime: Long,
    val size: Long,
    val sha256: String? = null,
    val staged: StagedVersion? = null,
)

@JsonClass(generateAdapter = true)
internal data class StagedVersion(val sha256: String, val size: Long)

/** How [ReplaceFile] ended */
internal sealed interface ReplaceResult {
    /** the new version goes to the server in the background */
    data object Staged : ReplaceResult

    /** the chosen file is the version the server has: nothing to do */
    data object Unchanged : ReplaceResult

    data class Failed(@param:StringRes val message: Int) : ReplaceResult
}

private class ReplaceFailure(@StringRes val messageId: Int) : Exception()

/**
 * Stages a new version of an existing file (docs/offline-resources.md section 14 in the backend), online and offline
 * alike. The base is the version the user saw when tapping "Replace": that of a replace staged before, which has not
 * reached the server yet, else the hash of the file kept on the device, else the hash of the version on the server, if
 * that is still the version the user saw. Without any of them (offline, and the file not on the device) it refuses. The
 * links stay as they are, and the bytes go as they are: a new version of a photo is not scaled down.
 */
internal class ReplaceFile(
    private val source: UploadSource,
    /** the largest file the server takes, null if it does not say */
    private val maxUploadBytes: suspend (BackendConfig) -> Long?,
    /** a new file waits for a registration */
    private val onStaged: suspend () -> Unit,
    private val newReservationId: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * The version the user sees now. Fast, so the file app opens at once; its hash may follow, see [withKeptHash].
     *
     * @param wiki the one of the page that shows the file, also when another one is selected
     */
    suspend fun shown(wiki: ReplaceWiki, resource: ResourceData, path: String): ReplacedVersion {
        val earlier = wiki.replacesOf(resource.id)
        return ReplacedVersion(
            owner = wiki.owner,
            id = resource.id,
            name = resource.name,
            path = path,
            modtime = resource.modtime.time,
            size = resource.filesize,
            sha256 = earlier.base(),
            staged = earlier.lastOrNull()?.let { StagedVersion(it.sha256, it.size) },
        )
    }

    /** Hashes the kept file of the version, which may be dropped until the user chose the new one */
    suspend fun withKeptHash(wiki: ReplaceWiki, version: ReplacedVersion): ReplacedVersion {
        if (version.sha256 != null) return version
        return version.copy(sha256 = wiki.keptHashOf(version))
    }

    /** @param wiki the one of the page. Android may have ended the app since the tap, and the page may open in another one now. */
    suspend operator fun invoke(wiki: ReplaceWiki, version: ReplacedVersion, uri: Uri): ReplaceResult {
        // never into another wiki, where the same id is another file
        if (wiki.owner != version.owner) return ReplaceResult.Failed(R.string.replace_other_wiki)
        return try {
            replace(wiki, version, uri)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ReplaceFailure) {
            ReplaceResult.Failed(e.messageId)
        } catch (e: Exception) {
            Timber.e(e) { "Could not replace ${version.id}" }
            ReplaceResult.Failed(e.userMessage())
        }
    }

    /** @param earlier the versions staged before that the new one takes the place of */
    private class Plan(val earlier: List<StagedUpload>, val base: String)

    private suspend fun replace(wiki: ReplaceWiki, version: ReplacedVersion, uri: Uri): ReplaceResult {
        var plan = planOf(wiki, version)
        val limit = maxUploadBytes(wiki.backend)
        if (limit != null) {
            withContext(Dispatchers.IO) { source.size(uri) }?.let { if (it > limit) throw ReplaceFailure(R.string.upload_too_large) }
        }
        val bytes: PendingBlob = withContext(Dispatchers.IO) { source.open(uri).use { wiki.store.write(it) } }
        try {
            if (bytes.blob.size == 0L) throw ReplaceFailure(R.string.upload_empty_file)
            if (limit != null && bytes.blob.size > limit) throw ReplaceFailure(R.string.upload_too_large)
            while (true) {
                if (bytes.blob.sha256 == plan.base && plan.earlier.isEmpty()) return ReplaceResult.Unchanged
                val upload = uploadOf(version, bytes, plan)
                val added = withContext(Dispatchers.IO) {
                    wiki.store.addReplace(upload, bytes, plan.earlier) {
                        // the user wants the file again: an earlier delete that still waits is given up
                        wiki.deletes.ofOwner(wiki.owner).filter { it.resourceId == version.id }.forEach(wiki.deletes::remove)
                    }
                }
                if (added == AddedReplace.Added) break
                // the earlier version reached the server, or was given up, while the new one was read
                plan = planOf(wiki, plan.earlier.lastOrNull()?.let { version.copy(sha256 = plan.base, staged = StagedVersion(it.sha256, it.size)) } ?: version)
            }
        } finally {
            // nothing to drop once it is staged
            bytes.discard()
        }
        withContext(Dispatchers.IO) { source.onStaged(uri) }
        onStaged()
        // the new version replaces the ones staged before, the server need not wait for them
        plan.earlier.forEach { wiki.reservations.tryCancel(it.reservationId) }
        return ReplaceResult.Staged
    }

    private fun uploadOf(version: ReplacedVersion, bytes: PendingBlob, plan: Plan) = StagedUpload(
        reservationId = newReservationId(),
        owner = version.owner,
        path = version.path,
        sha256 = bytes.blob.sha256,
        size = bytes.blob.size,
        // the server decides by the name, which stays
        mimeType = StageFilesUseCase.mimeTypeOf(version.name, null),
        replace = ReplaceTarget(version.id, plan.base),
        // the copy next to the file the earlier version was to clear away has no use with this one either
        supersedes = plan.earlier.firstNotNullOfOrNull { it.supersedes },
        createdAt = clock(),
    )

    private suspend fun planOf(wiki: ReplaceWiki, version: ReplacedVersion): Plan {
        val earlier = wiki.replacesOf(version.id)
        val base = earlier.base()
            ?: version.staged?.let { staged -> version.sha256?.let { baseAfter(wiki, version.id, staged, it) } }
            ?: version.sha256
            ?: wiki.keptHashOf(version)
            ?: serverHashOf(wiki, version)
        return Plan(earlier, base)
    }

    /**
     * The user saw the version [staged], which is not staged any more. If it is on the server, the new one builds on it.
     * Else it was given up, or someone was faster: the base it had stays, and the server keeps both if it has to.
     */
    private suspend fun baseAfter(wiki: ReplaceWiki, id: String, staged: StagedVersion, base: String): String {
        val current = wiki.server.resource(id).fold(success = { it }, failure = { error ->
            Timber.w(error) { "Could not ask for the version of $id on the server" }
            return base
        })
        if (current.filesize != staged.size) return base
        return wiki.server.sha256(id).fold(
            success = { if (it.sha256 == staged.sha256) staged.sha256 else base },
            failure = { error ->
                Timber.w(error) { "Could not hash the version of $id on the server" }
                base
            },
        )
    }

    private suspend fun ReplaceWiki.keptHashOf(version: ReplacedVersion): String? = withContext(Dispatchers.IO) {
        keptFile(version.id, Date(version.modtime), version.name)?.let { file ->
            try {
                file.inputStream().use(::sha256Of)
            } catch (e: Exception) {
                Timber.w(e) { "Could not hash the kept file of ${version.id}" }
                null
            }
        }
    }

    /** the hash of what the server has now, but only if it is the version the user saw */
    private suspend fun serverHashOf(wiki: ReplaceWiki, version: ReplacedVersion): String {
        checkVersion(version, wiki.server.resource(version.id))
        val hashed = wiki.server.sha256(version.id).fold(success = { it }, failure = { throw failureOf(it) })
        checkVersion(version, wiki.server.resource(version.id))
        return hashed.sha256
    }

    private fun checkVersion(seen: ReplacedVersion, answer: Result<ResourceModel, FuelError>) {
        val current = answer.fold(success = { it }, failure = { throw failureOf(it) })
        if (current.modtime.time != seen.modtime || current.filesize != seen.size) {
            throw ReplaceFailure(R.string.replace_changed_meanwhile)
        }
    }

    private fun failureOf(error: FuelError) = ReplaceFailure(versionFailure(error))
}

/** why a version on the server could not be read */
@StringRes
internal fun versionFailure(error: FuelError): Int {
    Timber.w(error) { "Could not read a version of a file on the server" }
    return if (error.response.statusCode <= 0) R.string.replace_needs_connection else error.userMessage()
}
