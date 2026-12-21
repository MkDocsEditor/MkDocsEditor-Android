package de.markusressel.mkdocseditor.data.persistence

import de.markusressel.mkdocseditor.data.persistence.base.PersistenceManagerBase
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.data.persistence.entity.StagedUploadEntity
import de.markusressel.mkdocseditor.data.persistence.entity.StagedUploadEntity_
import io.objectbox.BoxStore
import java.util.UUID
import io.objectbox.kotlin.boxFor
import io.objectbox.kotlin.toFlow
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The files of the selected server scope that are on their way to the server, see [StagedUploadEntity]
 */
@Singleton
class StagedUploadPersistenceManager @Inject constructor(
    private val database: WikiDatabase,
) : PersistenceManagerBase<StagedUploadEntity>(database, StagedUploadEntity::class) {

    /** every staged file of the scope, oldest first, with a new list whenever one changes */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeAll(): Flow<List<StagedUploadEntity>> = database.current.flatMapLatest { store ->
        store.boxFor<StagedUploadEntity>().query().order(StagedUploadEntity_.createdAt).build().subscribe().toFlow()
    }

    /** the files of one server and account, oldest first */
    fun ofOwner(origin: String, account: String): List<StagedUploadEntity> =
        standardOperation().query(
            StagedUploadEntity_.origin.equal(origin, StringOrder.CASE_SENSITIVE)
                .and(StagedUploadEntity_.account.equal(account, StringOrder.CASE_SENSITIVE))
        ).order(StagedUploadEntity_.createdAt).build().use { it.find() }

    fun byReservationId(reservationId: String): StagedUploadEntity? =
        findUnique(StagedUploadEntity_.reservationId.equal(reservationId, StringOrder.CASE_SENSITIVE))

    fun put(entity: StagedUploadEntity) {
        standardOperation().put(entity)
    }

    /** runs [block] in one transaction of the database of the scope, also with changes to other records of it */
    fun <T> inTransaction(block: () -> T): T = boxStore.callInTx(block)

    /**
     * Changes a file in one transaction, so a change made meanwhile is not lost
     *
     * @return the changed file, null if there is none with this id
     */
    fun update(reservationId: String, change: (StagedUploadEntity) -> Unit): StagedUploadEntity? =
        boxStore.callInTx {
            byReservationId(reservationId)?.also {
                change(it)
                standardOperation().put(it)
            }
        }

    /** @return the removed file, null if there was none */
    fun remove(reservationId: String): StagedUploadEntity? = boxStore.callInTx {
        byReservationId(reservationId)?.also { standardOperation().remove(it) }
    }

    /** whether a file of the scope still needs the bytes with this sha256 */
    fun isBlobReferenced(sha256: String): Boolean = referencesBlob(boxStore, sha256)

    companion object {
        /**
         * The files waiting in a scope that may not be the selected one
         *
         * @param origin only those of this server, null for all
         * @param account only those of this account, null for all
         * @param waitingOnly only those that still go to the server on their own, not those rejected for good (a
         * `quota` rejection registers again later)
         */
        fun countIn(store: BoxStore, origin: String?, account: String?, waitingOnly: Boolean = false): Long =
            store.boxFor<StagedUploadEntity>().all.count {
                (origin == null || it.origin == origin) && (account == null || it.account == account) &&
                    (!waitingOnly || it.state != STATE_REJECTED || it.reason == REASON_QUOTA)
            }.toLong()

        private const val STATE_REJECTED = "rejected"
        private const val REASON_QUOTA = "quota"

        /**
         * Deletes the files of a scope that may not be the selected one
         *
         * @param origin only those of this server, null for all
         * @param account only those of this account, null for all
         * @return the sha256 of the deleted files
         */
        fun deleteIn(store: BoxStore, origin: String?, account: String? = null): Set<String> = store.callInTx {
            val box = store.boxFor<StagedUploadEntity>()
            val deleted = box.all.filter { (origin == null || it.origin == origin) && (account == null || it.account == account) }
            box.remove(deleted)
            deleted.mapTo(mutableSetOf()) { it.sha256 }
        }

        /**
         * Gives the files of one account on one server to another account
         *
         * @return how many
         */
        /**
         * Moves the files of account [from] on [origin] to account [to]. A reservation belongs to the account that made
         * it, and the server refuses the chunks of another account's: registered files register again under a new id.
         */
        fun rekeyIn(
            store: BoxStore,
            origin: String,
            from: String,
            to: String,
            newReservationId: () -> String = { UUID.randomUUID().toString() },
        ): Int = store.callInTx {
            val box = store.boxFor<StagedUploadEntity>()
            val moved = box.all.filter { it.origin == origin && it.account == from }
            moved.forEach {
                it.account = to
                // the values of StagedState in the app
                if (it.state == "registered") {
                    it.reservationId = newReservationId()
                    it.state = "staged"
                    it.revision += 1
                    it.finalPath = null
                    it.finalId = null
                    it.received = 0
                }
            }
            box.put(moved)
            moved.size
        }

        /** whether a staged file has these bytes, or a notice that keeps them, see [ReplaceNoticePersistenceManager] */
        fun referencesBlob(store: BoxStore, sha256: String): Boolean =
            store.boxFor<StagedUploadEntity>().query(StagedUploadEntity_.sha256.equal(sha256, StringOrder.CASE_SENSITIVE))
                .build().use { it.count() > 0 } || ReplaceNoticePersistenceManager.keepsBlob(store, sha256)
    }
}
