package de.markusressel.mkdocseditor.feature.dashboard.domain

import de.markusressel.mkdocseditor.feature.filebrowser.data.DocumentData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.loadOrNull
import de.markusressel.mkdocsrestclient.sync.automerge.textOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** the name of the home page of a MkDocs wiki, without `.md` */
private const val HOME_PAGE_NAME = "index"

/** @return the home page of the wiki: `index.md` in the top folder */
internal fun WikiTree.homePage(): DocumentData? = root.documents.firstOrNull { it.name == HOME_PAGE_NAME }

/**
 * The text of the home page, first as stored and then from the server
 */
internal class LoadHomePageUseCase @Inject constructor(
    private val localDocumentStore: LocalDocumentStore,
    private val wikis: BoundWikis,
) {
    /** @return the text on this device: the copy of the editor, which may hold unsynced edits, or the offline cache */
    suspend fun stored(page: DocumentData): String? = withContext(Dispatchers.IO) {
        localDocumentStore.textOrNull(page.id) ?: page.content?.text
    }

    /**
     * @return the text on the server, which is stored for offline use. Null if the server can't be reached, or if the
     * copy of the editor holds edits the server doesn't have yet: those would disappear from the page.
     */
    suspend fun fresh(page: DocumentData): String? = withContext(Dispatchers.IO) {
        // every wiki has an index.md with the same id: its text is only stored in the wiki that was asked for it
        val wiki = wikis.current() ?: return@withContext null
        // a copy that can't be read may hold some too
        if (wiki.documents.contains(page.id) && wiki.documents.loadOrNull(page.id)?.hasUnsyncedChanges != false) return@withContext null
        wiki.client.getDocumentContent(page.id).fold(success = { it }, failure = { null })
            // edited while the request ran
            ?.takeIf { wiki.localPages.storeServerText(page.id, it) }
            // the screen shows the other wiki by now
            ?.takeIf { wiki.isSelected() }
    }
}
