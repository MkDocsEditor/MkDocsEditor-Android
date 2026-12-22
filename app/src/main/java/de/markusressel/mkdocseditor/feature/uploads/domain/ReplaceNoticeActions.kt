package de.markusressel.mkdocseditor.feature.uploads.domain

import androidx.annotation.StringRes
import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.uploads.data.AddedReplace
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNotice
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNoticeStore
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceTarget
import de.markusressel.mkdocseditor.feature.uploads.data.ServerVersion
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.Superseded
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.data.base
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.UUID

/**
 * The choices of a replace notice (docs/offline-resources.md section 12 in the backend). Deletes go through the queue of
 * conditional deletes, so they keep the file when it changed or other pages link to it.
 */
internal class ReplaceNoticeActions(
    /** those of the selected server and account */
    notices: ReplaceNoticeStore,
    owner: suspend () -> UploadOwner?,
    /** the server and account of a notice, null when it is not the selected one */
    private val wikiOf: suspend (UploadOwner) -> ReplaceWiki?,
    private val onStaged: suspend () -> Unit,
    private val newReservationId: () -> String = { UUID.randomUUID().toString() },
    private val now: () -> Long = System::currentTimeMillis,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    val shown: Flow<List<ReplaceNotice>> = notices.changes.mapLatest { list ->
        val current = owner() ?: return@mapLatest emptyList()
        list.filter { it.owner == current }
    }

    /** "Keep both", or keeping a file brought back: the notice goes, nothing else changes */
    suspend fun dismiss(notice: ReplaceNotice) {
        val wiki = selectedWikiOf(notice) ?: return
        withContext(Dispatchers.IO) { wiki.resolve(notice) }
    }

    /** null when the user selected another wiki since the notice showed */
    private suspend fun selectedWikiOf(notice: ReplaceNotice): ReplaceWiki? =
        wikiOf(notice.owner).also { if (it == null) Timber.w { "The notice about ${notice.replacedPath} is not of the selected wiki" } }

    /** the notice goes, and with it the bytes it kept */
    private fun ReplaceWiki.resolve(notice: ReplaceNotice) {
        if (notices.remove(notice)) notice.mine.sha256?.let(store::releaseBytes)
    }

    /**
     * "Discard mine": the user's version kept next to the other goes, if nobody changed it meanwhile and only the pages
     * the notice showed link to it
     *
     * @return why it stays as a string resource, else null: the user made a newer version of it since
     */
    @StringRes
    suspend fun discardMine(notice: ReplaceNotice, confirmedPages: List<String> = emptyList()): Int? {
        if (notice.mineShared) {
            // the notice does not offer it: that file is not the user's
            Timber.e { "${notice.mine.path} was on the server before, it is not deleted" }
            return null
        }
        return queueDelete(notice, seenPages = confirmedPages, confirmLinksAtSend = false)
    }

    /**
     * "Delete it again": the file the replace brought back goes; the pages that link to it then count as confirmed
     *
     * @return see [discardMine]
     */
    @StringRes
    suspend fun deleteAgain(notice: ReplaceNotice): Int? = queueDelete(notice, seenPages = null, confirmLinksAtSend = true)

    /**
     * "Use mine in the pages": the user's version, still on the device, replaces the other one, with the other's hash as
     * base, and its copy next to it goes once that is done. Works offline, unless the hash of the other version is not
     * known.
     *
     * @param notice as the user saw it: only the other version it showed is replaced
     * @param confirmedPages the pages the notice showed as linking the user's copy
     * @return null when done, else what went wrong
     */
    @StringRes
    suspend fun useMine(notice: ReplaceNotice, confirmedPages: List<String> = emptyList()): Int? {
        val wiki = selectedWikiOf(notice) ?: return R.string.replace_other_wiki
        val current = withContext(Dispatchers.IO) { wiki.notices.get(notice) } ?: return null
        val other = notice.other
        val sha256 = notice.mine.sha256
        if (other == null || sha256 == null) {
            Timber.e { "The notice about ${notice.replacedPath} has no two versions" }
            return R.string.replace_failed
        }
        if (current.other != other) return R.string.replace_notice_changed
        while (true) {
            val earlier = wiki.replacesOf(other.id)
            val base = earlier.base() ?: other.sha256 ?: when (val seen = wiki.hashOf(notice, other)) {
                is Seen.Same -> seen.sha256
                is Seen.Not -> return seen.message
            }
            val time = now()
            val upload = StagedUpload(
                reservationId = newReservationId(),
                owner = notice.owner,
                path = other.path,
                sha256 = sha256,
                size = notice.mine.size,
                mimeType = StageFilesUseCase.mimeTypeOf(other.name, null),
                replace = ReplaceTarget(other.id, base),
                supersedes = if (notice.mineShared) null else Superseded(
                    id = notice.mine.id, path = notice.mine.path, name = notice.mine.name, sha256 = sha256,
                    size = notice.mine.size, modtime = notice.mine.modtime, confirmedPages = confirmedPages,
                    decidedAt = time,
                ),
                createdAt = time,
            )
            when (withContext(Dispatchers.IO) { wiki.store.addReplace(upload, null, earlier) { wiki.resolve(notice) } }) {
                AddedReplace.Added -> {
                    onStaged()
                    earlier.forEach { wiki.reservations.tryCancel(it.reservationId) }
                    return null
                }
                AddedReplace.EarlierChanged -> Unit
                AddedReplace.BytesGone -> {
                    Timber.e { "The bytes of the notice about ${notice.replacedPath} are gone" }
                    return R.string.replace_failed
                }
            }
        }
    }

    private sealed interface Seen {
        data class Same(val sha256: String) : Seen
        data class Not(@param:StringRes val message: Int) : Seen
    }

    /**
     * The hash of the other version, if the server still has the one the notice showed. If not, or if the notice could
     * not show which one it is, the notice gets the version there now, and the user decides again: "Use mine" never
     * replaces a version the user did not see.
     */
    private suspend fun ReplaceWiki.hashOf(notice: ReplaceNotice, other: ServerVersion): Seen {
        val before = server.resource(other.id).fold(success = { it }, failure = { return Seen.Not(versionFailure(it)) })
        val hashed = server.sha256(other.id).fold(success = { it }, failure = { return Seen.Not(versionFailure(it)) })
        val after = server.resource(other.id).fold(success = { it }, failure = { return Seen.Not(versionFailure(it)) })
        // changed while it was read: the hash may be that of either version
        val stable = before.modtime == after.modtime && before.filesize == after.filesize && hashed.length == after.filesize
        if (stable && after.modtime.time == other.modtime && after.filesize == other.size) return Seen.Same(hashed.sha256)
        val now = ServerVersion(other.id, after.path ?: other.path, hashed.sha256.takeIf { stable }, after.filesize, after.modtime.time)
        withContext(Dispatchers.IO) { notices.update(notice) { it.copy(other = now, changedBy = null) } }
        return Seen.Not(R.string.replace_notice_changed)
    }

    /** @return why nothing is deleted as a string resource, else null */
    @StringRes
    private suspend fun queueDelete(notice: ReplaceNotice, seenPages: List<String>?, confirmLinksAtSend: Boolean): Int? {
        val wiki = selectedWikiOf(notice) ?: return null
        return withContext(Dispatchers.IO) {
            // gone already, by a second tap
            if (wiki.notices.get(notice) == null) return@withContext null
            val queued = wiki.store.unlessReplaced(notice.owner, notice.mine.id) {
                wiki.deletes.add(
                    QueuedDelete(
                        owner = notice.owner, resourceId = notice.mine.id, path = notice.mine.path, name = notice.mine.name,
                        sha256 = notice.mine.sha256, modtime = Date(notice.mine.modtime), filesize = notice.mine.size,
                        seenPages = seenPages,
                        confirmLinksAtSend = confirmLinksAtSend,
                        createdAt = now(),
                    )
                )
            }
            // the version of the notice is replaced either way
            wiki.resolve(notice)
            if (queued) null else R.string.replace_notice_newer
        }
    }
}
