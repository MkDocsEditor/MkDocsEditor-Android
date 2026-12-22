package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNotice
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNoticeKind
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceTarget
import de.markusressel.mkdocseditor.feature.uploads.data.ServerVersion
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.Superseded
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.data.replacesOf
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import de.markusressel.mkdocsrestclient.reservation.ReservationRequestModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.UUID

/**
 * A replace reached the server. Whether it replaced the file goes by the id it landed on, never by its path: the same
 * id is the file replaced; another id is a version kept next to it, or a file brought back. Those get a notice; a
 * replace that superseded a kept copy queues the delete of that copy, also when it was kept next to the file again.
 * Then only a copy no page links to goes: the pages would not show the new one.
 *
 * The version that is on the server then is the base of what the user did with the file since, so the user's own new
 * version never counts as a change by someone else.
 */
internal class ReplaceOutcomes(
    private val wiki: ReplaceWiki,
    private val newReservationId: () -> String = { UUID.randomUUID().toString() },
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** @return false when the server could not tell yet what became of the file: a later try asks again */
    suspend fun onDone(upload: StagedUpload, resource: ResourceModel?): Boolean {
        val replace = upload.replace ?: return true
        if (resource == null) {
            Timber.w { "The new version of ${upload.path} left the tree meanwhile" }
            return true
        }
        if (resource.id == replace.id) {
            rebase(upload, replace)
            upload.supersedes?.let { queueDelete(upload.owner, it) }
            return true
        }
        // decided at the last chunk, its answer does not tell: the registration knows it then
        val told = if (upload.keptBoth != null || upload.recreated) upload
        else when (val answer = registrationOf(upload)) {
            Told.Later -> return false
            Told.Nothing -> upload
            is Told.Outcome -> answer.upload
        }
        // a file of the user's own always has the reservation id: with another one, the server had these bytes already
        val shared = resource.id != upload.reservationId
        val mine = ServerVersion(resource.id, resource.path ?: upload.finalPath ?: upload.path, upload.sha256, upload.size, resource.modtime.time)
        val kept = told.keptBoth
        val notice = when {
            kept != null -> keptBoth(upload, mine, shared, ServerVersion(kept.id, kept.path, kept.sha256, kept.size, kept.modtime), kept.changedBy)
            told.recreated -> recreated(upload, mine)
            // the server does not know the reservation any more: the file with the replaced id tells
            else -> when (val other = replacedFile(upload, replace)) {
                Replaced.Later -> return false
                Replaced.Gone -> recreated(upload, mine)
                is Replaced.There -> keptBoth(upload, mine, shared, other.version, null)
            }
        }
        if (shared && notice.kind == ReplaceNoticeKind.Recreated) {
            // nothing was brought back that the user could delete again
            Timber.i { "The server had the new version of ${upload.path} already as ${mine.path}" }
            return true
        }
        withContext(Dispatchers.IO) { wiki.notices.add(notice) }
        // "Use mine" that kept both once more: the same version is there twice now, and the notice is about the new copy
        upload.supersedes
            ?.takeIf { !shared && it.id != resource.id && it.sha256 == upload.sha256 && it.confirmedPages.isEmpty() }
            ?.let { queueDelete(upload.owner, it, sameAs = mine) }
        return true
    }

    private sealed interface Told {
        /** no usable answer for now */
        data object Later : Told

        /** the server does not know it (any more) */
        data object Nothing : Told
        data class Outcome(val upload: StagedUpload) : Told
    }

    /** registers [upload] again: the server answers with the outcome of the finished replace, and changes nothing */
    private suspend fun registrationOf(upload: StagedUpload): Told {
        val answer = wiki.reservations.registerReservations(ReservationRequestModel(null, listOf(upload.toItem(writers = null)))).fold(
            success = { it.results.firstOrNull() },
            failure = { error ->
                val status = error.response.statusCode
                Timber.w(error) { "No answer about the finished replace ${upload.reservationId}: $status" }
                return if (isForLater(status)) Told.Later else Told.Nothing
            },
        )
        return when (answer?.state) {
            ReservationState.DONE -> Told.Outcome(upload.withReplaceOutcome(answer))
            ReservationState.REGISTERED -> {
                // forgotten meanwhile, so it would wait for bytes that are there already
                wiki.reservations.tryCancel(upload.reservationId)
                Told.Nothing
            }
            else -> {
                Timber.w { "The server does not tell about the finished replace ${upload.reservationId}: ${answer?.reason}" }
                Told.Nothing
            }
        }
    }

    private sealed interface Replaced {
        data object Later : Replaced
        data object Gone : Replaced
        data class There(val version: ServerVersion) : Replaced
    }

    private suspend fun replacedFile(upload: StagedUpload, replace: ReplaceTarget): Replaced = wiki.server.resource(replace.id).fold(
        success = { Replaced.There(ServerVersion(it.id, it.path ?: upload.path, null, it.filesize, it.modtime.time)) },
        failure = { error ->
            val status = error.response.statusCode
            Timber.w(error) { "No answer about the replaced file ${replace.id}: $status" }
            when {
                status == 404 -> Replaced.Gone
                isForLater(status) -> Replaced.Later
                // the server does not tell for good: both versions are there as far as known, and nothing is lost
                else -> Replaced.There(ServerVersion(replace.id, upload.path, null, -1, 0))
            }
        },
    )

    /** no answer, an error of the server, or one about the session: nothing about the file */
    private fun isForLater(status: Int) = status !in 400..499 || status in LATER

    /**
     * A replace or a delete made since [upload] was made on top of it. One made before was not, even when it has the same
     * base: it must not overwrite the version that arrived.
     */
    private suspend fun rebase(upload: StagedUpload, replace: ReplaceTarget) {
        val arrived = replace.copy(baseSha256 = upload.sha256)
        val abandoned = withContext(Dispatchers.IO) {
            wiki.deletes.ofOwner(upload.owner)
                .filter { it.resourceId == replace.id && it.sha256 == replace.baseSha256 && it.createdAt > upload.createdAt }
                .forEach { delete -> wiki.deletes.update(delete) { it.copy(sha256 = upload.sha256) } }
            wiki.store.ofOwner(upload.owner).replacesOf(replace.id)
                .filter { it.reservationId != upload.reservationId && it.replace == replace && it.createdAt > upload.createdAt }
                .mapNotNull { later ->
                    var old: StagedUpload? = null
                    wiki.store.update(later.reservationId) { current ->
                        old = current
                        // the server may know the old id with the old base, and would refuse it with another one
                        val rebased = current.withNewReservation(newReservationId()).copy(replace = arrived)
                        // one the server refused still waits for the user
                        if (current.state == StagedState.Rejected) rebased.copy(state = current.state) else rebased
                    }
                    old?.takeIf { it.state != StagedState.Rejected || it.reason == ReservationReason.CHANGED }?.reservationId
                }
        }
        abandoned.forEach { wiki.reservations.tryCancel(it) }
    }

    private fun keptBoth(upload: StagedUpload, mine: ServerVersion, shared: Boolean, other: ServerVersion, changedBy: String?) = ReplaceNotice(
        owner = upload.owner, kind = ReplaceNoticeKind.KeptBoth, replacedPath = upload.path, mine = mine, mineShared = shared,
        other = other, changedBy = changedBy, createdAt = now(),
    )

    private fun recreated(upload: StagedUpload, mine: ServerVersion) = ReplaceNotice(
        owner = upload.owner, kind = ReplaceNoticeKind.Recreated, replacedPath = upload.path, mine = mine, createdAt = now(),
    )

    /**
     * The user asked for this delete when choosing "Use mine", not now: a new version of the copy, or a delete of it, is
     * a later wish and stays as it is. For the same reason it keeps the time of that choice, see [rebase].
     *
     * @param sameAs see [QueuedDelete.sameAs]
     */
    private suspend fun queueDelete(owner: UploadOwner, superseded: Superseded, sameAs: ServerVersion? = null) {
        withContext(Dispatchers.IO) {
            val queued = wiki.store.unlessReplaced(owner, superseded.id) {
                if (wiki.deletes.ofOwner(owner).any { it.resourceId == superseded.id }) return@unlessReplaced
                wiki.deletes.add(
                    QueuedDelete(
                        owner = owner, resourceId = superseded.id, path = superseded.path, name = superseded.name,
                        sha256 = superseded.sha256, modtime = Date(superseded.modtime), filesize = superseded.size,
                        seenPages = superseded.confirmedPages, sameAs = sameAs, createdAt = superseded.decidedAt,
                    )
                )
            }
            if (!queued) Timber.i { "${superseded.path} stays, the user replaced it since" }
        }
    }

    private companion object {
        /** answers about the session or a busy server, not about the file */
        val LATER = setOf(401, 408, 429)
    }
}
