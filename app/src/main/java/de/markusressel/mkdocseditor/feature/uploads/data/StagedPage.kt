package de.markusressel.mkdocseditor.feature.uploads.data

import com.github.ajalt.timberkt.Timber
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import de.markusressel.mkdocseditor.data.persistence.StagedPagePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.entity.StagedPageEntity
import de.markusressel.mkdocsrestclient.reservation.ReservationItemModel
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import de.markusressel.mkdocsrestclient.sync.automerge.PageAdoption
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal enum class PageKind(val value: String) {
    Page(ReservationItemModel.TYPE_DOCUMENT),
    Folder(ReservationItemModel.TYPE_SECTION);

    companion object {
        fun of(value: String): PageKind = entries.firstOrNull { it.value == value } ?: Page
    }
}

internal enum class PageState(val value: String) {
    /** the server does not know it yet */
    Staged("staged"),

    /** the server has it; the record stays for a while, see [StagedPage.isObsolete] */
    Done("done"),

    /** the server refused it, or no longer has it, see [StagedPage.reason]. It stays until the user acts. */
    Rejected("rejected"),

    /** The user gave it up. The record only stays until its copy is gone, and nobody but [StagedPageStore.discarded] sees it. */
    Discarded("discarded");

    companion object {
        fun of(value: String): PageState = entries.firstOrNull { it.value == value } ?: Staged
    }
}

/**
 * A page or folder this device created, see [StagedPageEntity]. A page the server deleted while this device still has
 * text of it that never arrived there is one too, [PageState.Rejected] with [ReservationReason.PAGE_DELETED].
 *
 * @param id the id of the page or folder, and of its registration
 * @param path the intended path relative to the docs folder
 * @param sent a registration may have reached the server although no answer said so
 * @param finalId another id than [id] only for a folder the server had already
 * @param adoption what the server answered about the text of a page
 * @param renamedNotice the server gave it another name, and the user has not seen that yet
 * @param earlierTextNotice it went on with an earlier text, its own or that of the server, because its copy could not be read, and the user has not seen that yet
 * @param createdHere false for a page of the server that was deleted there: it never registers under its id
 * @param title the name the server showed for the page before it deleted it, null for one it never had
 * @param doneAt when the server last said that it has the page, or that it deleted it, in the time of the device. What came first says [LocalPages].
 * @param settled the tree of the server decides about it from now on
 * @param formerIds earlier ids of the page: the server refused them for good, so it got a new one
 */
internal data class StagedPage(
    val id: String,
    val owner: UploadOwner,
    val kind: PageKind,
    val path: String,
    val state: PageState = PageState.Staged,
    val reason: String? = null,
    val message: String? = null,
    val sent: Boolean = false,
    val finalPath: String? = null,
    val finalId: String? = null,
    val adoption: PageAdoption? = null,
    val renamedNotice: Boolean = false,
    val earlierTextNotice: Boolean = false,
    val createdHere: Boolean = true,
    val title: String? = null,
    val settled: Boolean = false,
    val formerIds: List<String> = emptyList(),
    val failures: Int = 0,
    val retryAt: Long = 0,
    val doneAt: Long = 0,
    val createdAt: Long = 0,
) {
    val isPage: Boolean get() = kind == PageKind.Page

    /** where it is as far as this device knows */
    val currentPath: String get() = finalPath ?: path

    /** the id the server has it under */
    val currentId: String get() = finalId ?: id

    /** the file name without `.md`, or the name of the folder */
    val name: String get() = currentPath.substringAfterLast('/').let { if (isPage) it.removeSuffix(".md") else it }

    /** what the user knows it by */
    val shownName: String get() = title?.takeIf { it.isNotBlank() } ?: name

    /**
     * The server refuses this id for good, whoever asks: the page registers again under a new one, on its own. The page
     * was never on the server under this id, or belongs to someone else there.
     */
    val needsNewId: Boolean get() = state == PageState.Rejected && reason in REFUSED_IDS

    /** the user has to act: try again, or give it up */
    val needsUser: Boolean get() = state == PageState.Rejected && !needsNewId

    val hasNotice: Boolean get() = renamedNotice || earlierTextNotice

    /** false for one that the user gave up */
    val isKnown: Boolean get() = state != PageState.Discarded

    /** goes to the server on its own */
    val waitsForServer: Boolean get() = state == PageState.Staged || needsNewId

    val isDeletedOnServer: Boolean get() = state == PageState.Rejected && reason == ReservationReason.PAGE_DELETED

    /** shows in the tree although the tree of the server does not have it */
    val isLocal: Boolean get() = !settled

    fun isDue(now: Long): Boolean = state == PageState.Staged && retryAt <= now

    /** the server or its answer had a problem: it waits longer each time */
    fun failed(now: Long): StagedPage {
        val count = failures + 1
        val delay = (StagedUpload.FIRST_RETRY_DELAY_MS shl minOf(count - 1, 6)).coerceAtMost(StagedUpload.MAX_RETRY_DELAY_MS)
        return copy(failures = count, retryAt = now + delay)
    }

    fun rejected(reason: String, message: String? = null): StagedPage =
        copy(state = PageState.Rejected, reason = reason, message = message, sent = false, failures = 0, retryAt = 0)

    /** registers again under the same id */
    fun retried(): StagedPage = copy(state = PageState.Staged, reason = null, message = null, failures = 0, retryAt = 0)

    /**
     * Nothing needs the record any more: the tree has the page, and nothing names it by an earlier id. The copy of a page
     * needs it until it has the lineage of [adoption].
     */
    fun isObsolete(now: Long): Boolean = state == PageState.Done && settled && !hasNotice &&
        ((formerIds.isEmpty() && currentId == id) || now - doneAt > FORMER_ID_AGE_MS)

    companion object {
        private val REFUSED_IDS = setOf(ReservationReason.ID_EXISTS, ReservationReason.FOREIGN_RESERVATION, ReservationReason.CHANGED)

        /** the back stack or a bookmark can name an earlier id this long */
        private const val FORMER_ID_AGE_MS = 30 * 24 * 60 * 60_000L

        /** the path of a page or folder called [name] in the folder at [folderPath], empty for the root */
        fun pathIn(folderPath: String, name: String, kind: PageKind): String =
            (if (folderPath.isEmpty()) "" else "$folderPath/") + name + (if (kind == PageKind.Page) ".md" else "")
    }
}

