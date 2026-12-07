package de.markusressel.mkdocseditor.feature.filebrowser.ui.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.avatar.data.Avatar
import de.markusressel.mkdocseditor.feature.avatar.ui.compose.UserAvatar
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudience
import de.markusressel.mkdocseditor.feature.editor.ui.compose.parsePeerColor
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.util.compose.CombinedPreview
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorModel

private val NEUTRAL_ACCOUNT_COLOR = Color(0xFF868E96)

/** more avatars than these make a "+N" */
private const val MAX_AVATARS = 3

/**
 * Who sees the activity of a folder that has a setting of its own: the avatars of up to three accounts and "+N" for
 * the others, a group for everyone, an empty struck-through avatar and "Nobody" for nobody. A reader gets no accounts, so no avatars either: the
 * number of people shows then.
 */
@Composable
internal fun FeedAudienceIndicator(
    audience: FeedAudience,
    accounts: List<FeedAuthorModel>,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    /** "Nobody" next to the empty avatar; off where the names are written out anyway */
    nobodyLabel: Boolean = true,
) {
    val description = stringResource(R.string.section_feed_audience_narrowed, feedAudienceText(audience, accounts))
    Row(
        modifier = modifier
            .testTag("feed-audience-indicator")
            .clearAndSetSemantics { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (audience) {
            FeedAudience.Everyone -> SymbolCircle(size) { Icon(Icons.Outlined.Group, contentDescription = null, modifier = Modifier.size(size * 0.7f)) }
            is FeedAudience.Only -> {
                val known = audience.accountIds.mapNotNull { id -> accounts.firstOrNull { it.accountId == id } }
                when {
                    audience.accountIds.isEmpty() -> {
                        NobodyAvatar(size)
                        if (nobodyLabel) CountText(stringResource(R.string.feed_audience_nobody_label))
                    }

                    known.isEmpty() -> {
                        SymbolCircle(size) { Icon(Icons.Outlined.Group, contentDescription = null, modifier = Modifier.size(size * 0.7f)) }
                        CountText(audience.accountIds.size.toString())
                    }

                    else -> {
                        val shown = known.take(MAX_AVATARS)
                        // the avatars overlap like a stack
                        Row(horizontalArrangement = Arrangement.spacedBy(-(size / 3))) {
                            shown.forEach { account ->
                                UserAvatar(
                                    modifier = Modifier
                                        .size(size)
                                        .border(1.5.dp, MaterialTheme.colorScheme.surface, CircleShape),
                                    name = account.displayName,
                                    color = parsePeerColor(account.color) ?: NEUTRAL_ACCOUNT_COLOR,
                                    avatar = Avatar.of(account.accountId, account.avatar),
                                    textStyle = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                        val more = audience.accountIds.size - shown.size
                        if (more > 0) CountText("+$more")
                    }
                }
            }
        }
    }
}

/** an empty avatar, struck through: nobody */
@Composable
internal fun NobodyAvatar(size: Dp, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Canvas(modifier = Modifier.size(size)) {
        val stroke = 1.5.dp.toPx()
        val radius = this.size.minDimension / 2 - stroke / 2
        drawCircle(color = color, radius = radius, style = Stroke(width = stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx()))))
        // the stroke from corner to corner of the circle
        val d = radius * 0.7071f
        drawLine(color = color, start = center + Offset(-d, d), end = center + Offset(d, -d), strokeWidth = stroke)
    }
}

@Composable
private fun SymbolCircle(size: Dp, content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .size(size)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun CountText(text: String, modifier: Modifier = Modifier) {
    Text(
        modifier = modifier.padding(start = 4.dp),
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** "everyone", "nobody", "Anna, Ben", or for a reader, who gets no names, "2 people" */
@Composable
internal fun feedAudienceText(audience: FeedAudience, accounts: List<FeedAuthorModel>): String = when (audience) {
    FeedAudience.Everyone -> stringResource(R.string.feed_audience_everyone_short)
    is FeedAudience.Only -> {
        val names = audience.accountIds.map { id -> accounts.firstOrNull { it.accountId == id }?.displayName }
        when {
            names.isEmpty() -> stringResource(R.string.feed_audience_nobody_short)
            names.all { it != null } -> names.filterNotNull().joinToString(", ")
            else -> pluralStringResource(R.plurals.feed_audience_only_count, names.size, names.size)
        }
    }
}

@CombinedPreview
@Composable
private fun FeedAudienceIndicatorPreview() {
    val accounts = listOf(
        FeedAuthorModel(accountId = "a1", username = "anna", displayName = "Anna", color = "#7048e8"),
        FeedAuthorModel(accountId = "m1", username = "markus", displayName = "Markus", color = "#e8590c"),
        FeedAuthorModel(accountId = "b1", username = "ben", displayName = "Ben", color = "#1971c2"),
        FeedAuthorModel(accountId = "c1", username = "cleo", displayName = "Cleo", color = "#0c8599"),
    )
    MkDocsEditorTheme {
        Row {
            FeedAudienceIndicator(FeedAudience.Only(listOf("m1", "a1")), accounts)
            FeedAudienceIndicator(FeedAudience.Only(listOf("m1", "a1", "b1", "c1")), accounts, Modifier.padding(start = 16.dp))
            FeedAudienceIndicator(FeedAudience.Only(emptyList()), accounts, Modifier.padding(start = 16.dp))
            FeedAudienceIndicator(FeedAudience.Everyone, accounts, Modifier.padding(start = 16.dp))
        }
    }
}
