package de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.avatar.data.Avatar
import de.markusressel.mkdocseditor.feature.avatar.ui.compose.UserAvatar
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudience
import de.markusressel.mkdocseditor.feature.dashboard.domain.FolderAudience
import de.markusressel.mkdocseditor.feature.editor.ui.compose.parsePeerColor
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.ui.AudienceChoice
import de.markusressel.mkdocseditor.feature.filebrowser.ui.DialogState
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.NobodyAvatar
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.feedAudienceText
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.util.compose.CombinedPreview
import de.markusressel.mkdocsrestclient.dashboard.FeedAudienceModel
import de.markusressel.mkdocsrestclient.dashboard.FeedAudiencesModel
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorModel

private val NEUTRAL_ACCOUNT_COLOR = Color(0xFF868E96)

/** Who sees the activity of a folder in "What's going on". Each change is saved at once; a reader only sees it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FeedAudienceSheet(
    state: DialogState.FeedAudienceSetting,
    onChoice: (AudienceChoice) -> Unit,
    onPeople: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        FeedAudienceSheetContent(state, onChoice, onPeople)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FeedAudienceSheetContent(
    state: DialogState.FeedAudienceSetting,
    onChoice: (AudienceChoice) -> Unit,
    onPeople: () -> Unit,
) {
    val accounts = state.audiences?.accounts.orEmpty()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
    ) {
        Text(stringResource(R.string.feed_audience_title), style = MaterialTheme.typography.titleLarge)
        state.path?.let { path ->
            Row(modifier = Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (state.item is WikiItem.Document) Icons.Outlined.Description else Icons.Outlined.Folder,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    modifier = Modifier.padding(start = 6.dp),
                    text = path.ifEmpty { "/" }.replace("/", " / ").trim(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        val folder = state.folder
        val choice = state.choice
        when {
            state.unavailable -> Text(
                modifier = Modifier.padding(top = 16.dp),
                text = stringResource(R.string.feed_audience_unavailable),
                color = MaterialTheme.colorScheme.error,
            )

            folder == null || choice == null -> LinearProgressIndicator(modifier = Modifier
                .fillMaxWidth()
                .padding(top = 16.dp))

            else -> {
                ChoiceButtons(choice, state.mayChange) { chosen ->
                    when (chosen) {
                        AudienceChoice.Inherit, AudienceChoice.Everyone -> onChoice(chosen)
                        // who it starts with is decided where the own account is known
                        is AudienceChoice.Only -> if (choice !is AudienceChoice.Only) onPeople()
                    }
                }
                Text(
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .testTag("feed-audience-inherited"),
                    text = inheritedText(folder, accounts),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (choice is AudienceChoice.Only) {
                    if (state.mayChange) {
                        PeopleChips(accounts, choice.accountIds) { onChoice(AudienceChoice.Only(it)) }
                    } else {
                        Text(
                            modifier = Modifier.padding(top = 16.dp),
                            text = feedAudienceText(FeedAudience.Only(choice.accountIds.sorted()), accounts),
                        )
                    }
                    if (state.choosingPeople) {
                        Text(
                            modifier = Modifier.padding(top = 12.dp),
                            text = stringResource(R.string.feed_audience_choose_people),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else if (choice.accountIds.isEmpty()) {
                        NobodyLine()
                    }
                }

                Text(
                    modifier = Modifier.padding(top = 16.dp),
                    text = stringResource(R.string.feed_audience_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.forbidden || !state.mayChange) {
                    Text(
                        modifier = Modifier.padding(top = 8.dp),
                        text = stringResource(R.string.feed_audience_forbidden),
                        color = if (state.forbidden) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChoiceButtons(choice: AudienceChoice, enabled: Boolean, onChoice: (AudienceChoice) -> Unit) {
    val options = listOf(
        Triple(AudienceChoice.Inherit, R.string.feed_audience_inherit, "feed-audience-inherit"),
        Triple(AudienceChoice.Everyone, R.string.feed_audience_everyone, "feed-audience-everyone"),
        Triple(AudienceChoice.Only(emptySet()), R.string.feed_audience_only, "feed-audience-only"),
    )
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp),
    ) {
        options.forEachIndexed { index, (option, label, tag) ->
            SegmentedButton(
                modifier = Modifier.testTag(tag),
                selected = if (option is AudienceChoice.Only) choice is AudienceChoice.Only else choice == option,
                onClick = { onChoice(option) },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                label = { Text(stringResource(label), maxLines = 1) },
            )
        }
    }
}

/** "From MIC Orga/Markus: Markus, Anna", or what applies without any setting above */
@Composable
private fun inheritedText(folder: FolderAudience, accounts: List<FeedAuthorModel>): String {
    val inherited = feedAudienceText(folder.inherited, accounts)
    return when (val from = folder.inheritedFrom) {
        null -> stringResource(R.string.feed_audience_from_top, inherited)
        // the root has a setting of its own
        "" -> stringResource(R.string.feed_audience_from_wiki, inherited)
        else -> stringResource(R.string.feed_audience_from, from, inherited)
    }
}

