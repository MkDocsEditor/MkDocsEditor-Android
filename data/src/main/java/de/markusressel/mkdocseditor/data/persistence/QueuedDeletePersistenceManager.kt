package de.markusressel.mkdocseditor.data.persistence

import de.markusressel.mkdocseditor.data.persistence.base.PersistenceManagerBase
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.data.persistence.entity.QueuedDeleteEntity
import de.markusressel.mkdocseditor.data.persistence.entity.QueuedDeleteEntity_
import io.objectbox.kotlin.boxFor
import io.objectbox.kotlin.toFlow
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import javax.inject.Inject
import javax.inject.Singleton

/** The files of the selected server scope the user deleted without a connection, see [QueuedDeleteEntity] */
@Singleton
class QueuedDeletePersistenceManager @Inject constructor(
    private val database: WikiDatabase,
) : PersistenceManagerBase<QueuedDeleteEntity>(database, QueuedDeleteEntity::class) {

    /** every queued delete of the scope, oldest first, with a new list whenever one changes */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeAll(): Flow<List<QueuedDeleteEntity>> = database.current.flatMapLatest { store ->
        store.boxFor<QueuedDeleteEntity>().query().order(QueuedDeleteEntity_.createdAt).build().subscribe().toFlow()
    }

    /** those of one server and account, oldest first */
    fun ofOwner(origin: String, account: String): List<QueuedDeleteEntity> =
        standardOperation().query(
            QueuedDeleteEntity_.origin.equal(origin, StringOrder.CASE_SENSITIVE)
                .and(QueuedDeleteEntity_.account.equal(account, StringOrder.CASE_SENSITIVE))
        ).order(QueuedDeleteEntity_.createdAt).build().use { it.find() }

    fun byId(entityId: Long): QueuedDeleteEntity? = standardOperation().get(entityId)

    /** a file deleted again replaces its earlier record */
    fun put(entity: QueuedDeleteEntity): Long = boxStore.callInTx {
        ofOwner(entity.origin, entity.account).filter { it.resourceId == entity.resourceId && it.entityId != entity.entityId }
            .forEach { standardOperation().remove(it) }
        standardOperation().put(entity)
    }

    /**
     * Changes a record in one transaction
     *
     * @param matches whether it is the expected one: every database counts its ids from 1, so after a switch of the
     * scope another record can have the same id
     * @return null if there is none
     */
    fun update(entityId: Long, matches: (QueuedDeleteEntity) -> Boolean, change: (QueuedDeleteEntity) -> Unit): QueuedDeleteEntity? =
        boxStore.callInTx {
            byId(entityId)?.takeIf(matches)?.also {
                change(it)
                standardOperation().put(it)
            }
        }

    /** @param matches see [update]; @return whether there was one */
    fun remove(entityId: Long, matches: (QueuedDeleteEntity) -> Boolean): Boolean = boxStore.callInTx {
        byId(entityId)?.takeIf(matches)?.let { standardOperation().remove(it) } ?: false
    }
}
