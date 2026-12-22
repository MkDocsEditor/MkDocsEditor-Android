package de.markusressel.mkdocseditor.data.persistence.entity

import io.objectbox.annotation.Backlink
import io.objectbox.annotation.ConflictStrategy
import io.objectbox.annotation.Entity
import io.objectbox.annotation.Id
import io.objectbox.annotation.Unique
import io.objectbox.relation.ToMany
import io.objectbox.relation.ToOne

/**
 * Created by Markus on 05.06.2018.
 */
@Entity
class SectionEntity(
    @Id var entityId: Long = 0,
    @Unique(onConflict = ConflictStrategy.REPLACE) val id: String = "",
    var name: String = "",
    /** not from the tree of the server but from a [StagedPageEntity]: replaced whenever one changes */
    val local: Boolean = false,
) {

    lateinit var parentSection: ToOne<SectionEntity?>

    lateinit var subsections: ToMany<SectionEntity>

    @Backlink
    lateinit var documents: ToMany<DocumentEntity>

    @Backlink
    lateinit var resources: ToMany<ResourceEntity>

}
