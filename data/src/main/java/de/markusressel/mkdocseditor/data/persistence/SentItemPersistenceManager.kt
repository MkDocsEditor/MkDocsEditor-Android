package de.markusressel.mkdocseditor.data.persistence

import de.markusressel.mkdocseditor.data.persistence.base.PersistenceManagerBase
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.data.persistence.entity.SentItemEntity
import de.markusressel.mkdocseditor.data.persistence.entity.SentItemEntity_
import io.objectbox.BoxStore
import io.objectbox.kotlin.boxFor
import io.objectbox.kotlin.toFlow
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import javax.inject.Inject
import javax.inject.Singleton

/** The files and pages of the selected server scope that the server has by now, see [SentItemEntity] */
@Singleton
class SentItemPersistenceManager @Inject constructor(
    private val database: WikiDatabase,
) : PersistenceManagerBase<SentItemEntity>(database, SentItemEntity::class) {

    /** all of the scope, with a new list whenever one changes */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeAll(): Flow<List<SentItemEntity>> = database.current.flatMapLatest { store ->
        store.boxFor<SentItemEntity>().query().build().subscribe().toFlow()
    }

    /** @param account null for those of all accounts */
    fun of(origin: String, account: String?): List<SentItemEntity> = standardOperation()
        .query(SentItemEntity_.origin.equal(origin, StringOrder.CASE_SENSITIVE)).build().use { it.find() }
        .filter { account == null || it.account == account }

    fun byReservationId(reservationId: String): SentItemEntity? =
        findUnique(SentItemEntity_.reservationId.equal(reservationId, StringOrder.CASE_SENSITIVE))

    fun <T> inTransaction(block: () -> T): T = boxStore.callInTx(block)

    companion object {
        /**
         * Deletes those of a scope that may not be the selected one
         *
         * @param origin only those of this server, null for all
         * @param account only those of this account, null for all
         */
        fun deleteIn(store: BoxStore, origin: String?, account: String? = null) = store.runInTx {
            val box = store.boxFor<SentItemEntity>()
            box.remove(box.all.filter { (origin == null || it.origin == origin) && (account == null || it.account == account) })
        }
    }
}