/** the active accounts, and those of the setting that are no longer active, so they are not dropped unseen */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PeopleChips(
    accounts: List<FeedAuthorModel>,
    selected: Set<String>,
    onChange: (Set<String>) -> Unit,
) {
    val known = accounts.mapNotNull { it.accountId }.toSet()
    FlowRow(
        modifier = Modifier.padding(top = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        accounts.forEach { account ->
            val id = account.accountId ?: return@forEach
            PersonChip(
                name = account.displayName,
                checked = id in selected,
                avatar = {
                    UserAvatar(
                        modifier = Modifier.size(24.dp),
                        name = account.displayName,
                        color = parsePeerColor(account.color) ?: NEUTRAL_ACCOUNT_COLOR,
                        avatar = Avatar.of(account.accountId, account.avatar),
                        textStyle = MaterialTheme.typography.labelSmall,
                    )
                },
            ) { onChange(if (it) selected + id else selected - id) }
        }
        (selected - known).sorted().forEach { id ->
            PersonChip(name = stringResource(R.string.feed_audience_inactive_account), checked = true, avatar = null) {
                onChange(selected - id)
            }
        }
    }
}

@Composable
private fun PersonChip(name: String, checked: Boolean, avatar: (@Composable () -> Unit)?, onCheckedChange: (Boolean) -> Unit) {
    FilterChip(
        selected = checked,
        onClick = { onCheckedChange(!checked) },
        label = { Text(name) },
        leadingIcon = avatar,
        trailingIcon = if (checked) {
            { Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
        } else null,
    )
}

/** nobody is a choice of its own, and easy to make by accident, so it is said plainly */
@Composable
private fun NobodyLine() {
    Row(
        modifier = Modifier
            .padding(top = 12.dp)
            .testTag("feed-audience-nobody"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NobodyAvatar(size = 24.dp, color = MaterialTheme.colorScheme.error)
        Spacer(Modifier.size(8.dp))
        Text(
            text = stringResource(R.string.feed_audience_nobody),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@CombinedPreview
@Composable
private fun FeedAudienceSheetPreview() {
    val audiences = FeedAudiencesModel(
        audiences = listOf(FeedAudienceModel(sectionId = "m", path = "MIC Orga/Markus", accountIds = listOf("m1", "a1"))),
        accounts = listOf(
            FeedAuthorModel(accountId = "m1", username = "markus", displayName = "Markus", color = "#e8590c"),
            FeedAuthorModel(accountId = "a1", username = "anna", displayName = "Anna", color = "#7048e8"),
            FeedAuthorModel(accountId = "b1", username = "ben", displayName = "Ben", color = "#1971c2"),
        ),
    )
    MkDocsEditorTheme {
        FeedAudienceSheetContent(
            state = DialogState.FeedAudienceSetting(
                item = WikiItem.Section(SectionData(0, "s", "Steuer", emptyList(), emptyList(), emptyList())),
                path = "MIC Orga/Markus/Steuer",
                audiences = audiences,
                choice = AudienceChoice.Only(setOf("m1", "a1")),
            ),
            onChoice = {},
            onPeople = {},
        )
    }
}