/** The records of [StagedPage] in one database, or in that of the selected scope */
internal class StagedPageStore(private val persistence: StagedPagePersistenceManager, moshi: Moshi) {
    private val stringsAdapter = moshi.adapter<List<String>>(Types.newParameterizedType(List::class.java, String::class.java))

    /** all of the scope, oldest first */
    val changes: Flow<List<StagedPage>> = persistence.observeAll().map { list -> list.map { it.toModel() }.filter { it.isKnown } }

    fun ofOwner(owner: UploadOwner): List<StagedPage> = persistence.ofOwner(owner.origin, owner.account).map { it.toModel() }.filter { it.isKnown }

    /** those of all accounts on a server */
    fun ofOrigin(origin: String): List<StagedPage> = persistence.ofOrigin(origin).map { it.toModel() }.filter { it.isKnown }

    /** what the user gave up while its copies are still there, see [PageState.Discarded] */
    fun discarded(origin: String): List<StagedPage> = persistence.ofOrigin(origin).map { it.toModel() }.filter { !it.isKnown }

    fun get(id: String): StagedPage? = persistence.byPageId(id)?.toModel()?.takeIf { it.isKnown }

    fun put(page: StagedPage) = persistence.standardOperation().put(page.toEntity(persistence.byPageId(page.id) ?: StagedPageEntity())).let { }

    /** @return the changed record, null if there is none with this id */
    fun update(id: String, change: (StagedPage) -> StagedPage): StagedPage? = persistence.inTransaction {
        val entity = persistence.byPageId(id)?.takeIf { it.toModel().isKnown } ?: return@inTransaction null
        change(entity.toModel()).also { persistence.standardOperation().put(it.toEntity(entity)) }
    }

    fun remove(id: String) {
        persistence.byPageId(id)?.let { persistence.standardOperation().remove(it) }
    }

    fun <T> inTransaction(block: () -> T): T = persistence.inTransaction(block)

    private fun StagedPageEntity.toModel() = StagedPage(
        id = pageId,
        owner = UploadOwner(origin, account),
        kind = PageKind.of(type),
        path = path,
        title = title,
        state = PageState.of(state),
        reason = reason,
        message = message,
        sent = sent,
        finalPath = finalPath,
        finalId = finalId,
        adoption = epoch?.let { PageAdoption(it, readStrings(headsJson)) },
        renamedNotice = renamedNotice,
        earlierTextNotice = earlierTextNotice,
        createdHere = createdHere,
        settled = settled,
        formerIds = readStrings(formerIdsJson),
        failures = failures,
        retryAt = retryAt,
        doneAt = doneAt,
        createdAt = createdAt,
    )

    private fun readStrings(json: String?): List<String> = try {
        json?.let { stringsAdapter.fromJson(it) }.orEmpty()
    } catch (e: Exception) {
        Timber.e(e) { "Unreadable part of a new page: $json" }
        emptyList()
    }

    private fun StagedPage.toEntity(entity: StagedPageEntity): StagedPageEntity = entity.also {
        it.pageId = id
        it.origin = owner.origin
        it.account = owner.account
        it.type = kind.value
        it.path = path
        it.title = title
        it.state = state.value
        it.reason = reason
        it.message = message
        it.sent = sent
        it.finalPath = finalPath
        it.finalId = finalId
        it.epoch = adoption?.epoch
        it.headsJson = adoption?.let { answer -> stringsAdapter.toJson(answer.heads) }
        it.renamedNotice = renamedNotice
        it.earlierTextNotice = earlierTextNotice
        it.createdHere = createdHere
        it.settled = settled
        it.formerIdsJson = stringsAdapter.toJson(formerIds)
        it.failures = failures
        it.retryAt = retryAt
        it.doneAt = doneAt
        it.createdAt = createdAt
    }
}
