package de.markusressel.mkdocseditor.data.persistence

import de.markusressel.mkdocseditor.data.persistence.base.PersistenceManagerBase
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.data.persistence.entity.ReplaceNoticeEntity
import de.markusressel.mkdocseditor.data.persistence.entity.ReplaceNoticeEntity_
import io.objectbox.BoxStore
import io.objectbox.kotlin.boxFor
import io.objectbox.kotlin.toFlow
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import javax.inject.Inject
import javax.inject.Singleton

/** The notices of replaces in the selected server scope, see [ReplaceNoticeEntity] */
@Singleton
class ReplaceNoticePersistenceManager @Inject constructor(
    private val database: WikiDatabase,
) : PersistenceManagerBase<ReplaceNoticeEntity>(database, ReplaceNoticeEntity::class) {

    /** every notice of the scope, oldest first, with a new list whenever one changes */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeAll(): Flow<List<ReplaceNoticeEntity>> = database.current.flatMapLatest { store ->
        store.boxFor<ReplaceNoticeEntity>().query().order(ReplaceNoticeEntity_.createdAt).build().subscribe().toFlow()
    }

    fun byId(entityId: Long): ReplaceNoticeEntity? = standardOperation().get(entityId)

    /** one notice per version of the user and file: a replace whose end is handled again replaces its earlier notice */
    fun put(entity: ReplaceNoticeEntity): Long = boxStore.callInTx {
        standardOperation().all
            .filter {
                it.origin == entity.origin && it.account == entity.account && it.mineId == entity.mineId &&
                    it.otherId == entity.otherId && it.entityId != entity.entityId
            }
            .forEach { standardOperation().remove(it) }
        standardOperation().put(entity)
    }

    /**
     * Changes a notice in one transaction
     *
     * @param matches whether it is the expected one: every database counts its ids from 1
     * @return null if there is none
     */
    fun update(entityId: Long, matches: (ReplaceNoticeEntity) -> Boolean, change: (ReplaceNoticeEntity) -> ReplaceNoticeEntity): ReplaceNoticeEntity? =
        boxStore.callInTx {
            byId(entityId)?.takeIf(matches)?.let(change)?.also { standardOperation().put(it) }
        }

    /** @param matches see [update]; @return whether there was one */
    fun remove(entityId: Long, matches: (ReplaceNoticeEntity) -> Boolean): Boolean = boxStore.callInTx {
        byId(entityId)?.takeIf(matches)?.let { standardOperation().remove(it) } ?: false
    }

    companion object {
        /** `ReplaceNoticeKind.KeptBoth` in the app */
        private const val KIND_KEPT_BOTH = "kept-both"

        /**
         * whether a notice keeps the staged bytes with this sha256: the user's version of a replace that kept both
         * stays on the device until the notice is resolved (docs/offline-resources.md section 12 in the backend)
         */
        fun keepsBlob(store: BoxStore, sha256: String): Boolean =
            store.boxFor<ReplaceNoticeEntity>().query(
                ReplaceNoticeEntity_.mineSha256.equal(sha256, StringOrder.CASE_SENSITIVE)
                    .and(ReplaceNoticeEntity_.kind.equal(KIND_KEPT_BOTH, StringOrder.CASE_SENSITIVE))
            ).build().use { it.count() > 0 }

        /**
         * Deletes the notices of a scope that may not be the selected one
         *
         * @param origin only those of this server, null for all
         * @return the sha256 of the versions they were about
         */
        fun deleteIn(store: BoxStore, origin: String?): Set<String> = store.callInTx {
            val box = store.boxFor<ReplaceNoticeEntity>()
            val deleted = box.all.filter { origin == null || it.origin == origin }
            box.remove(deleted)
            deleted.mapTo(mutableSetOf()) { it.mineSha256 }
        }

        /** Gives the notices of account [from] on [origin] to account [to] */
        fun rekeyIn(store: BoxStore, origin: String, from: String, to: String) = store.runInTx {
            val box = store.boxFor<ReplaceNoticeEntity>()
            box.put(box.all.filter { it.origin == origin && it.account == from }.onEach { it.account = to })
        }
    }
}
