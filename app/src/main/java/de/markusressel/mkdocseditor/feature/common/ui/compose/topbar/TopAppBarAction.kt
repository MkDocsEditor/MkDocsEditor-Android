package de.markusressel.mkdocseditor.feature.common.ui.compose.topbar

import de.markusressel.mkdocseditor.feature.avatar.data.ProfileBadge
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudience
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadsBadge
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorModel

import de.markusressel.mkdocseditor.feature.editor.ui.ConnectionIndicator
import de.markusressel.mkdocseditor.feature.editor.ui.compose.SplitMode
import de.markusressel.mkdocsrestclient.sync.automerge.RemotePeer

internal sealed interface TopAppBarAction {
    sealed interface CodeEditor : TopAppBarAction {
        data object ShowInBrowserAction : CodeEditor
        data object ShareLinkAction : CodeEditor
        /** "Print / save as PDF…" */
        data object PrintAction : CodeEditor
        /**
         * A menu with the actions that are not in the bar, so that a short title still fits
         *
         * @param entries the actions of the menu, [MenuDivider] between groups
         * @param uploads the mark of [UploadsAction] in the menu, shown on the menu button too
         */
        data class MoreAction(val entries: List<CodeEditor>, val uploads: UploadsBadge? = null) : CodeEditor
        data object MenuDivider : CodeEditor
        data object RenameAction : CodeEditor
        data object MoveAction : CodeEditor
        data object PinAction : CodeEditor
        data object DeleteAction : CodeEditor

        /** "Activity shown to…" in the menu */
        data object FeedAudienceAction : CodeEditor

        /** who sees the activity of the page, in the bar; opens the same sheet as [FeedAudienceAction] */
        data class FeedAudienceIndicatorAction(
            val audience: FeedAudience,
            val accounts: List<FeedAuthorModel>,
        ) : CodeEditor
        /** @param mode the arrangement of the edit mode, null while reading */
        data class EditorModeAction(val mode: SplitMode?) : CodeEditor
        data class OnlineUsersAction(val remotePeers: List<RemotePeer>) : CodeEditor
        data class FollowUserAction(val instanceId: String) : CodeEditor
        data object PageReferencesAction : CodeEditor
        /** the QR code stickers of the page */
        data object QrCodesAction : CodeEditor
        /** the own files that are not on the server yet */
        data object UploadsAction : CodeEditor
        /** the revision history of the page */
        data object HistoryAction : CodeEditor
        /** opens the sheet with the view settings of the editor */
        data object ViewSettingsAction : CodeEditor
        data class ConnectionAction(val indicator: ConnectionIndicator) : CodeEditor
    }

    sealed interface FileBrowser : TopAppBarAction {
        data object Search : FileBrowser
        /** @param badge the own account, null shows an icon */
        data class Profile(val badge: ProfileBadge? = null) : FileBrowser
        /** the own files that are not on the server yet; only shown while there are some */
        data class Uploads(val badge: UploadsBadge) : FileBrowser
    }
}