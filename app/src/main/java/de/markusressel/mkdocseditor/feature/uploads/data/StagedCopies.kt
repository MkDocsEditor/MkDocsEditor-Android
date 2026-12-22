package de.markusressel.mkdocseditor.feature.uploads.data

import android.content.Context
import com.github.ajalt.timberkt.Timber
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Path
import javax.inject.Inject

/**
 * Copies of staged files for other apps: the staged bytes are named by their hash and go once the server has them, an
 * app needs the name of the file. Only the last one is kept.
 */
internal class StagedCopies(private val directory: File) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(File(context.cacheDir, "staged"))

    suspend fun of(staged: PendingFile): Path = withContext(Dispatchers.IO) {
        val bytes = staged.file?.takeIf { it.isFile } ?: throw FileNotFoundException("No bytes of ${staged.reservationId}")
        if (directory.exists() && !directory.deleteRecursively()) Timber.w { "Could not delete the last copy of a staged file" }
        bytes.copyTo(File(File(directory, staged.reservationId), staged.name), overwrite = true).toPath()
    }
}
