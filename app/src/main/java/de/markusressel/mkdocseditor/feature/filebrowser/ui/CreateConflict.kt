package de.markusressel.mkdocseditor.feature.filebrowser.ui

import com.github.kittinunf.fuel.core.FuelError
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocsrestclient.reference.ApiErrorModel

/**
 * What a refused creation of a page or folder means for the user: `409` with `details.reason: exists`, and
 * `details.reserved` when a file on its way to the server holds the path or needs it as its folder
 * (docs/offline-resources.md section 9 of the backend)
 *
 * @return null for another error
 */
internal fun createConflictMessage(error: FuelError): BrowserMessage? {
    if (error.response.statusCode != 409) return null
    val details = ApiErrorModel.parse(error.response.data)?.details ?: return null
    if (details.reason != "exists") return null
    val path = details.path?.takeIf { it.isNotEmpty() }
    return if (details.reserved == true && path != null) BrowserMessage.PathReserved(path) else BrowserMessage.Text(R.string.new_item_name_exists)
}
