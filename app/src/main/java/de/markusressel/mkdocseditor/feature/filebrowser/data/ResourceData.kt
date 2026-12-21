package de.markusressel.mkdocseditor.feature.filebrowser.data

import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import java.util.Date

data class ResourceData(
    val entityId: Long,
    val id: String,
    val name: String,
    val filesize: Long,
    val modtime: Date,
    val isOfflineAvailable: Boolean,
    /** changes with the 3D model of the file, see `ResourceModel.modelRevision` */
    val modelRevision: String? = null,
    /** whether the server has a thumbnail of it, null when not known (stored before the app kept it) */
    val thumbnail: Boolean? = null,
    /**
     * set for a file the server does not have yet ([WikiTree.withPending]): its id is not one of the server, so it can
     * be linked and shown, but not opened, downloaded, moved or deleted
     */
    val pending: PendingFile? = null,
)