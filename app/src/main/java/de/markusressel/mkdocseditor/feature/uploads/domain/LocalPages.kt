package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.data.persistence.entity.DocumentEntity
import de.markusressel.mkdocseditor.data.persistence.entity.SectionEntity
import de.markusressel.mkdocseditor.feature.filebrowser.ui.FileBrowserViewModel.Companion.ROOT_SECTION_ID
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.PageKind
import de.markusressel.mkdocseditor.feature.uploads.data.PageState
import de.markusressel.mkdocseditor.feature.uploads.data.SentItem
import de.markusressel.mkdocseditor.feature.uploads.data.SentItemStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPageStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.notOnServer
import de.markusressel.mkdocseditor.feature.uploads.data.withinLimit
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocsrestclient.reservation.ReservationDocumentModel
import de.markusressel.mkdocsrestclient.reservation.ReservationItemModel
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import de.markusressel.mkdocsrestclient.reservation.ReservationResultModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import de.markusressel.mkdocsrestclient.sync.automerge.KeptText
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.PageAdoption
import de.markusressel.mkdocsrestclient.sync.automerge.StoredDocument
import de.markusressel.mkdocsrestclient.sync.automerge.hexToBytes
import de.markusressel.mkdocsrestclient.sync.automerge.newStoredPage
import de.markusressel.mkdocsrestclient.sync.automerge.randomActorId
import de.markusressel.mkdocsrestclient.sync.automerge.UnreadableCopyException
import de.markusressel.mkdocsrestclient.sync.automerge.loadOrNull
import de.markusressel.mkdocsrestclient.sync.automerge.textOrNull
import de.markusressel.mkdocsrestclient.sync.automerge.withFormer
import de.markusressel.mkdocsrestclient.sync.automerge.withLineFeeds
import java.io.IOException
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.WeakHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull

/** How a page goes on whose copy could not be read, see [LocalPages.onUnreadable] */
internal enum class UnreadableCopy {
    /** it works again */
    Readable,

    /** The server does not have the page: it shows the stored text until the user or its new id brings it further, see [StagedPage] */
    StoredText,

    /** The copy was damaged and is in the backups. The page starts again from the server, see [KeptText.ofDamagedCopy] */
    SetAside,

    /** the storage does not give the copy now, which stays */
    NotNow,
}

/** Placeholder of a folder that is not on the server and was not created here either, see [LocalPages.syncRows] */
private const val MISSING_FOLDER_PREFIX = "missing:"

/** whether the id is that of a folder only shown to hold refused pages: the server has no such folder */
internal fun isMissingFolder(sectionId: String): Boolean = sectionId.startsWith(MISSING_FOLDER_PREFIX)

/**
 * The pages and folders of one server and account that this device has and the server does not: created here and not
 * registered yet, refused, or deleted there while text of them had not arrived (docs/offline-resources.md section 7 of
 * the backend).
 *
 * A record ([StagedPage]) says what happens to the page. Its text is in its local copy, which the open session or, with
 * none open, this class changes. The rows in the stored tree and the text for the search follow from both.
 *
 * What spans several stores is written so that the app can end after every step: first the records with everything that
 * is in the database, in one transaction, including the text. Then the copy, which is built again from that text when
 * it is missing, see [repair]. What gives way goes last, except for what the user gives up: its record says so first.
 *
 * Whether the copy of a page has the answer of the server is only ever read from the copy. One that has not can't sync,
 * so its record stays until it has.
 *
 * Everything here reads or writes storage, so nothing may be called on the main thread.
 */
