package de.markusressel.mkdocseditor.feature.uploads.ui.compose

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import de.markusressel.mkdocseditor.feature.uploads.domain.OtherAccountFiles
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.common.ui.compose.TabContentScaffold
import de.markusressel.mkdocseditor.feature.common.ui.compose.topbar.MkDocsEditorTopAppBar
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.ui.ShownNotice
import de.markusressel.mkdocseditor.feature.uploads.ui.rejectionText
import de.markusressel.mkdocseditor.util.compose.CombinedPreview
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import java.util.Date

/**
 * The own files that are not on the server yet: first those that need a decision, then those on their way. Nothing
 * here deletes a file without asking, and a file can always be saved elsewhere first.
 *
 * @param uploads null while not known yet
 * @param otherAccounts files other accounts staged here: this account sees only how many, and may discard them only
 * behind a warning (section 16 of docs/offline-resources.md in the backend)
 * @param deletes the files deleted without a connection, see [QueuedDeleteCard]
 * @param notices what replaces did instead of replacing the file, see [ReplaceNoticeCard]
 */
@Composable
internal fun UploadsScreenContent(
    uploads: List<StagedUpload>?,
    onBack: () -> Unit,
    onRetry: (reservationId: String) -> Unit,
    onTryNow: (reservationId: String) -> Unit,
    onDiscard: (reservationId: String) -> Unit,
    onSaveElsewhere: (StagedUpload) -> Unit,
    onOpenPage: (documentId: String) -> Unit,
    now: Long = System.currentTimeMillis(),
    otherAccounts: List<OtherAccountFiles> = emptyList(),
    onDiscardOtherAccount: (OtherAccountFiles) -> Unit = {},
    deletes: List<QueuedDelete> = emptyList(),
    onDeleteAnyway: (QueuedDelete) -> Unit = {},
    onKeep: (QueuedDelete) -> Unit = {},
    notices: List<ShownNotice> = emptyList(),
    onNoticeChoice: (ShownNotice, NoticeChoice) -> Unit = { _, _ -> },
    pages: List<StagedPage> = emptyList(),
    onPageAction: (StagedPage, LocalPageAction) -> Unit = { _, _ -> },
) {
    var confirmDiscardPage by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDiscard by rememberSaveable { mutableStateOf<String?>(null) }
    // the files shown when the user asked: those are the ones the warning is about
    var discardingAccount by remember { mutableStateOf<OtherAccountFiles?>(null) }
    TabContentScaffold(
        topBar = { MkDocsEditorTopAppBar(title = stringResource(R.string.uploads_title), canGoBack = true, onBackClicked = onBack) },
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
        ) {
            when {
                uploads == null -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                uploads.isEmpty() && otherAccounts.isEmpty() && deletes.isEmpty() && notices.isEmpty() && pages.isEmpty() -> Text(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    text = stringResource(R.string.uploads_empty),
                    style = MaterialTheme.typography.bodyLarge,
                )
                else -> {
                    val (failed, waiting) = uploads.partition { it.needsUser }
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(otherAccounts, key = { "account-${it.account}" }) { other ->
                            OtherAccountCard(other) { discardingAccount = other }
                        }
                        if (pages.isNotEmpty()) {
                            item(key = "pages-headline") { Headline(R.string.uploads_pages_headline) }
                            items(pages, key = { "page-${it.id}" }) { page ->
                                LocalPageCard(page, now) { action ->
                                    if (action == LocalPageAction.Discard) confirmDiscardPage = page.id else onPageAction(page, action)
                                }
                            }
                        }
                        if (notices.isNotEmpty()) {
                            item(key = "notices-headline") { Headline(R.string.uploads_notices_headline) }
                            items(notices, key = { "notice-${it.notice.id}" }) { notice ->
                                ReplaceNoticeCard(notice, onChoice = { onNoticeChoice(notice, it) }, onOpenPage = onOpenPage)
                            }
                        }
                        if (deletes.isNotEmpty()) {
                            item(key = "deletes-headline") { Headline(R.string.uploads_deletes_headline) }
                            items(deletes, key = { "delete-${it.id}" }) { delete ->
                                QueuedDeleteCard(delete, now, onDeleteAnyway, onKeep, onOpenPage)
                            }
                        }
                        if (failed.isNotEmpty()) {
                            item(key = "failed-headline") { Headline(R.string.uploads_failed_headline) }
                            items(failed, key = { it.reservationId }) { upload ->
                                UploadCard(upload, now, onRetry, onTryNow, { confirmDiscard = it }, onSaveElsewhere, onOpenPage)
                            }
                        }
                        if (waiting.isNotEmpty()) {
                            item(key = "waiting-headline") { Headline(R.string.uploads_waiting_headline) }
                            items(waiting, key = { it.reservationId }) { upload ->
                                UploadCard(upload, now, onRetry, onTryNow, { confirmDiscard = it }, onSaveElsewhere, onOpenPage)
                            }
                        }
                    }
                }
            }
        }
    }
    pages.firstOrNull { it.id == confirmDiscardPage }?.let { page ->
        DiscardLocalPageDialog(
            name = page.shownName,
            isPage = page.isPage,
            contents = pages.count { it.id != page.id && it.path.startsWith(page.path + "/") },
            onConfirm = {
                confirmDiscardPage = null
                onPageAction(page, LocalPageAction.Discard)
            },
            onDismiss = { confirmDiscardPage = null },
        )
    }
    discardingAccount?.let { shown ->
        AlertDialog(
            onDismissRequest = { discardingAccount = null },
            title = { Text(stringResource(R.string.uploads_other_account_discard_title, shown.account)) },
            text = {
                Text(pluralStringResource(R.plurals.uploads_other_account_discard_message, shown.count, shown.count, shown.account))
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("uploads-other-account-discard-confirm"),
                    onClick = {
                        discardingAccount = null
                        onDiscardOtherAccount(shown)
                    },
                ) { Text(stringResource(R.string.uploads_other_account_discard_confirm), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { discardingAccount = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
    val discarding = confirmDiscard?.let { id -> uploads?.firstOrNull { it.reservationId == id } }
    if (discarding != null) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = null },
            title = {
                Text(
                    if (discarding.needsUser) stringResource(R.string.upload_discard_title, discarding.name)
                    else stringResource(R.string.uploads_cancel_title, discarding.name)
                )
            },
            text = {
                Text(stringResource(if (discarding.replace == null) R.string.upload_discard_message else R.string.replace_discard_message))
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("uploads-discard-confirm"),
                    onClick = {
                        confirmDiscard = null
                        onDiscard(discarding.reservationId)
                    },
                ) { Text(stringResource(if (discarding.needsUser) R.string.upload_discard else R.string.uploads_cancel)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun Headline(text: Int) {
    Text(
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        text = stringResource(text),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

/** "2 files of another account (anna) are waiting", with a way to give them up */
@Composable
private fun OtherAccountCard(other: OtherAccountFiles, onDiscard: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag("uploads-other-account-${other.account}"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = pluralStringResource(R.plurals.uploads_other_account, other.count, other.count, other.account),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = when (other.waiting) {
                    other.count -> stringResource(R.string.uploads_other_account_hint, other.account)
                    0 -> stringResource(R.string.uploads_other_account_refused, other.account)
                    else -> pluralStringResource(R.plurals.uploads_other_account_some_waiting, other.waiting, other.waiting, other.account)
                },
                style = MaterialTheme.typography.bodySmall,
            )
            FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDiscard) { Text(stringResource(R.string.upload_discard)) }
            }
        }
    }
}

@Composable
private fun UploadCard(
    upload: StagedUpload,
    now: Long,
    onRetry: (String) -> Unit,
    onTryNow: (String) -> Unit,
    onDiscard: (String) -> Unit,
    onSaveElsewhere: (StagedUpload) -> Unit,
    onOpenPage: (String) -> Unit,
) {
    val context = LocalContext.current
    val shownPath = upload.finalPath ?: upload.path
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag("upload-${upload.reservationId}"),
        colors = if (upload.needsUser) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        else CardDefaults.cardColors(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = if (upload.replace == null) upload.name
                else stringResource(R.string.replace_upload_title, upload.path.substringAfterLast('/')),
                style = MaterialTheme.typography.titleMedium,
            )
            val folder = shownPath.substringBeforeLast('/', "")
            Text(
                text = listOf(folder.ifEmpty { "/" }, Formatter.formatShortFileSize(context, upload.size)).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(text = stateText(upload, now), style = MaterialTheme.typography.bodyMedium)
            if (upload.state == StagedState.Registered && upload.received > 0 && upload.size > 0) {
                LinearProgressIndicator(
                    progress = { (upload.received.toFloat() / upload.size).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            landingText(upload)?.let { Text(text = it, style = MaterialTheme.typography.bodySmall) }
            val linkedFrom = (upload.documents + upload.addedLinks).distinctBy { it.id }
            if (upload.replace != null) {
                // the pages that link to the file are the server's to know
            } else if (linkedFrom.isEmpty()) {
                Text(text = stringResource(R.string.uploads_used_nowhere), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(text = stringResource(R.string.uploads_used_on), style = MaterialTheme.typography.labelMedium)
                FlowRow {
                    linkedFrom.forEach { page ->
                        TextButton(onClick = { onOpenPage(page.id) }) {
                            Text(stringResource(R.string.uploads_open_page, page.path.removeSuffix(".md")))
                        }
                    }
                }
            }
            FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { onSaveElsewhere(upload) }) { Text(stringResource(R.string.uploads_save_elsewhere)) }
                TextButton(
                    modifier = Modifier.testTag("upload-discard-${upload.reservationId}"),
                    onClick = { onDiscard(upload.reservationId) },
                ) { Text(stringResource(if (upload.needsUser) R.string.upload_discard else R.string.uploads_cancel)) }
                when {
                    upload.needsUser -> TextButton(onClick = { onRetry(upload.reservationId) }) {
                        Text(stringResource(R.string.upload_retry))
                    }
                    // a file the server put off for now registers anew, like a rejected one
                    upload.retriesLater -> TextButton(onClick = { onRetry(upload.reservationId) }) {
                        Text(stringResource(R.string.uploads_try_now))
                    }
                    upload.retryAt > now -> TextButton(onClick = { onTryNow(upload.reservationId) }) {
                        Text(stringResource(R.string.uploads_try_now))
                    }
                }
            }
        }
    }
}

/** where the server puts the file, when that is not simply where the user put it */
@Composable
private fun landingText(upload: StagedUpload): String? {
    val moved = upload.finalPath?.takeIf { it != upload.path }
    return when {
        upload.keptBoth != null -> stringResource(R.string.replace_keeps_both, upload.name)
        upload.recreated -> stringResource(R.string.replace_recreates)
        moved == null -> null
        upload.replace != null -> stringResource(R.string.replace_moved, moved)
        else -> stringResource(R.string.uploads_renamed, moved)
    }
}

/** where the file stands, as one sentence */
@Composable
private fun stateText(upload: StagedUpload, now: Long): String {
    val context = LocalContext.current
    return when {
        upload.needsUser -> rejectionText(LocalResources.current, upload)
        upload.retriesLater -> stringResource(R.string.uploads_state_busy)
        upload.retryAt > now ->
            stringResource(R.string.uploads_state_error, DateFormat.getTimeFormat(context).format(Date(upload.retryAt)))
        upload.state == StagedState.Registered && upload.received > 0 && upload.size > 0 ->
            stringResource(R.string.uploads_state_sending, (upload.received * 100 / upload.size).toInt())
        upload.state == StagedState.Registered -> stringResource(R.string.uploads_state_registered)
        else -> stringResource(R.string.uploads_state_staged)
    }
}

@CombinedPreview
@Composable
private fun UploadsScreenContentPreview() {
    val owner = UploadOwner("wiki:443", "anna")
    val page = LinkingPage(id = "garten", actorId = "a", path = "garten/index.md", destination = "beet.jpg")
    fun upload(id: String, state: StagedState, reason: String? = null, received: Long = 0, finalPath: String? = null) = StagedUpload(
        reservationId = id, owner = owner, path = "garten/$id.jpg", sha256 = "", size = 2_400_000, mimeType = "image/jpeg",
        documents = listOf(page), state = state, reason = reason, received = received, finalPath = finalPath,
    )
    MkDocsEditorTheme {
        UploadsScreenContent(
            uploads = listOf(
                upload("beet", StagedState.Rejected, ReservationReason.TOO_LARGE),
                upload("rose", StagedState.Registered, received = 1_200_000, finalPath = "garten/rose-1.jpg"),
                upload("tulpe", StagedState.Staged),
            ),
            onBack = {},
            onRetry = {},
            onTryNow = {},
            onDiscard = {},
            onSaveElsewhere = {},
            onOpenPage = {},
            otherAccounts = listOf(OtherAccountFiles(1, "wiki:443", "ben", count = 2, waiting = 2)),
        )
    }
}
