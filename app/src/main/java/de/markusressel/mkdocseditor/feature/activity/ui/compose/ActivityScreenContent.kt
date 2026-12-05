package de.markusressel.mkdocseditor.feature.activity.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.activity.ui.ActivityViewModel.UiEvent
import de.markusressel.mkdocseditor.feature.activity.ui.ActivityViewModel.UiState
import de.markusressel.mkdocseditor.feature.common.ui.compose.TabContentScaffold
import de.markusressel.mkdocseditor.feature.common.ui.compose.topbar.MkDocsEditorTopAppBar
import de.markusressel.mkdocseditor.feature.dashboard.ui.compose.FeedRows
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.util.compose.CombinedPreview
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorModel
import de.markusressel.mkdocsrestclient.dashboard.FeedEntryModel
import de.markusressel.mkdocsrestclient.dashboard.FeedKind
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ActivityScreenContent(uiState: UiState, onUiEvent: (UiEvent) -> Unit, onBack: () -> Unit) {
    TabContentScaffold(
        topBar = { MkDocsEditorTopAppBar(title = stringResource(R.string.screen_activity_title), canGoBack = true, onBackClicked = onBack) },
    ) { paddingValues ->
        PullToRefreshBox(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
            isRefreshing = uiState.loading,
            onRefresh = { onUiEvent(UiEvent.Refresh) },
        ) {
            val now = remember(uiState.entries) { Date() }
            val hiddenDescription = stringResource(R.string.activity_hidden_entry)
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                if (uiState.hiddenSupported) {
                    item(key = "show-hidden") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("activity-show-hidden")
                                .toggleable(
                                    value = uiState.showHidden,
                                    role = Role.Switch,
                                    onValueChange = { onUiEvent(UiEvent.ShowHiddenChanged(it)) },
                                )
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(modifier = Modifier.weight(1f), text = stringResource(R.string.activity_show_hidden))
                            Switch(checked = uiState.showHidden, onCheckedChange = null)
                        }
                    }
                }
                if (!uiState.loading && uiState.entries.isEmpty()) {
                    item { Hint(if (uiState.failed) R.string.activity_failed else R.string.activity_empty) }
                }
                items(uiState.rows, key = { it.newest.id }) { row ->
                    // the entries of a row are of one page, so all of them are hidden or none
                    val hidden = row.newest.hidden
                    Box(
                        modifier = Modifier
                            .alpha(if (hidden) HIDDEN_ALPHA else 1f)
                            .semantics { if (hidden) stateDescription = hiddenDescription },
                    ) {
                        FeedRows(
                            rows = listOf(row),
                            now = now,
                            isExpanded = uiState::isExpanded,
                            onEntryClicked = { onUiEvent(UiEvent.EntryClicked(it)) },
                            onToggle = { onUiEvent(UiEvent.GroupToggled(it)) },
                            tappable = uiState::opens,
                        )
                    }
                }
                if (uiState.next != null) {
                    item {
                        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            TextButton(enabled = !uiState.loadingOlder, onClick = { onUiEvent(UiEvent.LoadOlder) }) {
                                Text(stringResource(R.string.dashboard_feed_older))
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val HIDDEN_ALPHA = 0.6f

@Composable
private fun Hint(text: Int) {
    Text(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
        text = stringResource(text),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@CombinedPreview
@Composable
private fun ActivityScreenContentPreview() {
    val anna = FeedAuthorModel(accountId = "a1", username = "anna", displayName = "Anna", color = "#1971c2")
    MkDocsEditorTheme {
        ActivityScreenContent(
            uiState = UiState(
                loading = false,
                hiddenSupported = true,
                showHidden = true,
                entries = listOf(
                    FeedEntryModel(id = "1", time = Date(), kind = FeedKind.DELETED, itemType = "document", path = "Garten/Beet.md", authors = listOf(anna)),
                    FeedEntryModel(id = "2", time = Date(), kind = FeedKind.CREATED, itemType = "section", documentId = "s1", path = "Garten", authors = listOf(anna), hidden = true),
                ),
            ),
            onUiEvent = {},
            onBack = {},
        )
    }
}
