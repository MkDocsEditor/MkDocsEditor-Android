package de.markusressel.mkdocseditor.service

import de.markusressel.mkdocseditor.feature.editor.domain.OpenDocuments
import de.markusressel.mkdocseditor.feature.editor.domain.TooLargeCopies
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The documents the background upload is responsible for: open ones sync on their own, and the server does not take
 * the changes of [TooLargeCopies]
 */
@Singleton
internal class PendingUploads @Inject constructor(
    private val store: LocalDocumentStore,
    private val openDocuments: OpenDocuments,
    private val tooLargeCopies: TooLargeCopies,
) {
    val flow: Flow<Set<String>> = combine(
        store.unsyncedIds,
        openDocuments.idsFlow,
        tooLargeCopies.ids,
    ) { unsynced, open, tooLarge ->
        unsynced - open - tooLarge
    }.distinctUntilChanged()

    fun current(): Set<String> = store.unsyncedIds.value - openDocuments.ids - tooLargeCopies.ids.value
}
