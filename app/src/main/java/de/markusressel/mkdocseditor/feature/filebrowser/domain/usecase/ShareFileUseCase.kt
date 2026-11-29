package de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import de.markusressel.mkdocseditor.extensions.common.getMimeType
import de.markusressel.mkdocseditor.extensions.common.startsWithAny
import java.nio.file.Path
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ShareFileUseCase @Inject constructor(
    private val context: Context,
    private val launchOpenInIntentUseCase: LaunchOpenInIntentUseCase,
    private val launchSendFileIntentUseCase: LaunchSendFileIntentUseCase,
) {
    suspend operator fun invoke(filePath: Path) {
        val (contentUri, mimeType) = contentOf(filePath)
        if (mimeType.startsWithAny("image/", "video/", "audio/")) {
            launchOpenInIntentUseCase(contentUri, mimeType)
        } else {
            launchSendFileIntentUseCase(contentUri, mimeType)
        }
    }

    /** opens the file in another app; throws [android.content.ActivityNotFoundException] when none takes it */
    fun openWith(filePath: Path) {
        val (contentUri, mimeType) = contentOf(filePath)
        launchOpenInIntentUseCase(contentUri, mimeType)
    }

    /** sends the file to another app or a person */
    fun send(filePath: Path) {
        val (contentUri, mimeType) = contentOf(filePath)
        launchSendFileIntentUseCase(contentUri, mimeType)
    }

    private fun contentOf(filePath: Path): Pair<Uri, String> {
        val contentUri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            filePath.toFile()
        )
        return contentUri to contentUri.getMimeType(context)
    }
}
