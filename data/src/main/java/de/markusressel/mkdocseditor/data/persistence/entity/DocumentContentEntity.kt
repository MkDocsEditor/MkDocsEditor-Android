package de.markusressel.mkdocseditor.data.persistence.entity

import io.objectbox.annotation.ConflictStrategy
import io.objectbox.annotation.Entity
import io.objectbox.annotation.Id
import io.objectbox.annotation.Unique
import io.objectbox.relation.ToOne

/**
 * Created by Markus on 05.01.2019.
 */
@Entity
data class DocumentContentEntity(
    @Id var entityId: Long = 0,
    var date: Long = 0,
    @Unique(onConflict = ConflictStrategy.REPLACE) val documentId: String = "",
    var text: String = "",
    /**
     * the modtime of the document (ms) in the tree when [text] was fetched from the server, 0 when unknown or when the
     * text came from elsewhere: a print takes the text without asking the server while the tree's modtime is the same
     */
    var modtime: Long = 0,
    var selection: Int = 0,
    var zoomLevel: Float = 1F,
    var panX: Float = 0F,
    var panY: Float = 0F,
    /**
     * Where the page was before the server moved it, one path per line. Links this device wrote there lead to the right
     * place only from there, until the server has rewritten them. Null for none.
     */
    var formerPaths: String? = null,
) {

    lateinit var documentEntity: ToOne<DocumentEntity>

}