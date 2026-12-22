package de.markusressel.mkdocseditor.feature.uploads.ui.compose

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingSource
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNotice
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNoticeKind
import de.markusressel.mkdocseditor.feature.uploads.data.ServerVersion
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.NoticeDetails
import de.markusressel.mkdocseditor.feature.uploads.domain.VersionDetails
import de.markusressel.mkdocseditor.feature.uploads.ui.ShownNotice
import de.markusressel.mkdocseditor.util.compose.CombinedPreview

/** what the user can do about a notice; ignoring it equals [Keep] */
internal enum class NoticeChoice { UseMine, DiscardMine, DeleteAgain, Keep }

/**
 * A new version of a file that did not replace it (docs/offline-resources.md section 12 in the backend): someone had
 * changed the file, so both versions are there, side by side here; or someone had deleted it, so it is back. Under each
 * choice stands what it does to the pages.
 */
@Composable
internal fun ReplaceNoticeCard(shown: ShownNotice, onChoice: (NoticeChoice) -> Unit, onOpenPage: (documentId: String) -> Unit) {
    val notice = shown.notice
    val details = shown.details ?: NoticeDetails()
    val other = notice.other.takeIf { notice.kind == ReplaceNoticeKind.KeptBoth }
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("replace-notice-${notice.id}")) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(if (other != null) R.string.replace_notice_both_title else R.string.replace_notice_back_title, notice.name),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = when {
                    other == null -> stringResource(R.string.replace_notice_back)
                    notice.changedBy != null -> stringResource(R.string.replace_notice_both_by, notice.changedBy)
                    else -> stringResource(R.string.replace_notice_both)
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            val you = details.device?.let { stringResource(R.string.replace_notice_you_device, it) } ?: stringResource(R.string.replace_notice_you)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Version(notice.mine, details.mine, you, onOpenPage, Modifier.weight(1f).testTag("notice-mine"))
                if (other != null) {
                    val who = notice.changedBy ?: stringResource(R.string.replace_notice_someone)
                    Version(other, details.other, who, onOpenPage, Modifier.weight(1f).testTag("notice-other"))
                }
            }
            if (other != null) {
                val pages = details.other.pages?.size
                Choice(
                    R.string.replace_notice_use_mine,
                    if (notice.mineShared) stringResource(R.string.replace_notice_use_mine_shared_hint, other.name, notice.mine.path)
                    else if (pages == null || pages == 0) stringResource(R.string.replace_notice_use_mine_hint, other.name, notice.mine.name)
                    else pluralStringResource(R.plurals.replace_notice_use_mine_hint_pages, pages, pages, other.name, notice.mine.name),
                    "notice-use-mine",
                ) { onChoice(NoticeChoice.UseMine) }
                Choice(
                    R.string.replace_notice_keep_both,
                    stringResource(R.string.replace_notice_keep_both_hint, other.name, notice.mine.name),
                    "notice-keep",
                ) { onChoice(NoticeChoice.Keep) }
                if (!notice.mineShared) {
                    Choice(
                        R.string.replace_notice_discard_mine,
                        stringResource(R.string.replace_notice_discard_mine_hint, notice.mine.name),
                        "notice-discard-mine",
                        destructive = true,
                    ) { onChoice(NoticeChoice.DiscardMine) }
                }
            } else {
                Choice(R.string.uploads_delete_keep, stringResource(R.string.replace_notice_back_keep_hint), "notice-keep") {
                    onChoice(NoticeChoice.Keep)
                }
                Choice(
                    R.string.replace_notice_delete_again,
                    stringResource(R.string.replace_notice_delete_again_hint),
                    "notice-delete-again",
                    destructive = true,
                ) { onChoice(NoticeChoice.DeleteAgain) }
            }
        }
    }
}

@Composable
private fun Version(version: ServerVersion, details: VersionDetails, who: String, onOpenPage: (String) -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Box(modifier = Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
            if (details.picture == null) Icon(Icons.Outlined.InsertDriveFile, contentDescription = null)
            else AsyncImage(model = details.picture, contentDescription = version.name, contentScale = ContentScale.Fit, modifier = Modifier.matchParentSize())
        }
        Text(text = version.name, style = MaterialTheme.typography.labelLarge)
        Text(text = who, style = MaterialTheme.typography.bodySmall)
        val facts = listOfNotNull(
            version.size.takeIf { it >= 0 }?.let { Formatter.formatShortFileSize(context, it) },
            version.modtime.takeIf { it > 0 }
                ?.let { DateUtils.formatDateTime(context, it, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL) },
        )
        if (facts.isNotEmpty()) Text(text = facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        val pages = details.pages ?: return@Column
        if (pages.isEmpty()) {
            Text(text = stringResource(R.string.uploads_used_nowhere), style = MaterialTheme.typography.bodySmall)
        } else {
            Text(text = stringResource(R.string.uploads_used_on), style = MaterialTheme.typography.labelMedium)
            pages.take(MAX_PAGES).forEach { page ->
                CardButton(onClick = { onOpenPage(page.id) }) { Text(page.path.removeSuffix(".md")) }
            }
            val more = pages.size - MAX_PAGES
            if (more > 0) Text(text = pluralStringResource(R.plurals.replace_notice_more_pages, more, more), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Choice(label: Int, hint: String, tag: String, destructive: Boolean = false, onClick: () -> Unit) {
    Column {
        CardButton(onClick = onClick, modifier = Modifier.testTag(tag)) {
            Text(stringResource(label), color = if (destructive) MaterialTheme.colorScheme.error else Color.Unspecified)
        }
        Text(text = hint, style = MaterialTheme.typography.bodySmall)
    }
}

/** a text button whose label lines up with the text of the card, also when it is shorter than the usual button */
@Composable
private fun CardButton(onClick: () -> Unit, modifier: Modifier = Modifier, label: @Composable RowScope.() -> Unit) {
    TextButton(onClick = onClick, modifier = modifier.defaultMinSize(minWidth = 1.dp), contentPadding = PaddingValues(vertical = 8.dp), content = label)
}

/** the names of the first pages; a file on many pages must not fill the screen */
private const val MAX_PAGES = 5

@CombinedPreview
@Composable
private fun ReplaceNoticeCardPreview() {
    val owner = UploadOwner("wiki:443", "anna")
    val mine = ServerVersion("m", "garten/beet-2.jpg", "a", 2_400_000, 1_760_000_000_000)
    MkDocsEditorTheme {
        Column {
            ReplaceNoticeCard(
                ShownNotice(
                    ReplaceNotice(
                        1, owner, ReplaceNoticeKind.KeptBoth, "garten/beet.jpg", mine,
                        other = ServerVersion("o", "garten/beet.jpg", "b", 1_100_000, 1_760_000_500_000), changedBy = "Bob",
                    ),
                    NoticeDetails(VersionDetails(emptyList()), VersionDetails(listOf(LinkingSource("p", "garten/index.md"))), "Pixel 8"),
                ),
                onChoice = {}, onOpenPage = {},
            )
            ReplaceNoticeCard(
                ShownNotice(ReplaceNotice(2, owner, ReplaceNoticeKind.Recreated, "garten/rose.jpg", mine.copy(path = "garten/rose.jpg"))),
                onChoice = {}, onOpenPage = {},
            )
        }
    }
}
