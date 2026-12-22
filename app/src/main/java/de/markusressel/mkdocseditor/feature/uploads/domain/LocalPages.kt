package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.data.persistence.entity.DocumentEntity
import de.markusressel.mkdocseditor.data.persistence.entity.SectionEntity
import de.markusressel.mkdocseditor.feature.filebrowser.ui.FileBrowserViewModel.Companion.ROOT_SECTION_ID
import de.markusressel.mkdocseditor.feature.uploads.data.PageKind
import de.markusressel.mkdocseditor.feature.uploads.data.PageState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPageStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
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
import de.markusressel.mkdocsrestclient.sync.automerge.newStoredPage
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.WeakHashMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.first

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
 * it is missing, see [repair]. What gives way goes last.
 *
 * Everything here reads or writes storage, so nothing may be called on the main thread.
 */
internal class LocalPages(
    val owner: UploadOwner,
    private val records: StagedPageStore,
    private val pages: PageStore,
    private val copies: LocalDocumentStore,
    private val uploads: StagedUploadStore,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * Held by everything that changes records and copies together. Not the lock of the copies themselves: the main thread
     * takes that one to save an open page, and must not wait for a tree.
     */
    private val lock = lockOf(copies)

    fun all(): List<StagedPage> = records.ofOwner(owner)

    /** the pages the server refused or deleted */
    fun rejectedIds(): Set<String> = all().filter { it.state == PageState.Rejected }.mapTo(mutableSetOf()) { it.id }

    fun get(id: String): StagedPage? = records.get(id)?.takeIf { it.owner == owner }

    fun observe(id: String): Flow<StagedPage?> =
        records.changes.map { list -> list.firstOrNull { it.id == id && it.owner == owner } }.distinctUntilChanged()

    /** @return the id a page or folder has now, of one that may have got another since */
    fun currentIdOf(id: String): String {
        // the server has the folder of a refused page again
        if (isMissingFolder(id)) return folderAt(id.removePrefix(MISSING_FOLDER_PREFIX))?.id ?: id
        val record = all().firstOrNull { it.id == id || id in it.formerIds } ?: return id
        if (record.isPage || pages.sections.findById(record.currentId) != null) return record.currentId
        // the tree of the server has a folder at its path, and the two merge before the server answers
        return folderAt(finalFolders().finalPath(record.currentPath))?.id ?: record.currentId
    }

    private fun folderAt(path: String): SectionEntity? =
        path.split('/').fold(pages.sections.findById(ROOT_SECTION_ID)) { folder, name -> folder?.subsections?.firstOrNull { it.name == name } }

    /** waits for what the server answered to the registration of a page */
    suspend fun awaitAdoption(id: String): PageAdoption =
        observe(id).mapNotNull { page -> page?.takeIf { it.state == PageState.Done }?.adoption }.first()

    // --- creating

    /**
     * Creates a page or folder on this device. It goes to the server with the next registration.
     *
     * @param folderId the folder it goes into, one of the stored tree
     * @throws Exception when it could not be stored; then nothing of it stays
     */
    fun create(kind: PageKind, name: String, folderId: String): String {
        synchronized(lock) {
            val folder = requireNotNull(pages.sections.findById(folderId)) { "No folder $folderId in the stored tree" }
            val id = newId()
            val path = StagedPage.pathIn(pathOf(folder), name, kind)
            val page = StagedPage(id = id, owner = owner, kind = kind, path = path, createdAt = clock())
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
     * @param requestedAt when the tree was asked for: what the server took later can be missing in it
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
                val gone = before.filter { it.id !in treeIds }.associate { it.id to StagedPage.pathIn(pathOf(it.parentSection.target), it.name, PageKind.Page) }
                pages.sections.insertOrUpdateRoot(root) {
                    settle(treeIds, requestedAt)
                    keepLostPages(treeIds, gone)
                    addRows()
                }
            }
        }
    }

    /** the tree of the server is newer than what is known about these */
    private fun settle(treeIds: Set<String>, requestedAt: Long) = all().forEach { page ->
        val listed = page.currentId in treeIds
        when {
            // it is back: restored on the server, or a tree without it was wrong
            page.isDeletedOnServer && listed -> records.update(page.id) {
                it.copy(state = PageState.Done, reason = null, message = null, adopted = true, settled = true, doneAt = clock())
            }
            page.state != PageState.Done || page.settled -> Unit
            listed || !page.isPage -> if (listed || page.doneAt < requestedAt) records.update(page.id) { it.copy(settled = true) }
            page.doneAt < requestedAt -> {
                val unsent = hasUnsentText(page.id)
                records.update(page.id) { if (unsent) it.deletedOnServer(it.currentPath) else it.copy(settled = true) }
            }
        }
    }

    private fun StagedPage.deletedOnServer(path: String) =
        rejected(ReservationReason.PAGE_DELETED).copy(path = path, finalPath = null, adoption = null, settled = false)

    /**
     * Pages the server does not have any more, while this device has text of them that never arrived there
     *
     * @param gone the pages the last tree still had, with their paths
     */
    private fun keepLostPages(treeIds: Set<String>, gone: Map<String, String>) {
        val candidates = gone.keys + copies.unsyncedIds.value + copies.keptTextIds.value
        if (candidates.isEmpty()) return
        val known = all().flatMapTo(mutableSetOf()) { it.formerIds + it.id + it.currentId }
        candidates.filter { it !in treeIds && (it !in known || records.get(it)?.settled == true) }.forEach { id ->
            val copy = load(id)
            // a copy that does not name its server can be one of another
            if (copy?.origin != owner.origin || !hasUnsentText(id, copy)) return@forEach
            keepLostPage(id, gone[id], textOf(copy))
        }
    }

    /** @param path null when no tree of this device had the page any more: then its title names it */
    private fun keepLostPage(id: String, path: String?, text: String) {
        val page = StagedPage(id = id, owner = owner, kind = PageKind.Page, path = path ?: recoveredPath(text), createdAt = clock())
        Timber.w { "The server no longer has ${page.path}, its text stays on this device" }
        records.put(page.deletedOnServer(page.path))
        pages.contents.insertOrUpdate(documentId = id, text = text)
    }

    /**
     * The server said that it does not have an open or uploading page any more
     *
     * @param text the text the user still has of it, which may never have arrived there; null to look at the copy
     */
    fun onDeletedOnServer(id: String, text: String? = null) {
        synchronized(lock) {
            val copy = load(id)
            val known = get(id)
            if (text == null && !hasUnsentText(id, copy)) return
            records.inTransaction {
                if (known != null) {
                    records.update(id) { it.deletedOnServer(it.currentPath) }
                } else {
                    val row = pages.documents.findById(id)
                    // the tree of the server still has the row, but its last word is that the page is gone
                    val path = row?.let { StagedPage.pathIn(pathOf(it.parentSection.target), it.name, PageKind.Page) }
                    keepLostPage(id, path, text ?: copy?.let(::textOf).orEmpty())
                    row?.let { pages.documents.standardOperation().remove(it) }
                }
                syncRows()
            }
        }
    }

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
                    title = metaTitle ?: PageTemplate.titleOf(page.currentPath),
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
        val text = load(id)?.let(::textOf) ?: pages.contents.findByDocumentId(id)?.text
        return listOfNotNull(text?.let { KeptText(id, it, clock(), owner.origin) }) + copies.keptTexts(id)
    }

    fun pageAt(path: String): String? = pages.documents.standardOperation().all
        .firstOrNull { !it.local && StagedPage.pathIn(pathOf(it.parentSection.target), it.name, PageKind.Page) == path }?.id

    // --- registering

    /** what goes to the server now, in the order it wants: a folder before what is in it */
    fun due(): List<StagedPage> {
        val now = clock()
        val (pages, folders) = all().filter { it.isDue(now) }.partition { it.isPage }
        return folders.sortedBy { it.path.count { char -> char == '/' } } + pages
    }

    /** whether something still goes to the server on its own */
    fun hasWaiting(): Boolean = all().any { it.waitsForServer }

    /** a page [upload] is linked from is not on the server, which would refuse the file without it */
    fun holdsBack(upload: StagedUpload): Boolean =
        upload.documents.any { link -> get(link.id)?.let { it.state != PageState.Done } == true }

    /**
     * Makes the registration of [page], and notes that it may reach the server from now on
     *
     * @return null when it can't be sent: it is refused, with a reason the user sees, or gone
     */
    fun prepare(page: StagedPage): ReservationItemModel? {
        val item = if (page.isPage) pageItem(page) ?: return null else ReservationItemModel(page.id, page.kind.value, page.path)
        return item.takeIf { records.update(page.id) { it.copy(sent = true) } != null }
    }

    private fun pageItem(page: StagedPage): ReservationItemModel? {
        val copy = load(page.id) ?: rebuildCopy(page)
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
            documents = linksTo(page),
        )
    }

    /**
     * The links this device wrote to a page the server does not have. When the page gets another name, the server rewrites
     * them; without them they would lead to the page that has the name.
     */
    private fun linksTo(page: StagedPage): List<ReservationDocumentModel> {
        // the part of the name that every way to write the link has, also an escaped one
        val name = page.name.split(NAME_BREAKS).maxBy { it.length }
        return pages.contents.storedSince(page.createdAt)
            .filter { it.documentId != page.id && it.text.contains(name) }
            .flatMap { content ->
                val from = get(content.documentId)?.currentPath
                    ?: pages.documents.findById(content.documentId)?.let { StagedPage.pathIn(pathOf(it.parentSection.target), it.name, PageKind.Page) }
                    ?: return@flatMap emptyList()
                val destinations = LinkDestinations.to(page.path, from, content.text).ifEmpty { return@flatMap emptyList() }
                val actorId = load(content.documentId)?.takeUnless { it.isFromOtherServer(owner.origin) }?.actorId ?: return@flatMap emptyList()
                destinations.map { ReservationDocumentModel(content.documentId, actorId, from, it) }
            }
    }

    /** Applies the answer to the registration of [sent]. The record first, so an answer is never lost. */
    fun apply(sent: StagedPage, result: ReservationResultModel) {
        synchronized(lock) {
            when (result.state) {
                ReservationState.DONE -> {
                    val epoch = result.epoch
                    if (sent.isPage && epoch == null) {
                        Timber.e { "The server took ${sent.path} but did not say its epoch" }
                        failed(sent.id)
                        return
                    }
                    records.inTransaction {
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
                        syncRows()
                    }
                    if (sent.isPage) adopt(sent.id)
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

    /** Writes the answer of the server into the copy. An open session gets it through [awaitAdoption] as well. */
    private fun adopt(id: String) {
        val adoption = get(id)?.adoption ?: return
        try {
            copies.adopt(id, adoption)
            records.update(id) { it.copy(adopted = true) }
        } catch (e: Exception) {
            // again with the next repair, the answer is in the record
            Timber.e(e) { "Could not write the lineage of the new page $id into its copy" }
        }
    }

    /** the waiting time after an error does not count any more: the user asks for it */
    fun dueNow(id: String) {
        records.update(id) { it.copy(failures = 0, retryAt = 0) }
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
        records.update(id) { page -> if (page.isPage && page.reason in NEEDS_FRESH_COPY) page.copy(reason = ReservationReason.ID_EXISTS) else page.retried() }
    }

    fun onNoticeSeen(id: String) {
        records.update(id) { it.copy(renamedNotice = false) }
    }

    /**
     * Gives a page or folder a new id, under which it registers as a new one. Only its text goes along: the server knows
     * nothing of the old history, or refused it. Only while no session has the page open, or from that session after it
     * ended.
     *
     * @return the new id, also when it got one already
     */
    fun renew(id: String): String {
        synchronized(lock) {
            val old = get(id)?.takeIf { it.needsNewId } ?: return currentIdOf(id)
            val id2 = newId()
            val new = StagedPage(
                id = id2, owner = owner, kind = old.kind, path = old.currentPath, formerIds = old.formerIds + old.id, createdAt = old.createdAt,
            )
            if (!old.isPage) {
                records.inTransaction {
                    records.remove(old.id)
                    records.put(new)
                    syncRows()
                }
                return id2
            }
            val text = load(id)?.let(::textOf) ?: pages.contents.findByDocumentId(id)?.text ?: PageTemplate.textOf(old.path)
            val copy = newStoredPage(id2, text, owner.origin)
            records.inTransaction {
                records.remove(old.id)
                records.put(new)
                pages.contents.insertOrUpdate(documentId = id2, text = text)
                pages.contents.remove(id)
                pages.moveLayout(id, id2)
                relink(id, id2, copy.actorId)
                syncRows()
            }
            copies.save(id2, copy)
            dropFormer(id, id2)
            return id2
        }
    }

    /** the files linked from a page follow it to its new id */
    private fun relink(from: String, to: String, actorId: String) = uploads.allWithLinkFrom(owner, from).forEach { upload ->
        uploads.update(upload.reservationId) { current ->
            current.copy(documents = current.documents.map { if (it.id == from) it.copy(id = to, actorId = actorId) else it }).restaged()
        }
    }

    /** the copy under the new id is there, so the one under the old id can go */
    private fun dropFormer(former: String, id: String) {
        if (copies.keptTexts(id).isEmpty()) {
            copies.keptTexts(former).forEach { copies.keepText(KeptText(id, it.text, it.keptAt, it.origin)) }
        }
        dropCopy(former)
        copies.discardKeptTexts(former)
    }

    private fun dropCopy(id: String) {
        val copy = load(id)
        // a page that was on the server can come back there with its id: its copy goes to the backups
        if (copy == null || copy.isUnregistered) copies.discard(id) else copies.keepAside(id)
    }

    /**
     * Gives up a page or folder the server does not have, and with a folder everything in it that it does not have either.
     * The caller made sure that no registration of it may have reached the server, see [StagedPage.sent].
     */
    fun discard(id: String) {
        synchronized(lock) {
            val page = get(id) ?: return
            val given = listOf(page) + if (page.isPage) emptyList() else contentsOf(page)
            // the copies first: a record without its copy can be given up again
            given.filter { it.isPage }.forEach {
                dropCopy(it.id)
                copies.discardKeptTexts(it.id)
            }
            records.inTransaction { given.forEach(::forget) }
        }
    }

    /** An editor had the page open when it was given up, and wrote its copy once more when it closed */
    fun dropDiscarded(id: String) {
        synchronized(lock) {
            if (get(id) != null) return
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
     * answers that did not reach their copy, copies under earlier ids, and records nothing needs any more.
     */
    fun repair() {
        synchronized(lock) {
            val now = clock()
            all().forEach { page ->
                if (page.isPage && page.state != PageState.Done && !copies.contains(page.id)) rebuildCopy(page)
                if (page.state == PageState.Done && page.isPage && !page.adopted) adopt(page.id)
                if (page.isPage) page.formerIds.filter { copies.contains(it) }.forEach { dropFormer(it, page.id) }
                if (get(page.id)?.isObsolete(now) == true) records.remove(page.id)
            }
        }
    }

    private fun rebuildCopy(page: StagedPage): StoredDocument {
        Timber.w { "The copy of the new page ${page.path} is missing, it starts again from the stored text" }
        val text = pages.contents.findByDocumentId(page.id)?.text ?: PageTemplate.textOf(page.path)
        val copy = newStoredPage(page.id, text, owner.origin)
        copies.save(page.id, copy)
        uploads.onLineageChanged(owner, page.id, CopyLineage(copy.actorId, copy.epoch))
        return copy
    }

    // --- copies

    private fun hasUnsentText(id: String, copy: StoredDocument? = load(id)): Boolean =
        copy?.hasUnsyncedChanges == true || id in copies.keptTextIds.value

    private fun load(id: String): StoredDocument? = try {
        copies.load(id)
    } catch (e: Exception) {
        Timber.e(e) { "Unreadable copy of $id" }
        null
    }

    private fun textOf(copy: StoredDocument): String = AutomergeTextDocument.load(copy.documentState).text

    companion object {
        /**
         * the server never takes the id of a deleted page again, and refuses this history of the page for good. A new id
         * comes with a new copy made from the text, see [renew]
         */
        private val NEEDS_FRESH_COPY = setOf(
            ReservationReason.PAGE_DELETED, ReservationReason.INVALID_DOCUMENT, ReservationReason.FOREIGN_ACTOR, ReservationReason.TOO_LARGE,
        )

        /** the server takes no larger pages, see docs/offline-resources.md section 7 */
        private const val MAX_TEXT_BYTES = 512 * 1024
        private const val MAX_STATE_BYTES = 4 * 1024 * 1024
        private const val MAX_RECOVERED_NAME = 80
        private val NAME_BREAKS = Regex("[^\\p{L}\\p{N}_-]+")

        /** one per wiki: each [BoundWiki] has an instance of this class, but all of a wiki share the store of the copies */
        private val locks = WeakHashMap<LocalDocumentStore, Any>()

        private fun lockOf(copies: LocalDocumentStore): Any = synchronized(locks) { locks.getOrPut(copies) { Any() } }
    }
}
