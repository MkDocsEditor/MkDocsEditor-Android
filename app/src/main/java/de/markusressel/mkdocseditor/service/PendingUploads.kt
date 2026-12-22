package de.markusressel.mkdocseditor.service

import de.markusressel.mkdocseditor.feature.editor.domain.OpenDocuments
import de.markusressel.mkdocseditor.feature.editor.domain.TooLargeCopies
import de.markusressel.mkdocseditor.feature.editor.domain.idsIn
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The documents the background upload is responsible for: open ones sync on their own, and the server does not take
 * the changes of [TooLargeCopies]. The text of a page the server does not know goes with its registration.
 */
@Singleton
internal class PendingUploads @Inject constructor(
    private val store: LocalDocumentStore,
    private val openDocuments: OpenDocuments,
    private val tooLargeCopies: TooLargeCopies,
) {
    /** those of the selected server and account */
    val flow: Flow<Set<String>> = combine(
        store.unsyncedIds,
        openDocuments.copiesFlow,
        tooLargeCopies.copies,
        store.unregisteredIds,
    ) { unsynced, open, tooLarge, unregistered ->
        val selected = store.pinned()
        unsynced - unregistered - open.idsIn(selected) - tooLarge.idsIn(selected)
    }.distinctUntilChanged()

    /** those of the selected server and account, as far as [LocalDocumentStore.scanUnsynced] found them */
    fun current(): Set<String> = of(store.pinned())

    /** @param copies the local copies of one server and account */
    fun of(copies: LocalDocumentStore): Set<String> =
        copies.unsyncedIds.value - copies.unregisteredIds.value - openDocuments.copies.idsIn(copies) - tooLargeCopies.copies.value.idsIn(copies)
}
