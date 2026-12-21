package de.markusressel.mkdocseditor.feature.uploads.ui.compose

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WaitingForSync
import de.markusressel.mkdocseditor.util.compose.CombinedPreview
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme

/**
 * Says what syncs at the next sign-in before signing out. It only informs: signing out deletes nothing, so there is
 * no choice to make but whether to sign out now.
 */
@Composable
internal fun SignOutDialog(
    waiting: WaitingForSync,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sign_out_waiting_title)) },
        text = { Text(waitingForSyncText(waiting)) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.auth_sign_out)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** "3 pages and 2 files will sync at your next sign-in." */
@Composable
internal fun waitingForSyncText(waiting: WaitingForSync): String {
    val pages = pluralStringResource(R.plurals.sign_out_waiting_pages, waiting.pages, waiting.pages)
    val files = pluralStringResource(R.plurals.sign_out_waiting_files, waiting.files, waiting.files)
    return when {
        waiting.pages > 0 && waiting.files > 0 -> stringResource(R.string.sign_out_waiting_both, pages, files)
        waiting.files > 0 -> stringResource(R.string.sign_out_waiting_one, files)
        else -> stringResource(R.string.sign_out_waiting_one, pages)
    }
}

@CombinedPreview
@Composable
private fun SignOutDialogPreview() {
    MkDocsEditorTheme {
        SignOutDialog(WaitingForSync(pages = 3, files = 2), onConfirm = {}, onDismiss = {})
    }
}