internal class LocalPages(
    val owner: UploadOwner,
    private val records: StagedPageStore,
    private val pages: PageStore,
    private val copies: LocalDocumentStore,
    private val uploads: StagedUploadStore,
    private val sentItems: SentItemStore,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Long = System::currentTimeMillis,
    /** tells what came first, see [LocalPages.ticks]; replaced in tests */
    private val ticks: () -> Long = Companion::ticks,
) {
    /**
     * Held by everything that changes records and copies together. Not the lock of the copies themselves: the main thread
     * takes that one to save an open page, and must not wait for a tree.
     */
    private val shared: Shared = sharedBy(copies)
    private val lock: Any get() = shared

    fun all(): List<StagedPage> = if (owner.isNobody) records.ofOrigin(owner.origin) else records.ofOwner(owner)

    /**
     * What nobody created on a server is the first account's that signs in there. Work that began before goes on for that
     * account: an open page, for example.
     */
    private fun isOurs(page: StagedPage) = page.owner == owner || (owner.isNobody && page.owner.origin == owner.origin)

    /** whose pages these are now, see [isOurs] */
    private val ownerNow: UploadOwner get() = if (owner.isNobody) all().firstOrNull()?.owner ?: owner else owner

    /** the pages the server refused or deleted */
    fun rejectedIds(): Set<String> = all().filter { it.state == PageState.Rejected }.mapTo(mutableSetOf()) { it.id }

    fun get(id: String): StagedPage? = records.get(id)?.takeIf(::isOurs)

    fun observe(id: String): Flow<StagedPage?> =
        records.changes.map { list -> list.firstOrNull { it.id == id && isOurs(it) } }.distinctUntilChanged()

    /** @return the id a page or folder has now, of one that may have got another since */
    fun currentIdOf(id: String): String {
        // the server has the folder of a refused page again
        if (isMissingFolder(id)) return folderAt(id.removePrefix(MISSING_FOLDER_PREFIX))?.id ?: id
        val record = all().firstOrNull { it.id == id || id in it.formerIds } ?: return folderInPlaceOf(id) ?: id
        if (record.isPage || pages.sections.findById(record.currentId) != null) return record.currentId
        // the tree of the server has a folder at its path, and the two merge before the server answers
        return folderAt(finalFolders().finalPath(record.currentPath))?.id ?: record.currentId
    }

    /** the folder at the path of one the server no longer has: a new one there, or the one that holds pages of this device */
    private fun folderInPlaceOf(id: String): String? {
        if (pages.sections.findById(id) != null) return null
        return synchronized(lock) { shared.goneFolders[id] }?.let(::folderAt)?.id
    }

    private fun folderAt(path: String): SectionEntity? =
        path.split('/').fold(pages.sections.findById(ROOT_SECTION_ID)) { folder, name -> folder?.subsections?.firstOrNull { it.name == name } }

    /** waits for what the server answered to the registration of a page. The record can end before anyone looked at it. */
    suspend fun awaitAdoption(id: String): PageAdoption =
        observe(id).filter { it == null || it.state == PageState.Done }.mapNotNull { it?.adoption ?: adoptionInCopy(id) }.flowOn(Dispatchers.IO).first()

    private fun adoptionInCopy(id: String): PageAdoption? =
        load(id)?.takeUnless { it.isUnregistered }?.let { PageAdoption(it.epoch, it.serverHeads) }

    // --- creating

    /**
     * Creates a page or folder on this device. It goes to the server with the next registration.
     *
     * @param folderId the folder it goes into, one of the stored tree
     * @throws Exception when it could not be stored; then nothing of it stays
     */
    fun create(kind: PageKind, name: String, folderId: String): String {
        synchronized(lock) {
            // the folder can get another id while the user types the name
            val folder = requireNotNull(pages.sections.findById(folderId) ?: pages.sections.findById(currentIdOf(folderId))) { "No folder $folderId in the stored tree" }
            val id = newId()
            val path = StagedPage.pathIn(pathOf(folder), name, kind)
            val page = StagedPage(id = id, owner = ownerNow, kind = kind, path = path, createdAt = clock())
            records.inTransaction {
                records.put(page)
                if (page.isPage) pages.contents.insertOrUpdate(documentId = id, text = PageTemplate.textOf(path))
                syncRows()
            }
            if (page.isPage) {
                try {
                    copies.create(id, PageTemplate.textOf(path), owner.origin)
                } catch (e: Exception) {
                    Timber.e(e) { "Could not store the new page $path" }
                    records.inTransaction { forget(page) }
                    throw e
                }
            }
            return id
        }
    }

    // --- the tree

    /**
     * Stores a new tree of the server, with the local pages and folders added
     *
     * @param requestedAt when the tree was asked for, in [LocalPages.ticks]: what the server took later can be missing in it
     */
    fun storeTree(root: SectionEntity, requestedAt: Long) {
        synchronized(lock) {
            records.inTransaction {
                val before = pages.documents.standardOperation().all.filter { !it.local }
                val treeIds = mutableSetOf<String>()
                fun collect(section: SectionEntity) {
                    treeIds += section.id
                    section.documents.forEach { treeIds += it.id }
                    section.subsections.forEach(::collect)
                }
                collect(root)
                // while their folders are still stored
                val gone = before.filter { it.id !in treeIds }.associate { it.id to it.asGone() }
                val places = placesToRemember(before)
                shared.gonePages += gone
                pages.sections.standardOperation().all.filter { !it.local && it.id !in treeIds }.forEach { shared.goneFolders[it.id] = pathOf(it) }
                pages.sections.insertOrUpdateRoot(root) {
                    settle(treeIds, gone, requestedAt)
                    keepLostPages(treeIds, gone, requestedAt)
                    settleGivenUp(treeIds, requestedAt)
                    addRows()
                }
                places.forEach { (id, path) -> if (pathOfRow(id) != path) pages.contents.rememberPath(id, path) }
            }
        }
    }

    /**
     * Where pages are whose links this device may still have to name to the server. A link that was written before the
     * page moved leads to the right place only from there.
     */
    private fun placesToRemember(documents: List<DocumentEntity>): Map<String, String> {
        val unsent = copies.unsyncedIds.value
        // the links to a new page are searched in all pages, see [linksTo]
        val all = all().any { it.isPage && it.waitsForServer }
        if (unsent.isEmpty() && !all) {
            pages.contents.forgetPaths()
            return emptyMap()
        }
        return documents.filter { all || it.id in unsent }.associate { it.id to it.path }
    }

    private val DocumentEntity.path: String get() = StagedPage.pathIn(pathOf(parentSection.target), name, PageKind.Page)

    private fun pathOfRow(id: String): String? = pages.documents.findById(id)?.path

    /** the tree of the server is newer than what is known about these */
    private fun settle(treeIds: Set<String>, gone: Map<String, GonePage>, requestedAt: Long) = all().forEach { page ->
        val listed = page.currentId in treeIds
        when {
            // it is back: restored on the server, or a tree without it was wrong
            page.isDeletedOnServer -> if (listed && !isOlder(requestedAt, page.id)) {
                // one that was on the server before goes on like any other page there, also with its unsent text
                if (page.createdHere && isUnregistered(page.id)) registerAgain(page.id)
                else records.update(page.id) { it.copy(state = PageState.Done, reason = null, message = null, settled = true, doneAt = clock()) }
            }
            page.reason == REASON_UNREADABLE -> if (listed) onUnreadableOnServer(page)
            page.state != PageState.Done || page.settled -> Unit
            listed || !page.isPage -> if (listed || !isOlder(requestedAt, page.id)) records.update(page.id) { it.copy(settled = true) }
            !isOlder(requestedAt, page.id) -> {
                val unsent = hasUnsentText(page.id)
                records.update(page.id) { if (unsent) it.deletedOnServer(it.currentPath, gone[page.id]?.title, requestedAt) else it.copy(settled = true) }
            }
        }
    }

    /**
     * What this device knows of the page is newer than a tree asked for at [requestedAt]. Only known while the app runs:
     * after a restart every tree is newer. Not by the time of the device, which can be set back.
     */
    private fun isOlder(requestedAt: Long, id: String): Boolean = shared.saidAt[id]?.let { requestedAt < it } == true

    /** A page the user gave up is not back because a tree from before still has it. One that a newer tree has is. */
    private fun settleGivenUp(treeIds: Set<String>, requestedAt: Long) {
        val (older, back) = shared.givenUp.filter { it in treeIds }.partition { isOlder(requestedAt, it) }
        shared.givenUp -= back.toSet()
        older.forEach(::removeRow)
    }

    private fun removeRow(id: String) {
        pages.documents.findById(id)?.let { pages.documents.standardOperation().remove(it) }
    }

    /**
     * The copy of a page that is opened could not be read several times in a row: decides how the page goes on. Nothing
     * replaces the copy unless it is damaged for good, and then its bytes go to the backups.
     *
     * @throws Exception when that could not be stored; the copy stays then
     */
    fun onUnreadable(id: String): UnreadableCopy = synchronized(lock) {
        val error = readError(id) ?: return UnreadableCopy.Readable
        if (!error.isDamage) return UnreadableCopy.NotNow
        val page = get(id)
        when {
            page == null || page.state == PageState.Done -> setDamagedAside(id)
            page.reason != ReservationReason.PAGE_DELETED && pages.documents.findById(id)?.local == false -> onUnreadableOnServer(page)
            else -> {
                // like when it registers, see [prepare]
                shared.unreadable[id] = MAX_READS
                if (page.state == PageState.Staged) reject(id, if (page.sent) REASON_UNREADABLE else ReservationReason.ID_EXISTS, null)
                return UnreadableCopy.StoredText
            }
        }
        if (copies.contains(id)) UnreadableCopy.NotNow else UnreadableCopy.SetAside
    }

    /** The text the device has of the page may hold edits the server does not have, so the one of the server must not replace it unnoticed */
    private fun setDamagedAside(id: String) {
        val text = pages.contents.findByDocumentId(id)?.text
        // first, so that nothing is lost when the app ends in between
        if (!text.isNullOrBlank()) copies.keepText(KeptText(id, text, clock(), owner.origin, ofDamagedCopy = true))
        copies.keepAside(id)
    }

    /** The server has a page whose registration got no answer, and whose copy could not be read since: never a second one */
    private fun onUnreadableOnServer(page: StagedPage) {
        val error = readError(page.id) ?: return registerAgain(page.id)
        // again with the next tree
        if (!error.isDamage) return
        try {
            setDamagedAside(page.id)
        } catch (e: IOException) {
            // again with the next tree
            Timber.e(e) { "Could not move the unreadable copy of ${page.path} out of the way" }
            return
        }
        wasReadable(page.id)
        records.update(page.id) {
            it.copy(state = PageState.Done, reason = null, message = null, settled = true, earlierTextNotice = true, doneAt = clock())
        }
    }

    /** The server has the page, but its answer never arrived here: the same registration gives the same answer again */
    private fun registerAgain(id: String) {
        records.update(id) { it.retried().copy(sent = true, adoption = null, settled = false) }
    }

    private fun DocumentEntity.asGone() = GonePage(path, title)

    /** @param at when the server said so, in [LocalPages.ticks] */
    private fun StagedPage.deletedOnServer(path: String, title: String?, at: Long): StagedPage {
        shared.saidAt[id] = at
        return rejected(ReservationReason.PAGE_DELETED)
            .copy(path = path, title = title ?: this.title, finalPath = null, adoption = null, settled = false, doneAt = clock())
    }

    /**
     * Pages the server does not have any more, while this device has text of them that never arrived there
     *
     * @param gone the pages the last tree still had
     */
    private fun keepLostPages(treeIds: Set<String>, gone: Map<String, GonePage>, requestedAt: Long) {
        val candidates = gone.keys + copies.unsyncedIds.value + copies.keptTextIds.value
        if (candidates.isEmpty()) return
        val known = (all() + records.discarded(owner.origin)).flatMapTo(mutableSetOf()) { it.formerIds + it.id + it.currentId }
        candidates.filter { it !in treeIds && (it !in known || records.get(it)?.settled == true) }.forEach { id ->
            val copy = load(id)
            // a copy that does not name its server can be one of another
            if (copy?.origin != owner.origin || !hasUnsentText(id, copy)) return@forEach
            keepLostPage(id, gone[id], readableTextOf(id).orEmpty(), requestedAt)
        }
    }

    /** @param gone null when no tree of this device had the page any more: then the title in its text names it */
    private fun keepLostPage(id: String, gone: GonePage?, text: String, at: Long) {
        val page = StagedPage(
            id = id, owner = ownerNow, kind = PageKind.Page, path = gone?.path ?: recoveredPath(text), createdHere = false, createdAt = clock(),
        )
        Timber.w { "The server no longer has ${page.path}, its text stays on this device" }
        records.put(page.deletedOnServer(page.path, gone?.title, at))
        pages.contents.insertOrUpdate(documentId = id, text = text)
    }

    /**
     * The server said that it does not have an open or uploading page any more. The page stays when text of it never
     * arrived there, and when the user has it open and did not delete it here: it must not vanish while they read it.
     *
     * @param text what the editor shows of it, null when no editor has it open
     * @param always the user wants to go on with it
     */
    fun onDeletedOnServer(id: String, text: String? = null, always: Boolean = false) {
        synchronized(lock) {
            val known = get(id)
            val row = pages.documents.findById(id)
            // a tree that came first took the row away
            val gone = row?.asGone() ?: shared.gonePages[id]
            val readByUser = text != null && id !in shared.deletedHere
            if (!always && !readByUser && !hasUnsentText(id)) return
            records.inTransaction {
                if (known != null) {
                    records.update(id) { it.deletedOnServer(it.currentPath, gone?.title, ticks()) }
                } else {
                    keepLostPage(id, gone, text ?: readableTextOf(id).orEmpty(), ticks())
                    // the tree of the server still has the row, but its last word is that the page is gone
                    row?.let { pages.documents.standardOperation().remove(it) }
                }
                syncRows()
            }
        }
    }

    /** The user deletes these pages on this device, so nothing of them has to stay but text that never arrived */
    fun onDeletingHere(ids: Collection<String>) = synchronized(lock) { shared.deletedHere += ids }

    /** the server did not delete them after all, see [onDeletingHere] */
    fun onNotDeletedHere(ids: Collection<String>) = synchronized(lock) { shared.deletedHere -= ids.toSet() }

    private fun recoveredPath(text: String): String {
        val title = PageTemplate.titleIn(text) ?: text.lineSequence().firstOrNull { it.startsWith("# ") }?.removePrefix("# ")
        val name = title.orEmpty().filterNot { it in "/\\\u0000" }.trim().trimStart('.').take(MAX_RECOVERED_NAME)
        return StagedPage.pathIn("", name.ifEmpty { "recovered" }, PageKind.Page)
    }

    /** Makes the stored tree show the records as they are now. In one transaction with the change of the records. */
    private fun syncRows() {
        pages.sections.removeLocal()
        addRows()
        pages.sections.touchRoot(ROOT_SECTION_ID)
    }

    /**
     * Adds the rows of what the tree of the server does not have. Folders are found by path, like the server does. One that
     * is not there (deleted or renamed on the server, or refused) is added too, so nothing in it can vanish.
     *
     * @return the ids of the pages whose text stays
     */
    private fun addRows(): Set<String> {
        val shown = all().filter { it.isLocal }
        if (shown.isEmpty()) return emptySet()
        val root = pages.sections.findById(ROOT_SECTION_ID) ?: return shown.filter { it.isPage }.mapTo(mutableSetOf()) { it.id }

        val byPath = mutableMapOf("" to root)
        fun index(section: SectionEntity, path: String) {
            section.subsections.forEach { child ->
                val childPath = if (path.isEmpty()) child.name else "$path/${child.name}"
                byPath[childPath] = child
                index(child, childPath)
            }
        }
        index(root, "")
        val moved = finalFolders()
        fun folderAt(path: String): SectionEntity = byPath[path] ?: run {
            val parent = folderAt(path.substringBeforeLast('/', ""))
            pages.sections.addLocalSection(parent, MISSING_FOLDER_PREFIX + path, path.substringAfterLast('/')).also { byPath[path] = it }
        }

        shown.filter { !it.isPage }.sortedBy { it.path.count { char -> char == '/' } }.forEach { folder ->
            val path = moved.finalPath(folder.currentPath)
            // the folders merge, also on the server
            if (path in byPath || pages.sections.findById(folder.currentId) != null) return@forEach
            val parent = folderAt(path.substringBeforeLast('/', ""))
            byPath[path] = pages.sections.addLocalSection(parent, folder.currentId, path.substringAfterLast('/'))
        }
        val local = mutableSetOf<String>()
        shown.filter { it.isPage }.forEach { page ->
            local += page.id
            // the answer to its registration got lost, but the tree has it already
            if (pages.documents.findById(page.id) != null) return@forEach
            val text = pages.contents.findByDocumentId(page.id)?.text.orEmpty()
            val metaTitle = PageTemplate.titleIn(text)
            pages.sections.addLocalDocument(
                folderAt(moved.finalPath(page.currentPath).substringBeforeLast('/', "")),
                DocumentEntity(
                    id = page.id,
                    name = page.name,
                    filesize = text.toByteArray().size.toLong(),
                    modtime = Date(maxOf(page.createdAt, page.doneAt)),
                    title = metaTitle ?: page.title ?: PageTemplate.titleOf(page.currentPath),
                    metaTitle = metaTitle,
                    local = true,
                ),
            )
        }
        return local
    }

    /** the folders the server put elsewhere than requested, by the path they were requested with */
    private fun finalFolders(): Map<String, String> = all()
        .filter { !it.isPage && it.finalPath != null && it.finalPath != it.path }
        .associate { it.path to it.currentPath }

    /** @return [path] with the folder it is in as the server named it */
    private fun Map<String, String>.finalPath(path: String): String {
        if (isEmpty()) return path
        var folder = path.substringBeforeLast('/', "")
        while (folder.isNotEmpty()) {
            this[folder]?.let { return it + path.removePrefix(folder) }
            folder = folder.substringBeforeLast('/', "")
        }
        return path
    }

    private fun pathOf(section: SectionEntity?): String =
        generateSequence(section) { it.parentSection.target }.filter { it.id != ROOT_SECTION_ID }.map { it.name }.toList()
            .asReversed().joinToString("/")

    /** the text of a page, and what the device kept aside of it */
    fun textsOf(id: String): List<KeptText> {
        val text = readableTextOf(id)
        return listOfNotNull(text?.let { KeptText(id, it, clock(), owner.origin) }) + copies.keptTexts(id)
    }

    fun pageAt(path: String): String? = pages.documents.standardOperation().all
        .firstOrNull { !it.local && it.path == path }?.id

    // --- registering

    /** what goes to the server now, in the order it wants: a folder before what is in it */
    fun due(): List<StagedPage> {
        val now = clock()
        val (pages, folders) = all().filter { it.isDue(now) }.partition { it.isPage }
        return folders.sortedBy { it.path.count { char -> char == '/' } } + pages
    }

    /** whether something still goes to the server on its own */
    fun hasWaiting(): Boolean {
        val local = all()
        val unregistered = local.notOnServer()
        return local.any { it.waitsForServer } || sentItems.ofOwner(owner).any { it.hasLinksToSend(unregistered) }
    }

    /** whether the server has the page, as far as this device knows */
    fun isOnServer(id: String): Boolean = get(id)?.let { it.state == PageState.Done } ?: (pages.documents.findById(id) != null)

    /** whether neither the server nor this device has the page any more */
    fun isGone(id: String): Boolean = get(id) == null && pages.documents.findById(id) == null

    /** whether [repair] has something to do that no registration waits for */
    fun needsRepair(): Boolean = records.discarded(owner.origin).isNotEmpty() ||
        copies.unregisteredIds.value.let { ids -> all().any { it.isPage && it.state == PageState.Done && it.id in ids } }

    /** a page [upload] was staged from is not on the server, which would refuse the file without it */
    fun holdsBack(upload: StagedUpload): Boolean =
        upload.documents.any { link -> get(link.id)?.let { it.state != PageState.Done } == true }

    /**
     * Makes the registration of [page], and notes that it may reach the server from now on
     *
     * @return null when it can't be sent: it is refused, with a reason the user sees, or gone, or its copy can't be read.
     * That never keeps the others waiting.
     * @param writers those of all pages of this registration
     */
    fun prepare(page: StagedPage, writers: LinkWriters? = null): ReservationItemModel? {
        val item = try {
            if (page.isPage) withWriters(writers) { pageItem(page, it) } ?: return null else ReservationItemModel(page.id, page.kind.value, page.path)
        } catch (e: Exception) {
            Timber.e(e) { "Could not read the copy of the new page ${page.path}" }
            // it can work again in a moment. Otherwise it goes on with the stored text, as a new page: only the one who
            // has it open, or nobody, can replace its copy, see [renew]. The server may have it already: then it could
            // be there twice, and only the user can tell
            val reason = if (get(page.id)?.sent == true) REASON_UNREADABLE else ReservationReason.ID_EXISTS
            when {
                countUnreadable(page.id) -> reject(page.id, reason, null)
                // it will not work later either: the user hears of it soon, see [rereadsSoon]
                e.isDamage -> records.update(page.id) { it.copy(retryAt = clock() + READ_AGAIN_MS) }
                else -> failed(page.id)
            }
            return null
        }
        wasReadable(page.id)
        return item.takeIf { records.update(page.id) { it.copy(sent = true) } != null }
    }

    /** whether a page waits [READ_AGAIN_MS] until its damaged copy is read again */
    fun rereadsSoon(): Boolean {
        val soon = clock().let { it + 1..it + READ_AGAIN_MS }
        val unreadable = synchronized(lock) { shared.unreadable.keys.toSet() }
        return all().any { it.state == PageState.Staged && it.id in unreadable && it.retryAt in soon }
    }

    private fun pageItem(page: StagedPage, writers: LinkWriters): ReservationItemModel? {
        val copy = copyToRegister(page)
        val links = linksTo(page, writers)
        if (copy.documentState.size > MAX_STATE_BYTES || textOf(copy).toByteArray().size > MAX_TEXT_BYTES) {
            Timber.w { "${page.path} is too large to register: ${copy.documentState.size} bytes" }
            reject(page.id, ReservationReason.TOO_LARGE, null)
            return null
        }
        return ReservationItemModel(
            reservationId = page.id,
            type = page.kind.value,
            path = page.path,
            documentState = Base64.getEncoder().encodeToString(copy.documentState),
            documents = links.map { it.toModel() },
        ).also { synchronized(lock) { shared.registeredLinks[page.id] = links } }
    }

    /** @throws Exception when there is a copy that can't be read now: the stored text can be older */
    private fun copyToRegister(page: StagedPage): StoredDocument {
        val copy = if (copies.contains(page.id)) readCopy(page.id) else rebuildCopy(page)
        if ('\r' !in textOf(copy)) return copy
        // the server refuses it. By another actor: the page can be open, and its session goes on with the one of the copy
        copies.update(page.id) { stored -> (stored ?: copy).changedTo(textOf(stored ?: copy).withLineFeeds(), asOther = true) }
        return readCopy(page.id)
    }

    /**
     * As in a session, the edits of a page the server has are those of a new actor, see [StoredDocument.formerActors]
     *
     * @param asOther the user did not write this change
     */
    private fun StoredDocument.changedTo(text: String, asOther: Boolean = false): StoredDocument {
        val newActorId = if (asOther || isUnregistered) actorId else randomActorId()
        return AutomergeTextDocument.load(documentState, if (asOther) null else newActorId.hexToBytes()).use { document ->
            document.applyLocalText(text)
            StoredDocument(
                document.save(), newActorId, epoch, serverHeads, document.headsHex, origin, serverHeadsUnusable,
                lastEditAt = if (asOther) lastEditAt else clock(),
                formerActors = if (newActorId == actorId) formerActors else formerActors.withFormer(actorId),
            )
        }
    }

    /**
     * The links this device wrote to a page the server does not have. When the page gets another name, the server rewrites
     * them; without them they would lead to the page that has the name.
     */
    private fun linksTo(page: StagedPage, writers: LinkWriters): List<LinkingPage> {
        // the part of the name that every way to write the link has, also an escaped one
        val name = page.name.split(NAME_BREAKS).maxBy { it.length }
        return pages.contents.storedSince(page.createdAt)
            .filter { it.documentId != page.id && it.text.contains(name) }
            .flatMap { content ->
                val links = LinkDestinations.byTarget(placesOf(content.documentId), content.text)[page.path] ?: return@flatMap emptyList()
                writers.actorsOf(content.documentId).flatMap { actorId -> links.map { LinkingPage(content.documentId, actorId, it.pagePath, it.destination) } }
            }
            .let(writers::only)
            .withinLimit()
    }

    /**
     * A page can have a new actor for each time it was open. The server keeps a limited number of them for an item, so its
     * registration names only those who wrote a link to it that is still in the text. That includes links the server has
     * already: the page can have synced while the item could not register. And the newest actors, who can have written one
     * that is not in the stored copy yet.
     *
     * Many files can be linked from one page, so one instance serves a whole registration: it reads the copy of a page once,
     * until [clear]. It is not thread-safe, and holds native memory until it is closed.
     */
    inner class LinkWriters : AutoCloseable {
        private val stored = mutableMapOf<String, StoredDocument?>()
        private val written = mutableMapOf<Pair<String, String>, Set<String>>()

        /** the documents used last: they are large, and most files are linked from the same few pages */
        private val open = LinkedHashMap<String, OpenPage>(16, 0.75f, true)

        fun copyOf(id: String): StoredDocument? = stored.getOrPut(id) { load(id) }

        /**
         * who can have written a link in a page, the newest first: a new actor reaches the stored copy a moment later than
         * [onLineageChanged]
         */
        fun actorsOf(id: String): List<String> {
            val copy = copyOf(id)
            if (copy == null || copy.isFromOtherServer(owner.origin)) return emptyList()
            return (listOfNotNull(newestActorOf(id), copy.actorId) + copy.formerActors.asReversed()).distinct()
        }

        /** @throws Exception when the copy can't be read */
        fun writersOf(id: String, destination: String): Set<String> = written.getOrPut(id to destination) {
            val copy = copyOf(id) ?: return@getOrPut emptySet()
            pageOf(id, copy).let { it.document.writersOf(destination, it.text) }
        }

        private fun pageOf(id: String, copy: StoredDocument): OpenPage = open[id] ?: run {
            if (open.size >= MAX_OPEN_DOCUMENTS) open.remove(open.keys.first())?.document?.close()
            val document = AutomergeTextDocument.load(copy.documentState)
            OpenPage(document, document.text).also { open[id] = it }
        }

        /** @return [links] without those of the other actors */
        fun only(links: List<LinkingPage>): List<LinkingPage> = links.groupBy { it.id }.flatMap { (id, ofPage) ->
            if (ofPage.distinctBy { it.actorId }.size == 1) return@flatMap ofPage
            val copy = copyOf(id) ?: return@flatMap ofPage
            val newest = setOfNotNull(newestActorOf(id), copy.actorId)
            try {
                ofPage.filter { it.actorId in newest || it.actorId in writersOf(id, it.destination) }
            } catch (e: Exception) {
                Timber.e(e) { "Could not read who wrote the links in $id" }
                ofPage
            }
        }

        /** the copies can have changed since */
        fun clear() {
            stored.clear()
            written.clear()
            open.values.forEach { it.document.close() }
            open.clear()
        }

        override fun close() = clear()
    }

    /** @param writers those of a whole registration, null for this [block] alone */
    private inline fun <T> withWriters(writers: LinkWriters?, block: (LinkWriters) -> T): T =
        if (writers != null) block(writers) else LinkWriters().use(block)

    private fun newestActorOf(id: String): String? = synchronized(lock) { shared.actors[owner to id] }

    /**
     * Names the actors who wrote a link to a waiting file and are not in its registration, so it registers again with them.
     * [onActorAdded] does that at the first edit of a session, but the app can end after the page was saved with that edit
     * and before the file was, or the file could not be saved. Call before a page syncs.
     */
    fun addMissingActors() {
        val waiting = uploads.ofOwner(owner).filter { it.replace == null && it.state != StagedState.Rejected }
        if (waiting.isEmpty()) return
        val byPage = waiting.flatMap { upload -> upload.links.map { it.id }.distinct().map { it to upload } }.groupBy({ it.first }, { it.second })
        LinkWriters().use { writers ->
            byPage.forEach { (id, files) ->
                try {
                    addMissingActors(id, files, writers)
                } catch (e: Exception) {
                    // the page syncs without them: the server then leaves these links alone when it renames the file
                    Timber.e(e) { "Could not look for the actors that wrote the links in $id" }
                }
            }
        }
    }

    private fun addMissingActors(id: String, files: List<StagedUpload>, writers: LinkWriters) {
        // the page started a new history, and its files got that actor. The old copy names actors the server no longer knows.
        val epoch = synchronized(lock) { shared.epochs[owner to id] }
        if (epoch != null && writers.copyOf(id)?.epoch != epoch) return
        val actors = writers.actorsOf(id)
        val linksOf = files.associate { file -> file.reservationId to file.links.filter { it.id == id } }
        if (linksOf.values.all { links -> links.mapTo(mutableSetOf()) { it.actorId }.containsAll(actors) }) return
        // most of the actors only wrote other text: reading that once is enough
        val looked = LookedForWriters(actors.firstOrNull(), writers.copyOf(id)?.heads, linksOf)
        if (synchronized(lock) { shared.lookedForWriters[owner to id] } == looked) return
        val newest = newestActorOf(id)
        linksOf.forEach { (reservationId, links) ->
            val missing = (actors - links.mapTo(mutableSetOf()) { it.actorId }).filter { actorId ->
                // the link can be missing in the stored copy still
                actorId == newest || links.any { actorId in writers.writersOf(id, it.destination) }
            }
            if (missing.isNotEmpty()) {
                Timber.w { "$reservationId registers again with ${missing.size} actors that wrote a link to it in $id" }
                uploads.addActors(reservationId, id, missing)
            }
        }
        synchronized(lock) { shared.lookedForWriters[owner to id] = looked }
    }

    private val StagedUpload.links: List<LinkingPage> get() = documents + addedLinks

    /**
     * Where a page is and was, the former places first: the server knows by itself where the page is.
     *
     * @return empty for a page that is gone
     */
    private fun placesOf(id: String): List<String> {
        val current = get(id)?.currentPath ?: pathOfRow(id) ?: return emptyList()
        return (pages.contents.formerPathsOf(id) - current) + current
    }

    private fun LinkingPage.toModel() = ReservationDocumentModel(id = id, actorId = actorId, path = path, destination = destination)

    /**
     * The text of a page is that of a new actor now. The server rewrites only links of the actors it knows, so everything
     * the page links to registers again, also what the server has already (docs/offline-resources.md section 5 of the
     * backend).
     *
     * What the server has already can have another name since, and something else its old one. A link to the old name that
     * was typed after that means the other thing, and the server would change it. So all edits it does not have must be from
     * before: a link that is left alone can be seen, one that leads to the wrong page can't.
     *
     * @param owner whose files and pages these are now
     * @param text of the page, null when it stayed as it was
     * @return whether something has to register again
     */
    fun onLineageChanged(owner: UploadOwner, id: String, lineage: CopyLineage, text: String?): Boolean = synchronized(lock) {
        // for the pages that register right now, or later
        shared.actors[owner to id] = lineage.actorId
        shared.epochs[owner to id] = lineage.epoch
        val links = text?.let { LinkDestinations.byTarget(placesOf(id), it) }.orEmpty()
            .mapValues { (_, written) -> written.map { LinkingPage(id, lineage.actorId, it.pagePath, it.destination) } }
        var changed = uploads.onLineageChanged(owner, id, lineage, links, clock())
        sentItems.ofOwner(owner).forEach { item ->
            val waiting = item.waiting.filter { it.id == id }
            val before = if (lineage.keepsHistory) waiting else emptyList()
            val relinked = if (text == null || item.isNamedSince(lineage.lastEditAt)) {
                (before + waiting.map { it.copy(actorId = lineage.actorId) } + links[item.path].orEmpty()).distinct()
            } else before
            if (relinked != waiting) sentItems.update(item.reservationId) { it.waitingFor(id, relinked) }
            if (relinked.isNotEmpty()) changed = true
        }
        changed
    }

    private fun SentItem.isNamedSince(lastEditAt: Long?): Boolean = StagedUpload.isFromBefore(lastEditAt, namedAt, clock())

    /**
     * Whether the page has no link to it that was typed later, see [onLineageChanged]. For links that waited: the user can
     * have gone on typing since they were noted.
     */
    private fun SentItem.isNamedSinceEditsOf(id: String, copy: StoredDocument?): Boolean {
        if (copy == null) return !copies.contains(id)
        return !copy.hasUnsyncedChanges || isNamedSince(copy.lastEditAt)
    }

    /** Gives up the waiting links of a page that has later edits, as long as its copy still tells */
    private fun dropLaterLinks(id: String) {
        val copy by lazy { load(id) }
        sentItems.ofOwner(owner).filter { item -> item.waiting.any { it.id == id } && !item.isNamedSinceEditsOf(id, copy) }
            .forEach { item -> sentItems.update(item.reservationId) { it.waitingFor(id, emptyList()) } }
    }

    /**
     * The next edits of a page are those of another actor, and those before stay as they are. A link typed from now on to a
     * file or page the server does not have yet must reach it with that actor. What the server has already can have
     * another name, so a link typed now means what has the name now.
     *
     * @return whether something has to register again
     */
    fun onActorAdded(owner: UploadOwner, id: String, lineage: CopyLineage): Boolean = synchronized(lock) {
        // for the pages that register right now, or later
        shared.actors[owner to id] = lineage.actorId
        uploads.onActorAdded(owner, id, lineage.actorId)
    }

    /** what the server has and has to know new links to, see [onLineageChanged] */
    fun dueSent(): List<SentItem> {
        val now = clock()
        val unregistered = all().notOnServer()
        return sentItems.ofOwner(owner).filter { it.isDue(now) && it.hasLinksToSend(unregistered) }
    }

    /**
     * Makes the registration of an item the server has: only its links count (docs/offline-resources.md section 5)
     *
     * @return the item with the links that go along, null when none is left
     */
    fun prepareSent(item: SentItem, writers: LinkWriters): Pair<SentItem, ReservationItemModel>? {
        // one page the server does not have would keep the others out; its links wait until it has the page
        val (links, later) = item.waiting.filter { isOnServer(it.id) }.partition { item.isNamedSinceEditsOf(it.id, writers.copyOf(it.id)) }
        val dropped = item.waiting.filter { isGone(it.id) } + later
        if (dropped.isNotEmpty()) sentItems.update(item.reservationId) { it.without(dropped) }
        if (links.isEmpty()) return null
        val model = ReservationItemModel(
            reservationId = item.reservationId,
            type = item.type,
            path = item.path,
            sha256 = item.sha256,
            size = item.size.takeIf { item.sha256 != null },
            mimeType = item.mimeType,
            documents = writers.only(links).withinLimit().map { it.toModel() },
        )
        return item.copy(waiting = links) to model
    }

    private fun SentItem.without(links: List<LinkingPage>) = copy(waiting = waiting - links.toSet(), failures = 0, retryAt = 0)

    /**
     * Applies the answer to the registration of an item the server has
     *
     * @return false when the server does not know the item any more and took it for a new one
     */
    fun applySent(item: SentItem, result: ReservationResultModel): Boolean {
        when {
            // a page can have got another actor since
            result.state == ReservationState.DONE -> sentItems.update(item.reservationId) { it.without(item.waiting) }
            result.state == ReservationState.REJECTED && result.reason == ReservationReason.INTERNAL -> {
                Timber.w { "The server could not take the links to ${item.path} now: ${result.message}" }
                failedSent(item)
            }
            result.state == ReservationState.REGISTERED -> {
                Timber.w { "The server does not know ${item.path} any more" }
                sentItems.remove(item.reservationId)
                return false
            }
            else -> {
                Timber.w { "The server refused the links to ${item.path}: ${result.state} ${result.reason} ${result.message}" }
                dropSent(item)
            }
        }
        return true
    }

    fun failedSent(item: SentItem) = sentItems.update(item.reservationId) { it.failed(clock()) }

    /** The server never takes these links to it. Those of other pages can still wait. */
    fun dropSent(item: SentItem) = sentItems.update(item.reservationId) { it.without(item.waiting) }

    /**
     * Applies the answer to the registration of [sent]. The record first, so an answer is never lost.
     *
     * @param writers those of all answers of this registration
     */
    fun apply(sent: StagedPage, result: ReservationResultModel, writers: LinkWriters? = null) {
        synchronized(lock) {
            when (result.state) {
                ReservationState.DONE -> {
                    val epoch = result.epoch
                    if (sent.isPage && epoch == null) {
                        Timber.e { "The server took ${sent.path} but did not say its epoch" }
                        failed(sent.id)
                        return
                    }
                    shared.saidAt[sent.id] = ticks()
                    records.inTransaction {
                        // the server has these edits now, so later nothing tells when they were made
                        if (sent.isPage) dropLaterLinks(sent.id)
                        records.update(sent.id) { page ->
                            page.copy(
                                state = PageState.Done,
                                reason = null,
                                message = null,
                                finalPath = result.path ?: page.path,
                                finalId = result.id ?: page.id,
                                adoption = epoch?.let { PageAdoption(it, result.heads.orEmpty()) },
                                // also true for a page that kept its name in a folder that got another one
                                renamedNotice = page.isPage && result.renamed &&
                                    result.path?.substringAfterLast('/') != page.path.substringAfterLast('/'),
                                doneAt = clock(),
                                failures = 0,
                                retryAt = 0,
                            )
                        }
                        if (sent.isPage) withWriters(writers) { keepLinksTo(sent, result.path ?: sent.path, it) }
                        syncRows()
                    }
                    if (sent.isPage) get(sent.id)?.let(::adopt)
                }

                ReservationState.REJECTED -> when (val reason = result.reason) {
                    // nothing of it stayed on the server, which may take it later
                    ReservationReason.INTERNAL, ReservationReason.QUOTA -> {
                        Timber.w { "The server could not take ${sent.path} now: $reason ${result.message}" }
                        records.update(sent.id) { it.failed(clock()).copy(sent = false) }
                    }

                    else -> {
                        Timber.w { "The server refused ${sent.path}: $reason ${result.field} ${result.message}" }
                        reject(sent.id, reason ?: PendingRegistrations.REASON_REFUSED, result.field ?: result.message)
                    }
                }

                else -> {
                    Timber.e { "Unknown state of the registered ${sent.path}: ${result.state}" }
                    failed(sent.id)
                }
            }
        }
    }

    /** Notes a page the server has now, and what it does not know of the links to it: a page got a new actor meanwhile */
    private fun keepLinksTo(page: StagedPage, path: String, writers: LinkWriters) {
        // its own links were written there
        if (path != page.path) pages.contents.rememberPath(page.id, page.path)
        val registered = shared.registeredLinks.remove(page.id).orEmpty().mapTo(mutableSetOf()) { it.id to it.actorId }
        sentItems.add(
            SentItem(
                reservationId = page.id, owner = page.owner, type = page.kind.value, path = page.path, doneAt = clock(), namedAt = clock(),
                waiting = linksTo(page, writers).filter { (it.id to it.actorId) !in registered },
            )
        )
    }

    /** Writes the answer of the server into the copy. An open session gets it through [awaitAdoption] as well. */
    private fun adopt(page: StagedPage) {
        val adoption = page.adoption ?: return if (isUnregistered(page.id)) registerAgain(page.id) else Unit
        try {
            copies.adopt(page.id, adoption)
        } catch (e: Exception) {
            // again with the next repair, the answer is in the record
            Timber.e(e) { "Could not write the lineage of the new page ${page.id} into its copy" }
        }
    }

    /** the waiting time after an error does not count any more: the user asks for it */
    fun dueNow(id: String) {
        records.update(id) { it.copy(failures = 0, retryAt = 0) }
    }

    /**
     * The registration [prepare] made for [page] never left this device, so the server can't have it from that one
     *
     * @param page as it was before
     */
    fun notSent(page: StagedPage) {
        if (page.sent) return
        records.update(page.id) { if (it.state == PageState.Staged) it.copy(sent = false) else it }
    }

    /** no usable answer: it waits before it goes again */
    fun failed(id: String) {
        records.update(id) { it.failed(clock()) }
    }

    fun reject(id: String, reason: String, message: String?) = records.inTransaction {
        records.update(id) { it.rejected(reason, message) }
        syncRows()
    }

    // --- what the user does with one, and a new id

    /** The user tries a refused page or folder again, or creates a deleted page again */
    fun retry(id: String) {
        synchronized(lock) {
            val unreadable = get(id)?.takeIf { it.reason == REASON_UNREADABLE }
            if (unreadable != null && pages.documents.findById(id)?.local == false) return onUnreadableOnServer(unreadable)
            val readable = unreadable != null && isReadable(id)
            records.update(id) { page ->
                when {
                    readable -> page.retried().copy(sent = true)
                    page.isPage && page.reason in NEEDS_FRESH_COPY -> page.copy(reason = ReservationReason.ID_EXISTS)
                    else -> page.retried()
                }
            }
        }
    }

    fun onNoticeSeen(id: String) {
        records.update(id) { it.copy(renamedNotice = false, earlierTextNotice = false) }
    }

    /**
     * Gives a page or folder a new id, under which it registers as a new one. Only its text goes along: the server knows
     * nothing of the old history, or refused it. Only while no session has the page open, or from that session after it
     * ended.
     *
     * @param typed the text of an editor that has the page open. When the page got its new id while it opened, the text
     * goes there: a copy under the old id is not stored any more.
     * @param shown the text of the copy that an editor had in memory, for a copy that can't be read any more
     * @return the new id, also when it got one already
     * @throws Exception when it could not be stored, or the copy can't be read now
     */
    fun renew(id: String, typed: String? = null, shown: String? = null): String {
        synchronized(lock) {
            val old = get(id)?.takeIf { it.needsNewId }
                ?: return currentIdOf(id).also { if (it != id && typed != null) takeText(it, typed) }
            val id2 = newId()
            val new = StagedPage(
                id = id2, owner = old.owner, kind = old.kind, path = old.currentPath, title = old.title, formerIds = old.formerIds + old.id, createdAt = old.createdAt,
            )
            if (!old.isPage) {
                records.inTransaction {
                    records.remove(old.id)
                    records.put(new)
                    syncRows()
                }
                return id2
            }
            val readable = readableTextForNewId(old, mayFail = shown != null) ?: shown?.withLineFeeds()
            val text = readable ?: storedTextOf(old).withLineFeeds()
            val copy = newStoredPage(id2, text, owner.origin, lastEditAt = load(id)?.lastEditAt)
            records.inTransaction {
                dropLaterLinks(id)
                records.remove(old.id)
                records.put(new.copy(earlierTextNotice = old.earlierTextNotice || (readable == null && copies.contains(id))))
                pages.contents.insertOrUpdate(documentId = id2, text = text)
                pages.contents.remove(id)
                pages.moveLayout(id, id2)
                relink(id, id2, copy.actorId)
                syncRows()
            }
            copies.save(id2, copy)
            dropFormer(id, id2)
            wasReadable(id)
            return id2
        }
    }

    /**
     * @param mayFail there is another text that is as good
     * @return null when there is no copy, or one that stays unreadable: then the stored text has to do
     */
    private fun readableTextForNewId(page: StagedPage, mayFail: Boolean): String? {
        if (!copies.contains(page.id)) return null
        return try {
            textOf(readCopy(page.id)).withLineFeeds()
        } catch (e: Exception) {
            if (!mayFail && !countUnreadable(page.id)) throw e
            Timber.e(e) { "The copy of ${page.path} can't be read, it goes on with another text" }
            null
        }
    }

    /**
     * Keeps the text an editor shows, in case the copy can't be read later. Not of a page that was given up or has another
     * id by now: its text must not come back.
     */
    fun storeText(id: String, text: String) {
        synchronized(lock) {
            if (get(id) == null && pages.documents.findById(id) == null) return
            pages.contents.insertOrUpdate(documentId = id, text = text)
        }
    }

    private fun takeText(id: String, text: String) {
        val copy = load(id) ?: return
        if (textOf(copy) == text) return
        copies.update(id) { (it ?: copy).changedTo(text) }
        pages.contents.insertOrUpdate(documentId = id, text = text)
    }

    /** only failures in a row count */
    private fun wasReadable(id: String) {
        synchronized(lock) { shared.unreadable -= id }
    }

    /** @return true when the copy could not be read several times in a row, so it will not work the next time either */
    private fun countUnreadable(id: String): Boolean = synchronized(lock) {
        val times = (shared.unreadable[id] ?: 0) + 1
        shared.unreadable[id] = times
        times >= MAX_READS
    }

    /** what is linked from a page follows it to its new id */
    private fun relink(from: String, to: String, actorId: String) {
        fun List<LinkingPage>.renewed() = map { if (it.id == from) it.copy(id = to, actorId = actorId) else it }
        uploads.allWithLinkFrom(ownerNow, from).forEach { upload ->
            uploads.update(upload.reservationId) { current ->
                val relinked = current.copy(documents = current.documents.renewed(), addedLinks = current.addedLinks.renewed())
                // the registration does not name the added links
                if (relinked.documents == current.documents) relinked else relinked.restaged()
            }
        }
        sentItems.ofOwner(ownerNow).filter { item -> item.waiting.any { it.id == from } }.forEach { item ->
            sentItems.update(item.reservationId) { it.copy(waiting = it.waiting.renewed()) }
        }
    }

    /** the copy under the new id is there, so the one under the old id can go */
    private fun dropFormer(former: String, id: String) {
        val moved = copies.keptTexts(id).map { it.keptAt to it.text }
        copies.keptTexts(former).filter { (it.keptAt to it.text) !in moved }
            .forEach { copies.keepText(KeptText(id, it.text, it.keptAt, it.origin, it.ofDamagedCopy, it.typedAt)) }
        dropCopy(former)
        copies.discardKeptTexts(former)
    }

    private fun dropCopy(id: String) {
        // a page that was on the server can come back there with its id: its copy goes to the backups, like one that can't be read
        if (copies.contains(id) && !(isUnregistered(id) && isReadable(id))) copies.keepAside(id) else copies.discard(id)
    }

    private fun isReadable(id: String): Boolean = readError(id) == null

    /** @return why the copy can't be read, null when it can */
    private fun readError(id: String): Exception? = try {
        textOf(readCopy(id))
        null
    } catch (e: Exception) {
        Timber.w(e) { "The copy of $id can't be read" }
        e
    }

    /**
     * Gives up a page or folder the server does not have, and with a folder everything in it that it does not have either.
     *
     * @return false when the server has some of it, or may have: a registration can go out at any moment, see
     * [StagedPage.sent]. Then nothing is given up.
     */
    fun discard(id: String): Boolean {
        synchronized(lock) {
            // the records first: a page whose copy is missing would start again from its stored text
            val given = records.inTransaction {
                val page = get(id) ?: return@inTransaction emptyList()
                val given = listOf(page) + if (page.isPage) emptyList() else contentsOf(page)
                if (given.any { it.state == PageState.Done || (it.state == PageState.Staged && it.sent) }) return@inTransaction null
                // before the records go: an editor that sees it asks at once
                shared.givenUp += given.map { it.id }
                given.forEach { records.update(it.id) { page -> page.copy(state = PageState.Discarded) } }
                given.filter { it.isPage }.forEach { pages.contents.remove(it.id) }
                // an older tree can still have it
                given.filter { it.isDeletedOnServer }.forEach { removeRow(it.id) }
                syncRows()
                given
            } ?: return false
            given.forEach(::removeDiscarded)
            return true
        }
    }

    /** the copies of a page the user gave up, and then its record */
    private fun removeDiscarded(page: StagedPage) {
        try {
            if (page.isPage) {
                dropCopy(page.id)
                copies.discardKeptTexts(page.id)
            }
            records.remove(page.id)
        } catch (e: Exception) {
            // again with the next repair
            Timber.e(e) { "Could not remove the copy of ${page.path}, which the user gave up" }
        }
    }

    /**
     * Whether the user gave the page up. That its record is gone says nothing: it also ends when the server has the page,
     * and then the server decides about it.
     */
    fun isDiscarded(id: String): Boolean = synchronized(lock) {
        (id in shared.givenUp || records.discarded(owner.origin).any { it.id == id }) &&
            records.get(id) == null && pages.documents.findById(id)?.local != false
    }

    /** An editor had the page open when it was given up, and wrote its copy once more when it closed */
    fun dropDiscarded(id: String) {
        synchronized(lock) {
            if (!isDiscarded(id)) return
            dropCopy(id)
            copies.discardKeptTexts(id)
            pages.contents.remove(id)
        }
    }

    /** what is in a folder and not on the server either */
    fun contentsOf(folder: StagedPage): List<StagedPage> =
        all().filter { it.state != PageState.Done && it.id != folder.id && it.path.startsWith(folder.path + "/") }

    private fun forget(page: StagedPage) {
        records.remove(page.id)
        if (page.isPage) pages.contents.remove(page.id)
        syncRows()
    }

    // --- after a restart

    /**
     * Finishes what the end of the app interrupted, before a registration and at the start: copies that are missing,
     * answers that did not reach their copy, copies under earlier ids, what the user gave up, and records nothing needs any
     * more. A page it fails for does not keep it from the others.
     */
    fun repair() {
        synchronized(lock) {
            records.discarded(owner.origin).forEach(::removeDiscarded)
            dropOldLinks()
            all().forEach { page ->
                try {
                    if (page.isPage) repairPage(page)
                    if (get(page.id)?.isObsolete(clock()) == true && !lacksAnswer(page)) records.remove(page.id)
                } catch (e: Exception) {
                    Timber.e(e) { "Could not finish what was interrupted for ${page.path}" }
                }
            }
        }
    }

    /** no page of this device has a link any more that the server may have to rewrite */
    private fun dropOldLinks() {
        val now = clock()
        val allArrived = copies.unsyncedIds.value.isEmpty()
        sentItems.ofOwner(owner).filter { it.isExpired(now) || (allArrived && !it.isWaiting) }.forEach { sentItems.remove(it.reservationId) }
    }

    private fun repairPage(page: StagedPage) {
        // one the server deleted never registers under its id again, and one that gets a new id takes the stored text along
        val needsCopy = page.state != PageState.Done && !page.isDeletedOnServer && !page.needsNewId
        if (needsCopy && !copies.contains(page.id)) rebuildCopy(page)
        if (page.state == PageState.Done && lacksAnswer(page)) adopt(page)
        page.formerIds.filter { copies.contains(it) || it in copies.keptTextIds.value }.forEach { dropFormer(it, page.id) }
    }

    /** whether the copy still waits for the lineage the server started. One that can't be read may. */
    private fun lacksAnswer(page: StagedPage): Boolean =
        page.isPage && page.createdHere && (load(page.id)?.isUnregistered ?: copies.contains(page.id))

    private fun isUnregistered(id: String): Boolean = load(id)?.isUnregistered == true

    private fun rebuildCopy(page: StagedPage): StoredDocument {
        Timber.w { "The copy of the new page ${page.path} is missing, it starts again from the stored text" }
        val copy = newStoredPage(page.id, storedTextOf(page), owner.origin)
        copies.save(page.id, copy)
        uploads.onLineageChanged(page.owner, page.id, CopyLineage(copy.actorId, copy.epoch))
        return copy
    }

    // --- copies

    /** false when the storage did not give the bytes: that says nothing about the copy */
    private val Exception.isDamage: Boolean get() = this !is IOException || (this as? UnreadableCopyException)?.damaged == true

    /**
     * Stores the text the server has of a page for offline use. Not over the text of a page whose copy has edits the
     * server does not have, or can't be read and may have some: the stored text is what is left of them when the copy is
     * damaged.
     *
     * @param modtime see [PageMemory.saveText]
     * @return whether it was stored
     */
    fun storeServerText(id: String, text: String, modtime: Long? = null): Boolean = synchronized(lock) {
        if (copies.contains(id) && load(id)?.hasUnsyncedChanges != false) return false
        pages.contents.insertOrUpdate(documentId = id, text = text, modtime = modtime)
        true
    }

    private fun hasUnsentText(id: String, copy: StoredDocument? = load(id)): Boolean =
        (if (copy == null) copies.contains(id) else copy.hasUnsyncedChanges) || id in copies.keptTextIds.value

    private fun storedTextOf(page: StagedPage): String = pages.contents.findByDocumentId(page.id)?.text ?: PageTemplate.textOf(page.path)

    /** @throws Exception when the copy can't be read now */
    private fun readCopy(id: String): StoredDocument = copies.load(id) ?: throw IOException("The copy of $id is empty or gone")

    private fun load(id: String): StoredDocument? = copies.loadOrNull(id)

    private fun textOf(copy: StoredDocument): String = AutomergeTextDocument.load(copy.documentState).use { it.text }

    /** the text of the copy, or what the database has of it */
    private fun readableTextOf(id: String): String? = copies.textOrNull(id) ?: pages.contents.findByDocumentId(id)?.text

    companion object {
        /** how many pages [LinkWriters] keeps open */
        private const val MAX_OPEN_DOCUMENTS = 4

        /** The time for [storeTree]: only goes forward, also when the clock of the device is set, and starts again with the app */
        fun ticks(): Long = System.nanoTime()

        /** set by this app: the copy of a page can't be read, and the server may have the page already */
        const val REASON_UNREADABLE = "copy-unreadable"

        /**
         * the server never takes the id of a deleted page again, and refuses this history of the page for good. A new id
         * comes with a new copy made from the text, see [renew]
         */
        private val NEEDS_FRESH_COPY = setOf(
            ReservationReason.PAGE_DELETED, ReservationReason.INVALID_DOCUMENT, ReservationReason.FOREIGN_ACTOR, ReservationReason.TOO_LARGE,
            REASON_UNREADABLE,
        )

        /** the server takes no larger pages, see docs/offline-resources.md section 7 */
        private const val MAX_TEXT_BYTES = 512 * 1024
        private const val MAX_STATE_BYTES = 4 * 1024 * 1024
        private const val MAX_RECOVERED_NAME = 80

        /** a copy that can't be read this often in a row is broken */
        private const val MAX_READS = 3

        /** between them, so that they end within a minute */
        const val READ_AGAIN_MS = 20_000L
        private val NAME_BREAKS = Regex("[^\\p{L}\\p{N}_-]+")

        /** one per wiki: each [BoundWiki] has an instance of this class, but all of a wiki share the store of the copies */
        private val sharedOfWikis = WeakHashMap<LocalDocumentStore, Shared>()

        private fun sharedBy(copies: LocalDocumentStore): Shared = synchronized(sharedOfWikis) { sharedOfWikis.getOrPut(copies) { Shared() } }
    }

    /** where a page of the server was, and the name it showed */
    private class GonePage(val path: String, val title: String?)

    /** What [addMissingActors] looked at: nothing is missing as long as it stays the same */
    private data class LookedForWriters(val newest: String?, val heads: List<String>?, val links: Map<String, List<LinkingPage>>)

    /** @param text of [document], which takes long to read from it */
    private class OpenPage(val document: AutomergeTextDocument, val text: String)

    /** What all instances for one wiki know until the app ends */
    private class Shared {
        /** the pages that a tree of the server no longer had, by id: an open editor hears of it later than the tree */
        val gonePages = mutableMapOf<String, GonePage>()

        /** the same of folders: the user can have one open */
        val goneFolders = mutableMapOf<String, String>()

        /** the pages the user deleted on this device */
        val deletedHere = mutableSetOf<String>()

        /** when the server last said that it has a page or deleted it, in [LocalPages.ticks], see [isOlder] */
        val saidAt = mutableMapOf<String, Long>()

        /** the pages the user gave up on this device and no newer tree has, see [isDiscarded] */
        val givenUp = mutableSetOf<String>()

        /** the actors pages got since the app started, by account: the server refuses one of another. See [onLineageChanged]. */
        val actors = mutableMapOf<Pair<UploadOwner, String>, String>()

        /** the histories pages got since the app started, by account: the stored copy can still be of the one before */
        val epochs = mutableMapOf<Pair<UploadOwner, String>, String>()

        /** by account and page, see [addMissingActors] */
        val lookedForWriters = mutableMapOf<Pair<UploadOwner, String>, LookedForWriters>()

        /** the links that went along with the last registration of a page */
        val registeredLinks = mutableMapOf<String, List<LinkingPage>>()

        /** how often in a row the copies of these pages could not be read */
        val unreadable = mutableMapOf<String, Int>()
    }
}
