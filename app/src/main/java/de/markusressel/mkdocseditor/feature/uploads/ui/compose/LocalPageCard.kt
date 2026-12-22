package de.markusressel.mkdocseditor.feature.uploads.ui.compose

import android.text.format.DateFormat
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.feature.uploads.data.PageKind
import de.markusressel.mkdocseditor.feature.uploads.data.PageState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.DiscardOutcome
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPageState
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPages
import de.markusressel.mkdocseditor.feature.uploads.domain.localState
import de.markusressel.mkdocseditor.util.compose.CombinedPreview
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import java.util.Date

/** What the user can do with a page or folder the server does not have, or has under another name */
internal enum class LocalPageAction { Open, OpenOther, TryAgain, TryNow, Share, Discard, KeepBoth, NoticeSeen }

/** why the server refused a page or folder of this device, see docs/offline-resources.md section 13 in the backend */
@StringRes
internal fun pageRefusalRes(reason: String?): Int = when (reason) {
    ReservationReason.TOO_LARGE -> R.string.local_page_reason_too_large
    ReservationReason.INVALID_NAME, ReservationReason.BLOCKED -> R.string.upload_reason_invalid_name
    ReservationReason.PARENT_IS_FILE -> R.string.upload_reason_parent_is_file
    ReservationReason.FORBIDDEN -> R.string.local_page_reason_forbidden
    ReservationReason.INVALID, ReservationReason.INVALID_DOCUMENT, ReservationReason.FOREIGN_ACTOR -> R.string.upload_reason_invalid
    LocalPages.REASON_UNREADABLE -> R.string.local_page_reason_unreadable
    else -> R.string.upload_reason_other
}

/** what the user has to know about a refused page that is open, with [pageRefusalRes] */
internal fun refusedPageText(resources: Resources, reason: String?): String = resources.getString(pageRefusalRes(reason)).let {
    // the server did not refuse this one
    if (reason == LocalPages.REASON_UNREADABLE) it else resources.getString(R.string.local_page_refused_banner, it)
}

/** what the user has to know after [DiscardOutcome], null when it simply worked */
@StringRes
internal fun DiscardOutcome.messageRes(): Int? = when (this) {
    DiscardOutcome.Discarded -> null
    DiscardOutcome.NeedsConnection -> R.string.local_page_discard_needs_connection
    is DiscardOutcome.OnServer -> R.string.local_page_discard_on_server
}

/** a page or folder only this device has, or a new page the server gave another name */
@Composable
internal fun LocalPageCard(page: StagedPage, now: Long, onAction: (LocalPageAction) -> Unit) {
    val state = page.localState()
    val needsUser = state == LocalPageState.Refused || state == LocalPageState.Deleted
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag("local-page-${page.id}"),
        colors = if (needsUser) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        else CardDefaults.cardColors(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = page.shownName, style = MaterialTheme.typography.titleMedium)
            Text(
                text = listOf(
                    page.currentPath.substringBeforeLast('/', "").ifEmpty { "/" },
                    stringResource(if (page.isPage) R.string.local_page_kind_page else R.string.local_page_kind_folder),
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(text = localPageText(page, state, now), style = MaterialTheme.typography.bodyMedium)
            FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                actionsOf(page, state, now).forEach { action ->
                    TextButton(
                        modifier = Modifier.testTag("local-page-$action-${page.id}"),
                        onClick = { onAction(action) },
                    ) { Text(actionText(action, page, state)) }
                }
            }
        }
    }
}

private fun actionsOf(page: StagedPage, state: LocalPageState?, now: Long): List<LocalPageAction> = if (state == null) {
    if (page.renamedNotice) listOf(LocalPageAction.Open, LocalPageAction.OpenOther, LocalPageAction.KeepBoth)
    else listOf(LocalPageAction.Open, LocalPageAction.NoticeSeen)
} else {
    listOfNotNull(
        LocalPageAction.Open.takeIf { page.isPage },
        LocalPageAction.Share.takeIf { page.isPage && state != LocalPageState.Waiting },
        LocalPageAction.Discard,
        LocalPageAction.TryAgain.takeIf { state != LocalPageState.Waiting },
        LocalPageAction.NoticeSeen.takeIf { page.earlierTextNotice },
        LocalPageAction.TryNow.takeIf { state == LocalPageState.Waiting && page.retryAt > now },
    )
}

@Composable
private fun actionText(action: LocalPageAction, page: StagedPage, state: LocalPageState?): String = stringResource(
    when (action) {
        LocalPageAction.Open -> if (state == null && page.renamedNotice) R.string.local_page_open_mine else R.string.local_page_open
        LocalPageAction.OpenOther -> R.string.local_page_open_other
        LocalPageAction.TryAgain -> if (state == LocalPageState.Deleted) R.string.local_page_create_again else R.string.upload_retry
        LocalPageAction.TryNow -> R.string.uploads_try_now
        LocalPageAction.Share -> R.string.local_page_share
        LocalPageAction.Discard -> R.string.upload_discard
        LocalPageAction.KeepBoth -> R.string.local_page_keep_both
        LocalPageAction.NoticeSeen -> android.R.string.ok
    }
)

@Composable
private fun localPageText(page: StagedPage, state: LocalPageState?, now: Long): String {
    val context = LocalContext.current
    val earlierText = if (page.earlierTextNotice) stringResource(R.string.local_page_earlier_text) else null
    val stands = when (state) {
        null ->
            if (page.renamedNotice) stringResource(R.string.local_page_renamed, page.path.substringAfterLast('/').removeSuffix(".md"), page.name)
            else null
        LocalPageState.Refused -> stringResource(pageRefusalRes(page.reason))
        LocalPageState.Deleted -> stringResource(R.string.local_page_deleted)
        LocalPageState.Waiting ->
            if (page.retryAt > now) stringResource(R.string.uploads_state_error, DateFormat.getTimeFormat(context).format(Date(page.retryAt)))
            else stringResource(R.string.uploads_state_staged)
    }
    return listOfNotNull(stands, earlierText).joinToString("\n")
}

/** @param contents how many pages and folders go with a folder */
@Composable
internal fun DiscardLocalPageDialog(name: String, isPage: Boolean, contents: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.upload_discard_title, name)) },
        text = {
            Text(
                when {
                    isPage -> stringResource(R.string.local_page_discard_message)
                    contents == 0 -> stringResource(R.string.local_folder_discard_message)
                    else -> pluralStringResource(R.plurals.local_folder_discard_message_contents, contents, contents)
                }
            )
        },
        confirmButton = {
            TextButton(modifier = Modifier.testTag("local-page-discard-confirm"), onClick = onConfirm) {
                Text(stringResource(R.string.upload_discard), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}

@CombinedPreview
@Composable
private fun LocalPageCardPreview() {
    val owner = UploadOwner("wiki:443", "anna")
    MkDocsEditorTheme {
        Column {
            LocalPageCard(StagedPage("a", owner, PageKind.Page, "garten/beet.md"), now = 0) {}
            LocalPageCard(
                StagedPage("b", owner, PageKind.Page, "garten/rose.md", PageState.Rejected, reason = ReservationReason.TOO_LARGE), now = 0,
            ) {}
        }
    }
}
