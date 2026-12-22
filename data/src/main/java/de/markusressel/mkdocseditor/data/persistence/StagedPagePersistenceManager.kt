package de.markusressel.mkdocseditor.data.persistence

import de.markusressel.mkdocseditor.data.persistence.base.PersistenceManagerBase
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.data.persistence.entity.StagedPageEntity
import de.markusressel.mkdocseditor.data.persistence.entity.StagedPageEntity_
import io.objectbox.BoxStore
import io.objectbox.kotlin.boxFor
import io.objectbox.kotlin.toFlow
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import javax.inject.Inject
import javax.inject.Singleton

/** The pages and folders created on this device in the selected server scope, see [StagedPageEntity] */
@Singleton
class StagedPagePersistenceManager @Inject constructor(
    private val database: WikiDatabase,
) : PersistenceManagerBase<StagedPageEntity>(database, StagedPageEntity::class) {

    /** all of the scope, oldest first, with a new list whenever one changes */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeAll(): Flow<List<StagedPageEntity>> = database.current.flatMapLatest { store ->
        store.boxFor<StagedPageEntity>().query().order(StagedPageEntity_.createdAt).build().subscribe().toFlow()
    }

    /** those of one server and account, oldest first */
    fun ofOwner(origin: String, account: String): List<StagedPageEntity> = standardOperation().query(
        StagedPageEntity_.origin.equal(origin, StringOrder.CASE_SENSITIVE)
            .and(StagedPageEntity_.account.equal(account, StringOrder.CASE_SENSITIVE))
    ).order(StagedPageEntity_.createdAt).build().use { it.find() }

    /** those of all accounts on one server, oldest first */
    fun ofOrigin(origin: String): List<StagedPageEntity> = standardOperation()
        .query(StagedPageEntity_.origin.equal(origin, StringOrder.CASE_SENSITIVE)).order(StagedPageEntity_.createdAt).build().use { it.find() }

    fun byPageId(pageId: String): StagedPageEntity? =
        findUnique(StagedPageEntity_.pageId.equal(pageId, StringOrder.CASE_SENSITIVE))

    fun <T> inTransaction(block: () -> T): T = boxStore.callInTx(block)

    companion object {
        /** the values of `state` of what the server has, and of what the user gave up */
        private val SETTLED_STATES = setOf("done", "discarded")

        /**
         * The folders the server does not have, in a scope that may not be the selected one. Pages are counted by their
         * local copies.
         *
         * @param origin only those of this server, null for all
         * @param account only those of this account, null for all
         */
        fun countFoldersIn(store: BoxStore, origin: String?, account: String?): Int = store.boxFor<StagedPageEntity>().all.count {
            it.type == "section" && it.state !in SETTLED_STATES &&
                (origin == null || it.origin == origin) && (account == null || it.account == account)
        }

        fun deleteIn(store: BoxStore, origin: String?) = store.runInTx {
            val box = store.boxFor<StagedPageEntity>()
            box.remove(box.all.filter { origin == null || it.origin == origin })
        }

        /**
         * Gives what account [from] created on [origin] to account [to]. A page that may have reached the server for no
         * account is refused as another account's then, and gets a new id like any other.
         *
         * @return how many
         */
        fun rekeyIn(store: BoxStore, origin: String, from: String, to: String): Int = store.callInTx {
            val box = store.boxFor<StagedPageEntity>()
            val moved = box.all.filter { it.origin == origin && it.account == from }
            moved.forEach { it.account = to }
            box.put(moved)
            moved.size
        }
    }
}
