package de.markusressel.mkdocseditor.feature.filebrowser.ui

import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocsrestclient.dashboard.PinScope
import de.markusressel.mkdocseditor.feature.dashboard.domain.PinOutcome
import de.markusressel.mkdocseditor.feature.dashboard.domain.PinActions
import de.markusressel.mkdocseditor.feature.dashboard.domain.AudienceOutcome
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudienceActions
import de.markusressel.mkdocseditor.feature.dashboard.domain.audienceOfItem
import de.markusressel.mkdocseditor.feature.common.ui.userMessage
import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.MoveItemUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.MoveOutcome
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import de.markusressel.mkdocsrestclient.reference.isUnsupportedEndpoint
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DeleteOutcome
import de.markusressel.mkdocsrestclient.dashboard.FeedAudiencesModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Where a screen keeps the dialog of [ItemActions]
 */
internal class DialogSlot(
    private val read: () -> DialogState?,
    private val write: ((DialogState?) -> DialogState?) -> Unit,
) {
    val value: DialogState? get() = read()

    fun update(change: (DialogState?) -> DialogState?) = write(change)
}

/**
 * The dialogs for one item: rename, move, what links to it, delete. A late answer of the server only goes into the dialog
 * it belongs to. The file browser and the editor both use them.
 *
 * @param deleteItem deletes an item, `force` also while someone has it open, with the references the user was shown
 * @param ownConnection the screen is connected to the item itself (the editor of a page), so the server would always
 * count it as open: the dialog then says whether others have it open, and deletes with force
 * @param onDeleted after the item is gone
 * @param pins pins pages to the dashboard, null where that is not offered
 * @param audiences sets who sees the changes of a folder in the feed, null where that is not offered
 * @param print prints a page, null where that is not offered
 * @param printFolder prints a folder, null where that is not offered
 */
