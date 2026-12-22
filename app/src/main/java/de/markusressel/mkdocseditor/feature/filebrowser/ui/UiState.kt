package de.markusressel.mkdocseditor.feature.filebrowser.ui

import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadsBadge
import de.markusressel.mkdocseditor.feature.avatar.data.ProfileBadge
import de.markusressel.mkdocsrestclient.dashboard.PinsModel
import de.markusressel.mkdocsrestclient.dashboard.FeedAudiencesModel
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudience
import de.markusressel.mkdocseditor.feature.dashboard.domain.FolderAudience
import de.markusressel.mkdocseditor.feature.dashboard.domain.audienceOf
import de.markusressel.mkdocseditor.feature.dashboard.domain.audienceOfItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.DocumentData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocsrestclient.dashboard.PinScope
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPageState
import java.util.Date
import androidx.annotation.StringRes
import com.mikepenz.iconics.typeface.library.materialdesigniconic.MaterialDesignIconic
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.common.data.TransferProgress
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.MoveOutcome
import de.markusressel.mkdocseditor.feature.filebrowser.data.FolderContent
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionItem
import de.markusressel.mkdocseditor.ui.fragment.base.FabConfig
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import de.markusressel.mkdocsrestclient.reference.MoveResultModel

enum class NewItemKind { Document, Section }

internal sealed interface DialogState {
    /** @param sectionId the folder the new item goes into */
    data class CreateItem(val kind: NewItemKind, val sectionId: String) : DialogState

    /**
     * what can be done with an item: rename, move, see what links to it, delete
     *
     * @param feedAudience offers to set who sees the changes of a folder in the feed
     */
    data class ItemActions(val item: WikiItem, val feedAudience: Boolean = false) : DialogState

    /**
     * Moving or renaming an item. The user picks a target (or a new name), then sees a preview
     * of everything the backend would change (a dry run) before applying it.
     *
     * @param tree the wiki tree to pick the target folder from, null while it loads
     * @param renameOnly true to rename in place (no folder picker)
     * @param preview the dry run, null while picking the target
     * @param working true while a request runs
     * @param error the error of the last request
     */
    data class Move(
        val item: WikiItem,
        val renameOnly: Boolean,
        val tree: WikiTree? = null,
        val preview: MovePreview? = null,
        val working: Boolean = false,
        val error: MoveOutcome.Failed? = null,
    ) : DialogState

    /**
     * The documents that link to an item; [backlinks] is null while loading
     *
     * @param unsupported the backend is too old to know backlinks
     */
    data class Backlinks(
        val item: WikiItem,
        val backlinks: List<BacklinkModel>? = null,
        @param:StringRes val error: Int? = null,
        val unsupported: Boolean = false,
    ) : DialogState

    /**
     * @param usedBy how many references to the item exist, null while unknown
     * @param usedByUnavailable the count could not be loaded (older backend, no connection)
     * @param openElsewhere someone has the item open right now, confirming deletes it anyway
     * @param working true while the delete runs
     */
    data class DeleteConfirmation(
        val item: WikiItem,
        val usedBy: Int? = null,
        val usedByUnavailable: Boolean = false,
        val openElsewhere: Boolean = false,
        val working: Boolean = false,
        /** the references shown, which a delete queued without a connection counts as confirmed */
        val seen: List<BacklinkModel>? = null,
    ) : DialogState

    /** what can be done with a page or folder only this device has */
    data class LocalItemActions(val item: WikiItem) : DialogState

    /**
     * Whether a page is pinned to the dashboard, for the account and for everyone
     *
     * @param pins null while loading
     * @param unavailable the pins could not be loaded (older backend, no connection)
     * @param forbidden the last change was refused: only editors and admins pin for everyone
     * @param working true while a change runs
     * @param mayPinForEveryone false for a reader, who only pins for themselves
     */
    data class Pin(
        val item: WikiItem,
        val pins: PinsModel? = null,
        val unavailable: Boolean = false,
        val forbidden: Boolean = false,
        val working: Boolean = false,
        val mayPinForEveryone: Boolean = true,
    ) : DialogState {
        fun isPinned(scope: PinScope): Boolean? {
            val pins = pins ?: return null
            val list = if (scope == PinScope.Family) pins.family else pins.personal
            return list.any { it.documentId == item.id }
        }
    }

