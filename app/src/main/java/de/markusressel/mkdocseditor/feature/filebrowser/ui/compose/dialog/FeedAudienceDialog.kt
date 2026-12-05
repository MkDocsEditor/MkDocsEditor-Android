package de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.avatar.data.Avatar
import de.markusressel.mkdocseditor.feature.avatar.ui.compose.UserAvatar
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudience
import de.markusressel.mkdocseditor.feature.editor.ui.compose.parsePeerColor
import de.markusressel.mkdocseditor.feature.filebrowser.ui.AudienceChoice
import de.markusressel.mkdocseditor.feature.filebrowser.ui.DialogState
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorModel

private val NEUTRAL_ACCOUNT_COLOR = Color(0xFF868E96)

/**
 * Who sees the changes of a folder in "What's going on": like the folder above, everyone, or only some accounts.
 * A reader sees the setting, but can not change it.
 */
@Composable
internal fun FeedAudienceDialog(
    state: DialogState.FeedAudienceSetting,
    onChoice: (AudienceChoice) -> Unit,
    onSave: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    val accounts = state.audiences?.accounts.orEmpty()
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(R.string.feed_audience_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                state.path?.let {
                    Text(
                        modifier = Modifier.padding(bottom = 8.dp),
                        text = it,
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                Text(
                    text = stringResource(R.string.feed_audience_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val folder = state.folder
                val choice = state.choice
                when {
                    state.unavailable -> Text(
                        modifier = Modifier.padding(top = 16.dp),
                        text = stringResource(R.string.feed_audience_unavailable),
                        color = MaterialTheme.colorScheme.error,
                    )

                    folder == null || choice == null -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 16.dp))

                    else -> {
                        val enabled = state.mayChange && !state.working
                        val inherited = feedAudienceText(folder.inherited, accounts)
                        ChoiceRow(
                            label = stringResource(R.string.feed_audience_inherit),
                            detail = folder.inheritedFrom?.let { stringResource(R.string.feed_audience_inherited_from, it, inherited) }
                                ?: stringResource(R.string.feed_audience_inherited, inherited),
                            selected = choice == AudienceChoice.Inherit,
                            enabled = enabled,
                            tag = "feed-audience-inherit",
                        ) { onChoice(AudienceChoice.Inherit) }
                        ChoiceRow(
                            label = stringResource(R.string.feed_audience_everyone),
                            selected = choice == AudienceChoice.Everyone,
                            enabled = enabled,
                            tag = "feed-audience-everyone",
                        ) { onChoice(AudienceChoice.Everyone) }
                        val own = folder.own
                        ChoiceRow(
                            label = stringResource(R.string.feed_audience_only),
                            // a reader has no names, but still sees whom the setting counts
                            detail = if (!state.mayChange && own is FeedAudience.Only) feedAudienceText(own, accounts) else null,
                            selected = choice is AudienceChoice.Only,
                            enabled = enabled,
                            tag = "feed-audience-only",
                        ) {
                            if (choice !is AudienceChoice.Only) {
                                // the own accounts, else the inherited ones, as a start
                                val start = (own as? FeedAudience.Only ?: folder.inherited as? FeedAudience.Only)?.accountIds
                                onChoice(AudienceChoice.Only(start?.toSet().orEmpty()))
                            }
                        }
                        if (choice is AudienceChoice.Only && state.mayChange) {
                            AccountChecklist(accounts, choice.accountIds, enabled) { onChoice(AudienceChoice.Only(it)) }
                            if (choice.accountIds.isEmpty()) {
                                Text(
                                    modifier = Modifier.padding(top = 8.dp),
                                    text = stringResource(R.string.feed_audience_pick_one),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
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
        },
        confirmButton = {
            if (state.mayChange) {
                TextButton(modifier = Modifier.testTag("feed-audience-save"), onClick = onSave, enabled = state.canSave) {
                    Text(stringResource(R.string.save))
                }
            } else {
                TextButton(onClick = onDismissRequest) { Text(stringResource(R.string.done)) }
            }
        },
        dismissButton = if (state.mayChange) {
            { TextButton(onClick = onDismissRequest) { Text(stringResource(R.string.cancel)) } }
        } else null,
    )
}

/** "everyone", "only Anna, Ben", or for a reader, who gets no names, "only 2 accounts" */
@Composable
internal fun feedAudienceText(audience: FeedAudience, accounts: List<FeedAuthorModel>): String = when (audience) {
    FeedAudience.Everyone -> stringResource(R.string.feed_audience_everyone_short)
    is FeedAudience.Only -> {
        val names = audience.accountIds.map { id -> accounts.firstOrNull { it.accountId == id }?.displayName }
        if (names.all { it != null }) {
            stringResource(R.string.feed_audience_only_names, names.filterNotNull().joinToString(", "))
        } else {
            pluralStringResource(R.plurals.feed_audience_only_count, names.size, names.size)
        }
    }
}

@Composable
private fun ChoiceRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    tag: String,
    detail: String? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .testTag(tag)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(label)
            detail?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** the active accounts, and those of the setting that are no longer active, so they are not dropped unseen */
@Composable
private fun AccountChecklist(
    accounts: List<FeedAuthorModel>,
    selected: Set<String>,
    enabled: Boolean,
    onChange: (Set<String>) -> Unit,
) {
    val known = accounts.mapNotNull { it.accountId }.toSet()
    Column(modifier = Modifier.padding(start = 24.dp)) {
        accounts.forEach { account ->
            val id = account.accountId ?: return@forEach
            AccountRow(
                name = account.displayName,
                avatar = {
                    UserAvatar(
                        modifier = Modifier.size(24.dp),
                        name = account.displayName,
                        color = parsePeerColor(account.color) ?: NEUTRAL_ACCOUNT_COLOR,
                        avatar = Avatar.of(account.accountId, account.avatar),
                    )
                },
                checked = id in selected,
                enabled = enabled,
            ) { onChange(if (it) selected + id else selected - id) }
        }
        (selected - known).sorted().forEach { id ->
            AccountRow(
                name = stringResource(R.string.feed_audience_inactive_account),
                avatar = null,
                checked = true,
                enabled = enabled,
            ) { onChange(selected - id) }
        }
    }
}

@Composable
private fun AccountRow(
    name: String,
    avatar: (@Composable () -> Unit)?,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheckedChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        avatar?.let {
            Column(modifier = Modifier.padding(start = 8.dp)) { it() }
        }
        Text(modifier = Modifier.padding(start = 8.dp), text = name)
    }
}
