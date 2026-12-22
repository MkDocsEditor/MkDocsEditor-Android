package de.markusressel.mkdocseditor.feature.uploads.ui.compose

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import kotlinx.coroutines.delay
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.hilt.getViewModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import de.markusressel.mkdocseditor.feature.editor.ui.compose.CodeEditorScreen
import de.markusressel.mkdocseditor.feature.uploads.ui.UploadsViewModel

/** the own files that are not on the server yet, opened from the file browser and the editor */
internal object UploadsScreen : Screen {

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val viewModel = getViewModel<UploadsViewModel>()
        val uploads by viewModel.uploads.collectAsState()
        val otherAccounts by viewModel.otherAccounts.collectAsState()
        val deletes by viewModel.deletes.collectAsState()
        val notices by viewModel.notices.collectAsState()
        val pages by viewModel.pages.collectAsState()
        // "Next try at" and "Try now" go away once the time has passed
        val now by produceState(System.currentTimeMillis()) {
            while (true) {
                delay(CLOCK_TICK_MS)
                value = System.currentTimeMillis()
            }
        }

        LaunchedEffect(viewModel) {
            viewModel.messages.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
        }

        LaunchedEffect(viewModel) {
            viewModel.pagesToOpen.collect { navigator.push(CodeEditorScreen(documentId = it)) }
        }

        // the file the system's save dialog is open for; it survives the activity being recreated meanwhile
        var saving by rememberSaveable { mutableStateOf<String?>(null) }
        val saveLauncher = rememberLauncherForActivityResult(CreateDocumentOfType) { target ->
            val id = saving
            saving = null
            if (id != null && target != null) viewModel.saveElsewhere(id, target)
        }

        UploadsScreenContent(
            uploads = uploads,
            otherAccounts = otherAccounts,
            onDiscardOtherAccount = viewModel::discardOtherAccount,
            onBack = { navigator.pop() },
            onRetry = viewModel::retry,
            onTryNow = viewModel::tryNow,
            onDiscard = viewModel::discard,
            onSaveElsewhere = { upload ->
                saving = upload.reservationId
                saveLauncher.launch(upload.name to upload.mimeType)
            },
            onOpenPage = { documentId -> navigator.push(CodeEditorScreen(documentId = documentId)) },
            now = now,
            deletes = deletes,
            onDeleteAnyway = viewModel::deleteAnyway,
            onKeep = viewModel::keep,
            notices = notices,
            pages = pages,
            onPageAction = viewModel::onPageAction,
            onNoticeChoice = { notice, choice ->
                when (choice) {
                    NoticeChoice.UseMine -> viewModel.useMine(notice)
                    NoticeChoice.DiscardMine -> viewModel.discardMine(notice)
                    NoticeChoice.DeleteAgain -> viewModel.deleteAgain(notice)
                    NoticeChoice.Keep -> viewModel.dismissNotice(notice)
                }
            },
        )
    }
}

private const val CLOCK_TICK_MS = 15_000L

/** the system's save dialog for a file name and its MIME type, which the stock contract fixes in advance */
private object CreateDocumentOfType : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.second)
            .putExtra(Intent.EXTRA_TITLE, input.first)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        intent?.data.takeIf { resultCode == Activity.RESULT_OK }
}