    /**
     * Who sees the changes of a folder or a page in "What's going on", in a sheet that saves each change at once. The pages stay
     * visible for everyone.
     *
     * @param path of the folder, or of the page like `a/page.md`, null while it is not known
     * @param audiences null while loading
     * @param unavailable the settings could not be loaded (no connection)
     * @param choice what the sheet shows as chosen, ahead of the server while a change is sent; null until [audiences]
     * is there
     * @param forbidden the last change was refused: only editors and admins change it
     * @param ownAccountId the signed-in account, which "People" starts with when the folder above has everyone
     * @param choosingPeople "People" is chosen, but nothing is sent until the first person is checked: there was no one
     * to start with, and an empty choice would mean nobody
     */
    data class FeedAudienceSetting(
        val item: WikiItem,
        val path: String? = null,
        val audiences: FeedAudiencesModel? = null,
        val unavailable: Boolean = false,
        val choice: AudienceChoice? = null,
        val forbidden: Boolean = false,
        val ownAccountId: String? = null,
        val choosingPeople: Boolean = false,
    ) : DialogState {
        /** the audience of the item, a folder or a page */
        val folder: FolderAudience? get() = path?.let { audiences?.audienceOfItem(it, page = item is WikiItem.Document) }

        /** readers get no accounts to choose from */
        val mayChange: Boolean get() = audiences?.accounts?.isNotEmpty() == true

        /**
         * the people "People" starts with: the own ones, else the inherited ones, else the own account below everyone;
         * null when there is no one to start with, as below nobody or without the own account
         */
        val startOfPeople: AudienceChoice.Only?
            get() {
                val folder = folder ?: return null
                (folder.own as? FeedAudience.Only)?.takeIf { it.accountIds.isNotEmpty() }?.let { return AudienceChoice.Only(it.accountIds.toSet()) }
                return when (val inherited = folder.inherited) {
                    FeedAudience.Everyone -> ownAccountId?.let { AudienceChoice.Only(setOf(it)) }
                    is FeedAudience.Only -> inherited.accountIds.takeIf { it.isNotEmpty() }?.let { AudienceChoice.Only(it.toSet()) }
                }
            }
    }
}

/** the choice of the audience sheet */
internal sealed interface AudienceChoice {
    /** no setting of its own, like the folder above */
    data object Inherit : AudienceChoice
    data object Everyone : AudienceChoice

    /** @param accountIds empty: nobody */
    data class Only(val accountIds: Set<String>) : AudienceChoice

    /** @return the setting to send, null to remove the own one */
    fun toAudience(): FeedAudience? = when (this) {
        Inherit -> null
        Everyone -> FeedAudience.Everyone
        is Only -> FeedAudience.Only(accountIds.sorted())
    }

    companion object {
        fun of(own: FeedAudience?): AudienceChoice = when (own) {
            null -> Inherit
            FeedAudience.Everyone -> Everyone
            is FeedAudience.Only -> Only(own.accountIds.toSet())
        }
    }
}

/**
 * A dry run of a move
 *
 * @param parentId the target section, null to rename in place
 * @param name the new name, null to keep it
 */
data class MovePreview(
    val parentId: String?,
    val name: String?,
    val result: MoveResultModel,
)

/** @param path as this device wants it on the server */
internal data class LocalItem(val state: LocalPageState, val path: String)

