package de.markusressel.mkdocseditor.feature.common.ui.compose.topbar

import androidx.compose.foundation.clickable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.FeedAudienceIndicator
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import de.markusressel.mkdocseditor.feature.common.ui.compose.barsAndCutout
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import com.mikepenz.iconics.compose.Image
import com.mikepenz.iconics.typeface.library.materialdesigniconic.MaterialDesignIconic
import de.markusressel.mkdocseditor.extensions.common.android.isComposePreview
import de.markusressel.mkdocseditor.feature.editor.ui.compose.OnlineUsersAction
import de.markusressel.mkdocseditor.feature.editor.ui.compose.ConnectionAction
import de.markusressel.mkdocseditor.feature.editor.ui.compose.ViewSettingsAction
import de.markusressel.mkdocseditor.feature.editor.ui.compose.PageReferencesAction
import de.markusressel.mkdocseditor.feature.editor.ui.compose.MoreAction
import de.markusressel.mkdocseditor.feature.editor.ui.compose.EditorModeAction

internal const val TOP_APP_BAR_TITLE_TAG = "top-app-bar-title"

@Composable
fun MkDocsEditorTopAppBar(
    title: String,
    canGoBack: Boolean = true,
    onBackClicked: (() -> Unit)? = null,
) {
    MkDocsEditorTopAppBar<TopAppBarAction>(
        title = title,
        canGoBack = canGoBack,
        onBackClicked = onBackClicked,
    )
}

@Composable
internal fun <T : TopAppBarAction> MkDocsEditorTopAppBar(
    title: String,
    subtitle: String? = null,
    canGoBack: Boolean = true,
    onBackClicked: (() -> Unit)? = null,
    actions: List<T> = emptyList(),
    onActionClicked: (T) -> Unit = {},
    windowInsets: WindowInsets = WindowInsets.barsAndCutout.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
    onTitleClicked: (() -> Unit)? = null,
) {
    val defaultNavigationAction: () -> Unit = if (isComposePreview().not()) {
        val navigator = LocalNavigator.currentOrThrow
        { navigator.pop() }
    } else {
        {}
    }

    TopAppBar(
        windowInsets = windowInsets,
        title = {
            Column(
                modifier = if (onTitleClicked != null) {
                    Modifier
                        .testTag(TOP_APP_BAR_TITLE_TAG)
                        .clickable(onClick = onTitleClicked)
                } else {
                    Modifier
                },
            ) {
                Text(text = title)
                if (subtitle != null) {
                    Text(text = subtitle, style = MaterialTheme.typography.labelSmall)
                }
            }
        },
        navigationIcon = {
            if (canGoBack) {
                IconButton(onClick = onBackClicked ?: defaultNavigationAction) {
                    Image(
                        asset = MaterialDesignIconic.Icon.gmi_arrow_back,
                        colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onSurface)
                    )
                }
            }
        },
        actions = {
            actions.forEach { action ->
                when (action) {
                    is TopAppBarAction.FileBrowser.Search -> {
                        SearchAction(
                            modifier = Modifier.align(Alignment.CenterVertically),
                            onClick = { onActionClicked(action) }
                        )
                    }

                    is TopAppBarAction.FileBrowser.Profile -> {
                        ProfileAction(
                            modifier = Modifier.align(Alignment.CenterVertically),
                            badge = action.badge,
                            onClick = { onActionClicked(action) }
                        )
                    }

                    is TopAppBarAction.FileBrowser.Uploads -> {
                        UploadsAction(
                            modifier = Modifier.align(Alignment.CenterVertically),
                            badge = action.badge,
                            onClick = { onActionClicked(action) }
                        )
                    }

                    is TopAppBarAction.CodeEditor.EditorModeAction -> {
                        EditorModeAction(
                            modifier = Modifier.align(Alignment.CenterVertically),
                            mode = action.mode,
                            onClick = { onActionClicked(action) }
                        )
                    }
                    is TopAppBarAction.CodeEditor.ConnectionAction -> {
                        ConnectionAction(
                            modifier = Modifier.align(Alignment.CenterVertically),
                            indicator = action.indicator,
                            onClick = { onActionClicked(action) }
                        )
                    }

                    is TopAppBarAction.CodeEditor.ViewSettingsAction -> {
                        ViewSettingsAction(
                            modifier = Modifier.align(Alignment.CenterVertically),
                            onClick = { onActionClicked(action) },
                        )
                    }

                    is TopAppBarAction.CodeEditor.PageReferencesAction -> {
                        PageReferencesAction(
                            modifier = Modifier.align(Alignment.CenterVertically),
                            onClick = { onActionClicked(action) }
                        )
                    }

                    is TopAppBarAction.CodeEditor.MoreAction -> {
                        MoreAction(
                            modifier = Modifier.align(Alignment.CenterVertically),
                            entries = action.entries,
                            uploads = action.uploads,
                            onEntryClicked = { onActionClicked(sameKind(it)) },
                        )
                    }

                    is TopAppBarAction.CodeEditor.ShareLinkAction,
                    is TopAppBarAction.CodeEditor.PrintAction,
                    is TopAppBarAction.CodeEditor.ShowInBrowserAction,
                    is TopAppBarAction.CodeEditor.QrCodesAction,
                    is TopAppBarAction.CodeEditor.HistoryAction,
                    is TopAppBarAction.CodeEditor.UploadsAction,
                    is TopAppBarAction.CodeEditor.MenuDivider,
                    is TopAppBarAction.CodeEditor.RenameAction,
                    is TopAppBarAction.CodeEditor.MoveAction,
                    is TopAppBarAction.CodeEditor.PinAction,
                    is TopAppBarAction.CodeEditor.DeleteAction,
                    is TopAppBarAction.CodeEditor.FeedAudienceAction,
                    is TopAppBarAction.CodeEditor.FollowUserAction -> Unit

                    is TopAppBarAction.CodeEditor.FeedAudienceIndicatorAction -> {
                        IconButton(
                            modifier = Modifier
                                .align(Alignment.CenterVertically)
                                .testTag("page-feed-audience"),
                            onClick = { onActionClicked(action) },
                        ) {
                            FeedAudienceIndicator(action.audience, action.accounts, size = 22.dp)
                        }
                    }

                    is TopAppBarAction.CodeEditor.OnlineUsersAction -> {
                        OnlineUsersAction(
                            modifier = Modifier.align(Alignment.CenterVertically),
                            remotePeers = action.remotePeers,
                            onFollowClicked = { onActionClicked(sameKind(TopAppBarAction.CodeEditor.FollowUserAction(it))) },
                        )
                    }
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
//                    navigationIconContentColor = MaterialTheme.colorScheme.primary,
//                    actionIconContentColor = MaterialTheme.colorScheme.primary,
        )
    )
}

/** The entries of a menu action are actions of the same kind as the menu itself */
@Suppress("UNCHECKED_CAST")
private fun <T : TopAppBarAction> sameKind(action: TopAppBarAction): T = action as T