internal class ItemActions(
    private val state: DialogSlot,
    private val moveItem: MoveItemUseCase,
    private val getBacklinks: suspend (WikiItem) -> Result<List<BacklinkModel>>,
    private val loadTree: suspend () -> WikiTree?,
    private val showMessage: suspend (BrowserMessage) -> Unit,
    private val reload: () -> Unit,
    private val deleteItem: suspend (WikiItem, force: Boolean, seen: List<BacklinkModel>?) -> DeleteOutcome,
    private val ownConnection: Boolean = false,
    private val onDeleted: suspend (WikiItem) -> Unit = {},
    private val pins: PinActions? = null,
    private val audiences: FeedAudienceActions? = null,
    private val print: (suspend (WikiItem.Document) -> Unit)? = null,
    private val printFolder: (suspend (WikiItem.Section) -> Unit)? = null,
) {
    /** @param openElsewhere the screen knows that others have [item] open right now */
    suspend fun onActionClicked(item: WikiItem, action: ItemAction, openElsewhere: Boolean = false) {
        when (action) {
            ItemAction.Rename -> showDialog(DialogState.Move(item = item, renameOnly = true))
            ItemAction.Move -> startMove(item)
            ItemAction.UsedBy -> showBacklinks(item)
            ItemAction.Pin -> showPins(item)
            ItemAction.FeedAudience -> showAudience(item)
            ItemAction.Delete -> confirmDelete(item, openElsewhere)
            ItemAction.Print -> (item as? WikiItem.Document)?.let { print?.invoke(it) }
            ItemAction.PrintFolder -> (item as? WikiItem.Section)?.let { printFolder?.invoke(it) }
        }
    }

    private suspend fun showPins(item: WikiItem) {
        val pins = pins ?: return
        val known = pins.familyPermission.known()
        showDialog(DialogState.Pin(item, mayPinForEveryone = known != false))
        val current = pins.current()
        updatePinDialog(item) { it.copy(pins = current, unavailable = current == null) }
        // asked only once per account, later dialogs use the stored role
        if (known == null && current != null) {
            val allowed = pins.familyPermission.refresh()
            updatePinDialog(item) { it.copy(mayPinForEveryone = allowed != false) }
        }
    }

    /**
     * Pins the page of the pin dialog, or removes its pin
     *
     * @throws Exception when the server fails, the dialog stays open then
     */
    suspend fun setPinned(scope: PinScope, pinned: Boolean) {
        val pins = pins ?: return
        val dialog = state.value as? DialogState.Pin ?: return
        if (dialog.working) return
        updatePinDialog(dialog.item) { it.copy(working = true, forbidden = false) }
        val outcome = try {
            pins.set(scope, dialog.item.id, pinned)
        } catch (e: Exception) {
            updatePinDialog(dialog.item) { it.copy(working = false) }
            throw e
        }
        updatePinDialog(dialog.item) {
            when (outcome) {
                is PinOutcome.Changed -> it.copy(working = false, pins = outcome.pins)
                PinOutcome.Forbidden -> it.copy(working = false, forbidden = true)
            }
        }
        if (outcome == PinOutcome.Forbidden) {
            // the role changed since it was stored, or was not known
            val allowed = pins.familyPermission.refresh()
            updatePinDialog(dialog.item) { it.copy(mayPinForEveryone = allowed != false) }
        }
    }

    private suspend fun showAudience(item: WikiItem) {
        val audiences = audiences ?: return
        if (item is WikiItem.Resource) return
        showDialog(DialogState.FeedAudienceSetting(item))
        val tree = loadTree()
        val path = when (item) {
            is WikiItem.Section -> tree?.section(item.id)?.let { tree.pathOf(it) }
            // the page may have moved since the item was taken, so its path comes from the tree
            else -> tree?.documentById(item.id)?.let { tree.pathOf(WikiItem.Document(it)) }
        }
        val current = path?.let { audiences.current() }
        val own = current?.takeIf { it.accounts.isNotEmpty() }?.let { audiences.ownAccountId() }
        updateAudienceDialog(item) {
            if (path == null || current == null) {
                it.copy(unavailable = true)
            } else {
                // a choice that is still on its way shows, not the one it replaces
                val choice = pendingAudiences[item.key]?.choice ?: AudienceChoice.of(current.audienceOfItem(path, item.isPage).own)
                it.copy(path = path, audiences = current, choice = choice, ownAccountId = own)
            }
        }
    }

    /** one change after the other, so the last one chosen is the one that stays */
    private val audienceChanges = Mutex()

    /**
     * The last choice of each folder that is not sent yet. Outside of the sheet, so a choice is sent also when the sheet
     * is closed before its turn.
     */
    private val pendingAudiences = mutableMapOf<String, PendingAudience>()

    private data class PendingAudience(val path: String, val page: Boolean, val choice: AudienceChoice)

    /** folders and pages may share an id */
    private val WikiItem.key: String get() = if (isPage) "page:$id" else "folder:$id"

    private val WikiItem.isPage: Boolean get() = this is WikiItem.Document

    /** the folders whose choice is on its way to the server; their sheet waits for the answer, not for other updates */
    private val sendingAudiences = mutableSetOf<String>()

    private fun waitsForServer(item: WikiItem) = item.key in pendingAudiences || item.key in sendingAudiences

    /**
     * "People" in the sheet: starts with the folder's own people, the inherited ones or the own account. When none of
     * them is known, nothing is sent until a person is checked, because an empty choice means nobody.
     */
    suspend fun choosePeople() {
        val dialog = state.value as? DialogState.FeedAudienceSetting ?: return
        if (!dialog.mayChange || dialog.folder == null || dialog.choice is AudienceChoice.Only) return
        val start = dialog.startOfPeople
        if (start != null) {
            chooseAudience(start)
        } else {
            updateAudienceDialog(dialog.item) { it.copy(choice = AudienceChoice.Only(emptySet()), choosingPeople = true, forbidden = false) }
        }
    }

    /**
     * Shows [choice] in the audience sheet at once and sends it. Choices made while one is sent go out together as the
     * last of them, also when the sheet was closed in the meantime.
     *
     * @throws Exception when the server fails; the sheet shows what the server has then, unless a newer choice waits
     */
    suspend fun chooseAudience(choice: AudienceChoice) {
        val audiences = audiences ?: return
        val dialog = state.value as? DialogState.FeedAudienceSetting ?: return
        val path = dialog.path ?: return
        if (!dialog.mayChange || dialog.folder == null) return
        pendingAudiences[dialog.item.key] = PendingAudience(path, dialog.item.isPage, choice)
        updateAudienceDialog(dialog.item) { it.copy(choice = choice, choosingPeople = false, forbidden = false) }
        audienceChanges.withLock { sendPendingAudience(audiences, dialog.item) }
    }

    private suspend fun sendPendingAudience(audiences: FeedAudienceActions, item: WikiItem) {
        // sent already together with an earlier one
        val pending = pendingAudiences.remove(item.key) ?: return
        val known = audiences.latest.value ?: (state.value as? DialogState.FeedAudienceSetting)?.takeIf { it.item.key == item.key }?.audiences
        if (known != null && pending.choice == AudienceChoice.of(known.audienceOfItem(pending.path, pending.page).own)) return
        sendingAudiences += item.key
        try {
            sendAudience(audiences, item, pending)
        } finally {
            sendingAudiences -= item.key
        }
    }

    private suspend fun sendAudience(audiences: FeedAudienceActions, item: WikiItem, pending: PendingAudience) {
        val outcome = try {
            audiences.set(item.id, pending.choice.toAudience(), page = pending.page)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // the change may have reached the server anyway, a timeout for example, so ask what it has now
            val current = try {
                audiences.current()
            } catch (reload: CancellationException) {
                throw reload
            } catch (reload: Exception) {
                null
            }
            updateAudienceDialog(item) { old ->
                val shown = current ?: old.audiences
                old.copy(audiences = shown, choice = if (item.key in pendingAudiences || shown == null) old.choice else AudienceChoice.of(shown.audienceOfItem(pending.path, pending.page).own))
            }
            throw e
        }
        when (outcome) {
            is AudienceOutcome.Changed -> updateAudienceDialog(item) { old ->
                // another choice may wait for its turn; the server's answer only shows when none does
                old.copy(
                    audiences = outcome.audiences,
                    choice = if (item.key in pendingAudiences) old.choice else AudienceChoice.of(outcome.audiences.audienceOfItem(pending.path, pending.page).own),
                )
            }

            AudienceOutcome.Forbidden -> {
                // the others would be refused as well
                pendingAudiences.remove(item.key)
                updateAudienceDialog(item) { old ->
                    old.copy(choice = old.audiences?.let { AudienceChoice.of(it.audienceOfItem(pending.path, pending.page).own) }, forbidden = true, choosingPeople = false)
                }
            }
        }
    }

    /** the settings changed, also on another device: the open sheet shows them, but keeps a choice on its way */
    fun audiencesChanged(audiences: FeedAudiencesModel) = state.update { old ->
        if (old !is DialogState.FeedAudienceSetting || old.audiences == null || old.path == null) return@update old
        val waiting = waitsForServer(old.item) || old.choosingPeople
        old.copy(audiences = audiences, choice = if (waiting) old.choice else AudienceChoice.of(audiences.audienceOfItem(old.path, old.item.isPage).own))
    }

    private fun updateAudienceDialog(item: WikiItem, update: (DialogState.FeedAudienceSetting) -> DialogState.FeedAudienceSetting) =
        state.update { old ->
            // a section and a page may share an id
            if (old is DialogState.FeedAudienceSetting && old.item.key == item.key) update(old) else old
        }

    private suspend fun startMove(item: WikiItem) {
        showDialog(DialogState.Move(item = item, renameOnly = false))
        val tree = loadTree()
        updateMoveDialog {
            if (tree == null) {
                it.copy(error = MoveOutcome.Failed(null, MoveOutcome.Failed.FOLDERS_UNAVAILABLE, ""))
            } else {
                it.copy(tree = tree)
            }
        }
    }

    private suspend fun showBacklinks(item: WikiItem) {
        showDialog(DialogState.Backlinks(item))
        getBacklinks(item).fold(
            onSuccess = { list -> updateBacklinksDialog(item) { it.copy(backlinks = list) } },
            onFailure = { ex ->
                Timber.e(ex)
                updateBacklinksDialog(item) {
                    if ((ex as? FuelError)?.isUnsupportedEndpoint() == true) {
                        it.copy(unsupported = true)
                    } else {
                        it.copy(error = ex.userMessage())
                    }
                }
            },
        )
    }

    private suspend fun confirmDelete(item: WikiItem, openElsewhere: Boolean = false) {
        showDialog(DialogState.DeleteConfirmation(item, openElsewhere = openElsewhere))
        val list = getBacklinks(item).getOrNull()
        // references from inside a section are deleted with it
        val count = list?.count { !it.internal }
        updateDeleteDialog(item) { it.copy(usedBy = count, usedByUnavailable = list == null, seen = list) }
    }

    /**
     * Deletes the item of the confirmation. When someone has it open, the dialog says so first, and the next
     * confirmation deletes it anyway.
     *
     * @throws Exception when the server fails, the dialog is closed then
     */
    suspend fun applyDelete() {
        val dialog = state.value as? DialogState.DeleteConfirmation ?: return
        if (dialog.working) return
        updateDeleteDialog(dialog.item) { it.copy(working = true) }
        val outcome = try {
            deleteItem(dialog.item, ownConnection || dialog.openElsewhere, dialog.seen)
        } catch (e: Exception) {
            closeDeleteDialog(dialog.item)
            throw e
        }
        when (outcome) {
            DeleteOutcome.Deleted -> {
                closeDeleteDialog(dialog.item)
                onDeleted(dialog.item)
                reload()
            }

            DeleteOutcome.InUse -> updateDeleteDialog(dialog.item) { it.copy(working = false, openElsewhere = true) }

            // it stays in the tree until the server deleted it: the uploads screen shows it meanwhile
            DeleteOutcome.Queued -> {
                closeDeleteDialog(dialog.item)
                showMessage(BrowserMessage.Text(R.string.delete_queued))
            }

            DeleteOutcome.QueuedUntilSignIn -> {
                closeDeleteDialog(dialog.item)
                showMessage(BrowserMessage.Text(R.string.delete_queued_signed_out))
            }

            DeleteOutcome.Changed -> {
                closeDeleteDialog(dialog.item)
                showMessage(BrowserMessage.Text(R.string.delete_changed))
            }
        }
    }

    /** a dry run: [parentId] null renames in place, [name] null keeps the name */
    suspend fun previewMove(parentId: String?, name: String?) {
        val dialog = state.value as? DialogState.Move ?: return
        updateMoveDialog { it.copy(working = true, error = null) }
        when (val outcome = moveItem(dialog.item, parentId, name, dryRun = true)) {
            is MoveOutcome.Done -> updateMoveDialog {
                it.copy(working = false, preview = MovePreview(parentId, name, outcome.result))
            }

            is MoveOutcome.Failed -> if (outcome.reason == MoveOutcome.Failed.UNSUPPORTED && dialog.renameOnly && name != null) {
                // an older backend without POST /move/: rename the old way, without a preview
                renameWithoutPreview(dialog.item, name)
            } else {
                updateMoveDialog { it.copy(working = false, error = outcome) }
            }
        }
    }

    private suspend fun renameWithoutPreview(item: WikiItem, name: String) {
        val failure = moveItem.renameWithoutPreview(item, name)
        if (failure == null) {
            showDialog(null)
            showMessage(BrowserMessage.RenamedWithoutLinks)
            reload()
        } else {
            updateMoveDialog { it.copy(working = false, error = failure) }
        }
    }

    suspend fun applyMove() {
        val dialog = state.value as? DialogState.Move ?: return
        val preview = dialog.preview ?: return
        updateMoveDialog { it.copy(working = true, error = null) }
        // the user may close the dialog while the server works: the move goes on, and its end still shows
        when (val outcome = moveItem(dialog.item, preview.parentId, preview.name, dryRun = false)) {
            is MoveOutcome.Done -> {
                closeMoveDialog(dialog.item)
                showMessage(BrowserMessage.Moved(outcome.result.newPath, outcome.result.documents.size))
                reload()
            }

            is MoveOutcome.Failed -> if (isMoveDialogOpen(dialog.item)) {
                updateMoveDialog { it.copy(working = false, error = outcome) }
            } else {
                showMessage(BrowserMessage.MoveFailed(dialog.item.name, outcome.fallback))
            }
        }
    }

    private fun isMoveDialogOpen(item: WikiItem) = (state.value as? DialogState.Move)?.item?.id == item.id

    /** another dialog, opened while the server worked, stays */
    private fun closeMoveDialog(item: WikiItem) = state.update { old ->
        if (old is DialogState.Move && old.item.id == item.id) null else old
    }

    private fun closeDeleteDialog(item: WikiItem) = state.update { old ->
        if (old is DialogState.DeleteConfirmation && old.item.id == item.id) null else old
    }

    fun backToTarget() = updateMoveDialog { it.copy(preview = null, error = null) }

    fun dismiss() = showDialog(null)

    private fun showDialog(dialog: DialogState?) = state.update { dialog }

    private fun updateMoveDialog(update: (DialogState.Move) -> DialogState.Move) = state.update { old ->
        if (old is DialogState.Move) update(old) else old
    }

    private fun updateBacklinksDialog(item: WikiItem, update: (DialogState.Backlinks) -> DialogState.Backlinks) =
        state.update { old ->
            if (old is DialogState.Backlinks && old.item.id == item.id) update(old) else old
        }

    private fun updatePinDialog(item: WikiItem, update: (DialogState.Pin) -> DialogState.Pin) =
        state.update { old ->
            if (old is DialogState.Pin && old.item.id == item.id) update(old) else old
        }

    private fun updateDeleteDialog(item: WikiItem, update: (DialogState.DeleteConfirmation) -> DialogState.DeleteConfirmation) =
        state.update { old ->
            if (old is DialogState.DeleteConfirmation && old.item.id == item.id) update(old) else old
        }
}
