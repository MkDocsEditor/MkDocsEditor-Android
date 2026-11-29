package de.markusressel.mkdocseditor.feature.dashboard.ui.compose

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.avatar.data.Avatar
import de.markusressel.mkdocseditor.feature.avatar.ui.compose.UserAvatar
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedRow
import de.markusressel.mkdocseditor.feature.editor.ui.compose.parsePeerColor
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorModel
import de.markusressel.mkdocsrestclient.dashboard.FeedEntryModel
import de.markusressel.mkdocsrestclient.dashboard.FeedKind
import java.util.Date

/** the color of `:disk` and `:server` on the backend */
private val NEUTRAL_AUTHOR_COLOR = Color(0xFF868E96)

internal const val FEED_ROW_TAG = "feed-row"

/**
 * The rows of the changes, for the dashboard and the activity screen. A group shows its single edits below it while
 * it is open.
 *
 * @param tappable an entry that can not be opened, for example of a page that is gone, shows without a tap
 */
@Composable
internal fun FeedRows(
    rows: List<FeedRow>,
    now: Date,
    isExpanded: (FeedRow) -> Boolean,
    onEntryClicked: (FeedEntryModel) -> Unit,
    onToggle: (FeedRow) -> Unit,
    tappable: (FeedEntryModel) -> Boolean = { true },
) {
    fun clickOf(entry: FeedEntryModel): (() -> Unit)? = if (tappable(entry)) ({ onEntryClicked(entry) }) else null
    rows.forEach { row ->
        if (row.isGroup) {
            val expanded = isExpanded(row)
            FeedGroup(row = row, now = now, expanded = expanded, onClick = clickOf(row.newest), onToggle = { onToggle(row) })
            if (expanded) {
                Column(modifier = Modifier.padding(start = 24.dp)) {
                    row.entries.forEach { entry -> FeedEntry(entry = entry, now = now, onClick = clickOf(entry)) }
                }
            }
        } else {
            FeedEntry(entry = row.newest, now = now, onClick = clickOf(row.newest))
        }
    }
}

@Composable
private fun FeedEntry(entry: FeedEntryModel, now: Date, onClick: (() -> Unit)?) {
    val time = feedTime(entry.time, now) ?: stringResource(R.string.feed_just_now)
    val authors = entry.authors.joinToString(", ") { it.displayName }
    val what = when (entry.kind) {
        FeedKind.CREATED -> stringResource(R.string.feed_created)
        FeedKind.DELETED -> stringResource(R.string.feed_deleted)
        FeedKind.MOVED -> entry.oldPath?.let { stringResource(R.string.feed_moved, it) }
        else -> entry.summary?.headings?.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.feed_edited_in, it.joinToString(", ")) }
    }
    val counts = entry.summary?.takeIf { entry.kind == FeedKind.EDITED }?.let { ChangeCountsText(it.linesAdded, it.linesRemoved) }
    ListItem(
        modifier = Modifier.testTag(FEED_ROW_TAG).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = { AuthorAvatar(entry.authors.firstOrNull()) },
        headlineContent = { Text(entry.shownTitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(listOf(authors, time).filter { it.isNotEmpty() }.joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis)
                what?.let { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                counts?.let { Text(it, maxLines = 1) }
            }
        },
    )
}

/**
 * The edits of one document. A tap opens the newest at its change, like its own row would; the button shows the single
 * edits. It has no line counts: those of several edits can not be added up.
 */
@Composable
private fun FeedGroup(row: FeedRow, now: Date, expanded: Boolean, onClick: (() -> Unit)?, onToggle: () -> Unit) {
    val time = feedTime(row.newest.time, now) ?: stringResource(R.string.feed_just_now)
    val authors = row.authors.joinToString(", ") { it.displayName }
    val edits = pluralStringResource(R.plurals.feed_edits, row.entries.size, row.entries.size)
    val what = row.headings.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.feed_edited_in, it.joinToString(", ")) }
    ListItem(
        modifier = Modifier.testTag(FEED_ROW_TAG).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = { AuthorAvatar(row.newest.authors.firstOrNull()) },
        headlineContent = { Text(row.newest.shownTitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(listOf(authors, time).filter { it.isNotEmpty() }.joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(edits, maxLines = 1)
                what?.let { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
        },
        trailingContent = {
            IconButton(onClick = onToggle) {
                Icon(
                    if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = stringResource(if (expanded) R.string.feed_hide_edits else R.string.feed_show_edits),
                )
            }
        },
    )
}

@Composable
private fun AuthorAvatar(author: FeedAuthorModel?) {
    Box(modifier = Modifier.size(36.dp)) {
        author ?: return@Box
        UserAvatar(
            modifier = Modifier.size(36.dp),
            name = author.displayName,
            color = parsePeerColor(author.color) ?: NEUTRAL_AUTHOR_COLOR,
            avatar = Avatar.of(author.accountId, author.avatar),
        )
    }
}