internal data class UiState(
    /** the own account for the profile button */
    val profileBadge: ProfileBadge? = null,
    val unsyncedDocumentIds: Set<String> = emptySet(),
    /** the pages and folders only this device has, by id */
    val localItems: Map<String, LocalItem> = emptyMap(),
    /** documents the device keeps an earlier version of for the user, see [de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore.keepText] */
    val keptTextDocumentIds: Set<String> = emptySet(),
    val currentDialogState: DialogState? = null,

    val isLoading: Boolean = false,
    /** shows in a snackbar, on top of content that can still be read */
    val error: ScreenError? = null,
    /** when the backend last answered, null if it never did */
    val lastSync: Date? = null,
    /** the backend did not answer the last load, so the list may be out of date */
    val lastSyncFailed: Boolean = false,
    /** the open folder has no stored copy and could not be loaded, shows in place of its content */
    @param:StringRes val folderError: Int? = null,

    /** from the root down to the open folder, starting with the root itself */
    val currentSectionPath: List<SectionItem> = emptyList(),

    /** null until it is known what is in the open folder */
    val folderContent: FolderContent? = null,

    /** the stored content of the folder above the open one, for the back gesture */
    val parentFolderContent: FolderContent? = null,

    /** the selected backend, when its server rejected the session; the cached data stays visible */
    val loginRequiredBackendId: Long? = null,

    /** the upload or download that runs */
    val transfer: TransferProgress? = null,

    /** the audiences of the folders in the feed, null on a server without them or before they are known */
    val feedAudiences: FeedAudiencesModel? = null,

    /** the files on their way to the server, own and others', see [PendingFiles] */
    val pendingFiles: List<PendingFile> = emptyList(),

    /** the own files that are not on the server yet, null while there are none */
    val uploads: UploadsBadge? = null,
) {
    /**
     * @return the files on their way into [folder], one of the folders on the path to the open one; none the folder
     * has already, nor new versions of files that are there
     */
    fun pendingIn(folder: FolderContent?): List<PendingFile> {
        if (folder == null || pendingFiles.isEmpty()) return emptyList()
        val index = currentSectionPath.indexOfFirst { it.id == folder.sectionId }.takeIf { it >= 0 } ?: return emptyList()
        val path = currentSectionPath.subList(1, index + 1).joinToString("/") { it.name }
        return pendingFiles.filter { it.replaces == null && it.path.substringBeforeLast('/', "") == path && !folder.hasItemNamed(it.name) }
    }

    /**
     * @return the setting of the open folder itself, null when it has none, or when [sectionId] is not the open folder
     * (the content of the last one stays while the next loads). An inherited setting is not marked.
     */
    fun openFolderFeedAudience(sectionId: String): FeedAudience? {
        val audiences = feedAudiences?.takeIf { it.audiences.isNotEmpty() } ?: return null
        if (currentSectionPath.lastOrNull()?.id != sectionId) return null
        val path = currentSectionPath.drop(1).joinToString("/") { it.name }
        return audiences.audienceOf(path).own
    }

    /** @return the setting of [document], a page in the open folder, null when it has none of its own */
    fun ownFeedAudience(document: DocumentData): FeedAudience? {
        val audiences = feedAudiences?.takeIf { it.documents.isNotEmpty() } ?: return null
        val path = (currentSectionPath.drop(1).map { it.name } + "${document.name}.md").joinToString("/")
        return audiences.audienceOfItem(path, page = true).own
    }

    /** @return the setting of [section], a subfolder of the open one, null when it has none of its own */
    fun ownFeedAudience(section: SectionData): FeedAudience? {
        val audiences = feedAudiences?.takeIf { it.audiences.isNotEmpty() } ?: return null
        val path = (currentSectionPath.drop(1).map { it.name } + section.name).joinToString("/")
        return audiences.audienceOf(path).own
    }

    val canGoUp: Boolean get() = currentSectionPath.size > 1

    /**
     * What the back gesture shows while it is dragged, null to show nothing. Right after the folder changed, the content
     * of the former parent may still be there, and must not pass as the new one.
     */
    val parentPreview: FolderContent?
        get() = parentFolderContent?.takeIf { it.sectionId == currentSectionPath.getOrNull(currentSectionPath.lastIndex - 1)?.id }

    /** nothing can be created in a folder that is not known */
    val fabConfig: FabConfig<FileBrowserFabId> get() = if (folderContent == null) FabConfig() else CreateItemsFabConfig
}

sealed class FileBrowserFabId {
    data object FAB : FileBrowserFabId()
    data object CreateDocument : FileBrowserFabId()
    data object CreateSection : FileBrowserFabId()
    data object UploadResource : FileBrowserFabId()
}

val CreateItemsFabConfig = FabConfig(
    right = listOf(
        FabConfig.Fab(
            id = FileBrowserFabId.FAB,
            description = R.string.create,
            icon = MaterialDesignIconic.Icon.gmi_plus,
        ),
        FabConfig.Fab(
            id = FileBrowserFabId.UploadResource,
            description = R.string.upload_resource,
            icon = MaterialDesignIconic.Icon.gmi_attachment_alt,
        ),
        FabConfig.Fab(
            id = FileBrowserFabId.CreateDocument,
            description = R.string.create_document,
            icon = MaterialDesignIconic.Icon.gmi_file_add,
        ),
        FabConfig.Fab(
            id = FileBrowserFabId.CreateSection,
            description = R.string.create_section,
            icon = MaterialDesignIconic.Icon.gmi_folder,
        )
    )
)

/**
 * @param canRetry loading the folder again can fix it; a failed action is simply tapped again
 */
internal data class ScreenError(@param:StringRes val message: Int, val canRetry: Boolean)

/** Where a failure to load the open folder shows, see docs/error-handling.md */
internal enum class LoadFailurePlace { InPlaceOfContent, Snackbar, Nowhere }

/**
 * @param contentShown the stored copy of this folder is on the screen
 * @param userAsked the user asked for this load, and is waiting for its result
 */
internal fun placeOfLoadFailure(contentShown: Boolean, userAsked: Boolean): LoadFailurePlace = when {
    !contentShown -> LoadFailurePlace.InPlaceOfContent
    userAsked -> LoadFailurePlace.Snackbar
    else -> LoadFailurePlace.Nowhere
}

/** A short confirmation or hint, turned into text by the screen */
internal sealed interface BrowserMessage {
    data object NotAvailableOffline : BrowserMessage
    data object RenamedWithoutLinks : BrowserMessage
    data object AudienceChangeFailed : BrowserMessage

    /** a file was added, it goes to the server in the background */
    data object FileStaged : BrowserMessage
    data class Moved(val newPath: String, val documents: Int) : BrowserMessage

    /** a move failed after its dialog was closed */
    data class MoveFailed(val name: String, @param:StringRes val reason: Int) : BrowserMessage

    /** a message that needs nothing filled in */
    data class Text(@param:StringRes val text: Int) : BrowserMessage
}
