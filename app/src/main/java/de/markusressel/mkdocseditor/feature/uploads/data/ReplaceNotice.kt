package de.markusressel.mkdocseditor.feature.uploads.data

import com.squareup.moshi.JsonClass
import de.markusressel.mkdocseditor.data.persistence.ReplaceNoticePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.entity.ReplaceNoticeEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal enum class ReplaceNoticeKind(val value: String) {
    /** the file had changed: the user's version went next to it, the pages keep showing the other one */
    KeptBoth("kept-both"),

    /** the file had been deleted: the user's version brought it back */
    Recreated("recreated");

    companion object {
        fun of(value: String): ReplaceNoticeKind = entries.firstOrNull { it.value == value } ?: KeptBoth
    }
}

/**
 * A version of a file on the server
 *
 * @param sha256 null when the server did not say
 * @param size -1 when not known
 * @param modtime 0 when not known
 */
@JsonClass(generateAdapter = true)
internal data class ServerVersion(
    val id: String,
    val path: String,
    val sha256: String?,
    val size: Long,
    val modtime: Long,
) {
    val name: String get() = path.substringAfterLast('/')
}

/**
 * What a replace did instead of replacing the file (docs/offline-resources.md section 12 in the backend)
 *
 * @param replacedPath the path of the file the user replaced, as the user knew it
 * @param mine the user's version on the server
 * @param mineShared the server had the user's version already, as a file someone added before: it is not the user's to
 * delete
 * @param other with [ReplaceNoticeKind.KeptBoth]: the version that had changed, which the pages keep showing
 * @param changedBy with [ReplaceNoticeKind.KeptBoth]: who changed it last, null when not known
 */
internal data class ReplaceNotice(
    val id: Long = 0,
    val owner: UploadOwner,
    val kind: ReplaceNoticeKind,
    val replacedPath: String,
    val mine: ServerVersion,
    val mineShared: Boolean = false,
    val other: ServerVersion? = null,
    val changedBy: String? = null,
    val createdAt: Long = 0,
) {
    val name: String get() = replacedPath.substringAfterLast('/')

    /** whether [other] is about the same version of the user, maybe with newer facts */
    fun isSame(other: ReplaceNotice): Boolean = id == other.id && owner == other.owner && mine.id == other.mine.id
}

/**
 * The replace notices of a server scope. A notice is always looked up with its owner and file: every scope counts its
 * ids from 1, so after a switch the same id is another notice.
 */
internal interface ReplaceNoticeStore {
    /** all of the scope, oldest first, with a new list whenever one changes */
    val changes: Flow<List<ReplaceNotice>>

    /** @return the notice as it is now, null when it is gone */
    fun get(notice: ReplaceNotice): ReplaceNotice?

    /** a notice about the same versions replaces its earlier one; @return the id */
    fun add(notice: ReplaceNotice): Long

    fun update(notice: ReplaceNotice, change: (ReplaceNotice) -> ReplaceNotice): ReplaceNotice?

    fun remove(notice: ReplaceNotice): Boolean
}

internal class ObjectBoxReplaceNoticeStore(
    private val persistence: ReplaceNoticePersistenceManager,
) : ReplaceNoticeStore {

    override val changes: Flow<List<ReplaceNotice>> = persistence.observeAll().map { list -> list.map { it.toModel() } }

    override fun get(notice: ReplaceNotice): ReplaceNotice? = persistence.byId(notice.id)?.toModel()?.takeIf(notice::isSame)

    override fun add(notice: ReplaceNotice): Long = persistence.put(notice.toEntity())

    override fun update(notice: ReplaceNotice, change: (ReplaceNotice) -> ReplaceNotice): ReplaceNotice? =
        persistence.update(notice.id, matches = { it.toModel().isSame(notice) }) { change(it.toModel()).toEntity() }?.toModel()

    override fun remove(notice: ReplaceNotice): Boolean = persistence.remove(notice.id) { it.toModel().isSame(notice) }

    private fun ReplaceNoticeEntity.toModel() = ReplaceNotice(
        id = entityId,
        owner = UploadOwner(origin, account),
        kind = ReplaceNoticeKind.of(kind),
        replacedPath = replacedPath,
        mine = ServerVersion(mineId, minePath, mineSha256, mineSize, mineModtime),
        mineShared = mineShared,
        other = otherId?.let { id ->
            ServerVersion(id, otherPath.orEmpty(), otherSha256, otherSize, otherModtime)
        },
        changedBy = changedBy,
        createdAt = createdAt,
    )

    private fun ReplaceNotice.toEntity() = ReplaceNoticeEntity(
        entityId = id,
        origin = owner.origin,
        account = owner.account,
        kind = kind.value,
        replacedPath = replacedPath,
        mineId = mine.id,
        minePath = mine.path,
        mineSha256 = mine.sha256.orEmpty(),
        mineSize = mine.size,
        mineModtime = mine.modtime,
        mineShared = mineShared,
        otherId = other?.id,
        otherPath = other?.path,
        otherSha256 = other?.sha256,
        otherSize = other?.size ?: -1,
        otherModtime = other?.modtime ?: 0,
        changedBy = changedBy,
        createdAt = createdAt,
    )
}
