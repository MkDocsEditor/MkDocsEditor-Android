package de.markusressel.mkdocseditor.feature.resource.domain

import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.reference.ItemType
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Where a file is now that is no longer at its id: ids come from paths, so a move gives a file a new one
 */
@Singleton
internal class FindMovedResourceUseCase @Inject constructor(
    private val restClient: IMkDocsRestClient,
) {
    /** @return the new id, null when the file is gone or the server can't say */
    suspend operator fun invoke(oldId: String): String? = restClient.getMoved(listOf(oldId)).fold(
        success = { answer -> answer.moved.firstOrNull { it.oldId == oldId && it.item.type == ItemType.RESOURCE }?.item?.id },
        failure = { null },
    )
}
