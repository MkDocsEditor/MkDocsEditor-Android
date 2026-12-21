package de.markusressel.mkdocsrestclient.resource

import com.squareup.moshi.JsonClass
import java.util.*

/**
 * Created by Markus on 03.06.2018.
 */
@JsonClass(generateAdapter = true)
data class ResourceModel(
    val type: String,
    val id: String,
    val name: String,
    val filesize: Long,
    val modtime: Date,
    /** path relative to the docs folder (backends with references) */
    val path: String? = null,
    /** from the file extension (backends with references) */
    val mimeType: String? = null,
    /** `image`, `video`, `audio`, `pdf`, `text`, `archive` or `other` (backends with references) */
    val kind: String? = null,
    /**
     * Changes whenever the 3D model of the file changes, also when a file that an OpenSCAD file includes changes;
     * only compared, never read. Only on models, from servers with model previews.
     */
    val modelRevision: String? = null,
    /** whether `GET /resource/{id}/thumbnail/` works for the file; null from servers that don't say */
    val thumbnail: Boolean? = null,
)