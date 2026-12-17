package de.markusressel.mkdocseditor.feature.filebrowser.data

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
)