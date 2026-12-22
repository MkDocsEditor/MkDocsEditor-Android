package de.markusressel.mkdocseditor.feature.editor.domain

import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The local copy of a page. The id alone does not name it: two wikis share ids, see [BoundWiki].
 *
 * @param store the copies of one server and account, never the store that follows the selection
 */
internal data class CopyOfPage(val store: LocalDocumentStore, val documentId: String)

/** @return the ids of those in [store] */
internal fun Collection<CopyOfPage>.idsIn(store: LocalDocumentStore): Set<String> =
    filter { it.store === store }.mapTo(mutableSetOf()) { it.documentId }

/**
 * Who has the document of a copy in memory: an editor, or the background upload. Never two at once. Both would make their
 * changes under the actor of the copy, each with the next number, and Automerge refuses the second change with a number
 * it knows: the text of one of them could never reach the server.
 *
 * The same page can be open in several editors, a link leads back to it for example. The one the user looks at has the
 * document; those below it let go of it and get it back.
 */
@Singleton
internal class OpenDocuments @Inject constructor() {

    /**
     * Someone who opens documents. It has one at a time.
     */
    interface Holder {
        /** an open page brings its own changes to the server, so the background upload leaves it alone */
        val isEditor: Boolean

        /** when the user looked at this editor last, see [nextShown] */
        val shown: Long get() = 0

        /** Writes what the copy lacks and ends the document: when this returns, another one reads the copy */
        suspend fun letGo()

        /**
         * Puts [insertion] into the document and writes the copy
         *
         * @return the actor and lineage of the edit, null when this holder has no document now that takes edits
         */
        fun insert(insertion: PageInsertion): CopyLineage? = null

        /** Nobody has the document any more that this holder had to let go of, or did not get */
        fun onFree()
    }

    private val holders = MutableStateFlow<Map<CopyOfPage, Holder>>(emptyMap())

    private val lastShown = AtomicLong()

    /** those who want the document of a copy back. Guarded by itself. */
    private val waiting = mutableMapOf<CopyOfPage, List<Holder>>()

    /** one handover at a time: who gets a document waits until it was let go of */
    private val handover = Mutex()

    /**
     * @return the number of an editor that the user looks at from now on, see [Holder.shown]. The one with the highest number
     * gets the document, in whatever order the editors ask for it.
     */
    fun nextShown(): Long = lastShown.incrementAndGet()

    /** the copies open in an editor */
    val copies: Set<CopyOfPage> get() = holders.value.editors()
    val copiesFlow = holders.map { it.editors() }

    private fun Map<CopyOfPage, Holder>.editors() = filterValues { it.isEditor }.keys

    /**
     * Gives [holder] the document of [copy], and takes the one it had before from it. Returns when nobody else has the
     * document in memory any more. [holder] must call [leave] in the end, also when this is cancelled.
     *
     * An editor that was shown after [holder] keeps the document, and [holder] waits in line. A background upload always gives
     * way to an editor.
     *
     * @return false when another one keeps the document
     */
    suspend fun take(holder: Holder, copy: CopyOfPage): Boolean = handover.withLock {
        val other = holders.value[copy]?.takeIf { it !== holder }
        if (other != null && (!holder.isEditor || (other.isEditor && other.shown > holder.shown))) {
            if (holder.isEditor) {
                leave(holder)
                synchronized(waiting) { waiting[copy] = waiting[copy].orEmpty() + holder }
                // it can have left right before
                if (copy !in holders.value) nextInLine(copy)?.onFree()
            }
            return@withLock false
        }
        withContext(NonCancellable) {
            other?.letGo()
            leave(holder, except = copy)
            synchronized(waiting) {
                val line = waiting[copy].orEmpty() - holder
                // it can have left while it let go
                val back = other?.takeIf { it.isEditor && holders.value[copy] === it }
                waiting[copy] = line + listOfNotNull(back)
                holders.update { it + (copy to holder) }
            }
        }
        currentCoroutineContext().ensureActive()
        true
    }

    /**
     * Lets the one who has the document of [copy] put [insertion] into it. Without an editor, [alone] opens the document and
     * must end it before it returns: nobody else gets it meanwhile.
     *
     * @return the actor and lineage of the edit, null when there is none
     */
    suspend fun insert(copy: CopyOfPage, insertion: PageInsertion, alone: suspend () -> CopyLineage?): CopyLineage? = handover.withLock {
        val other = holders.value[copy]
        if (other != null && other.isEditor) return@withLock other.insert(insertion)
        withContext(NonCancellable) {
            if (other != null) {
                // a background upload, which starts again for the new changes
                other.letGo()
                leave(other)
            }
            alone()
        }
    }

    fun has(holder: Holder, copy: CopyOfPage): Boolean = holders.value[copy] === holder

    /** [holder] has no document in memory any more, and wants none */
    fun leave(holder: Holder) = leave(holder, except = null)

    private fun leave(holder: Holder, except: CopyOfPage?) {
        val left = synchronized(waiting) {
            waiting.keys.toList().forEach { copy ->
                val line = waiting.getValue(copy) - holder
                if (line.isEmpty()) waiting -= copy else waiting[copy] = line
            }
            val left = holders.value.filterValues { it === holder }.keys - setOfNotNull(except)
            holders.update { it - left }
            left
        }
        left.forEach { nextInLine(it)?.onFree() }
    }

    private fun nextInLine(copy: CopyOfPage): Holder? = synchronized(waiting) { waiting[copy]?.maxByOrNull { it.shown } }
}
