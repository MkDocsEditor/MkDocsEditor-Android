package de.markusressel.mkdocseditor.feature.editor.domain

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import de.markusressel.mkdocseditor.feature.editor.ui.compose.picker.PhotoUriFactory
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * Where [de.markusressel.mkdocseditor.feature.uploads.domain.StageFilesUseCase] gets its files from
 */
internal interface UploadSource {
    /** the name of a file chosen for an upload */
    fun name(uri: Uri): String

    /** the content of a file chosen for an upload */
    fun open(uri: Uri): InputStream

    /** the type the app that has the file says it is, null if it says none */
    fun mimeType(uri: Uri): String?

    /** the size the app that has the file says it has, null if it says none */
    fun size(uri: Uri): Long? = null

    /** the file is in the staging directory now, the chosen file is not needed for the upload anymore */
    fun onStaged(uri: Uri)
}

/**
 * The files of the device for uploads: chosen files, and photos taken for an upload
 */
internal class EditorFiles @Inject constructor(
    private val context: Context,
    private val contentResolver: ContentResolver,
) : UploadSource {

    /** content URIs for photos taken from the image picker */
    val photoUriFactory = PhotoUriFactory {
        val directory = File(context.cacheDir, "camera").apply { mkdirs() }
        val name = "photo-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ENGLISH).format(Date()) + ".jpg"
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(directory, name))
    }

    override fun name(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"

    override fun open(uri: Uri): InputStream = requireNotNull(contentResolver.openInputStream(uri)) { "Could not read $uri" }

    override fun mimeType(uri: Uri): String? = contentResolver.getType(uri)

    override fun size(uri: Uri): Long? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
        }
    } catch (e: Exception) {
        // only a check ahead: the copy finds the real size
        timber.log.Timber.w(e, "Could not read the size of %s", uri)
        null
    }

    /** photos taken for an upload are not needed once they are staged */
    override fun onStaged(uri: Uri) {
        if (uri.authority != "${context.packageName}.fileprovider") return
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: return
        File(File(context.cacheDir, "camera"), name).takeIf { it.isFile }?.delete()
    }
}
