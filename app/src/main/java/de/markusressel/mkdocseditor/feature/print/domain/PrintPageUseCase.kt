package de.markusressel.mkdocseditor.feature.print.domain

import android.content.Context
import androidx.annotation.StringRes
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.editor.domain.EditorResources
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewFileCache
import de.markusressel.mkdocseditor.feature.filebrowser.data.DataRepository
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.data.withPending
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.LoadWikiTreeUseCase
import de.markusressel.mkdocseditor.feature.model.data.ModelCache
import de.markusressel.mkdocseditor.feature.model.domain.ModelStills
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.toPendingFile
import de.markusressel.mkdocseditor.feature.uploads.ui.pendingLabel
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Gets a page ready for the print template (`docs/pdf.md` of the backend, section 5), from the editor and from the
 * file browser. It works offline, with the copies on the device.
 */
internal class PrintPageUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val loadWikiTree: LoadWikiTreeUseCase,
    private val pendingFiles: PendingFiles,
    private val wikis: BoundWikis,
    private val dataRepository: DataRepository,
    private val previewFileCache: PreviewFileCache,
    private val modelCache: ModelCache,
) {
    sealed interface Outcome {
        /** the page, which the caller closes when the print has ended */
        data class Ready(val page: PrintPage) : Outcome
        data class Failed(@StringRes val message: Int) : Outcome
    }

    /**
     * @param editorWiki the wiki of the page when it is open in the editor, null for the selected one
     * @param tree the wiki tree the screen has, without the files on their way to the server; null loads it
     * @param liveText the text the editor shows, null outside the editor
     * @param liveTitle the title the editor shows, which follows the front matter while it is edited
     */
    suspend operator fun invoke(
        documentId: String,
        editorWiki: BoundWiki? = null,
        tree: WikiTree? = null,
        liveText: String? = null,
        liveTitle: String? = null,
    ): Outcome {
        // everything of the print comes from this server, also after a switch while it loads
        val wiki = editorWiki ?: wikis.current() ?: return Outcome.Failed(R.string.error_no_backend)
        val textSource = PrintTextSource.of(wiki)
        val baseTree = treeOf(wiki, tree?.takeIf { it.documentById(documentId) != null })
            ?: return Outcome.Failed(R.string.print_page_unknown)
        // own files on their way print from their staged copies, others' as their placeholder
        val pending = if (wiki.isSelected()) pendingFiles.files else MutableStateFlow(ownFilesOf(wiki))
        val fullTree = baseTree.withPending(pending.value)
        val document = fullTree.documentById(documentId) ?: return Outcome.Failed(R.string.print_page_unknown)
        val text = textSource.load(documentId, wiki.owner.origin, liveText) ?: return Outcome.Failed(R.string.print_page_not_on_device)

        val section = fullTree.parentOfDocument(documentId)
        val resources = EditorResources(wiki.client, wiki.documents, previewFileCache.of(wiki), ModelStills(modelCache) { wiki })
        return Outcome.Ready(
            PrintPage(
                documentId = documentId,
                text = text,
                sectionPath = section?.let { fullTree.pathOf(it) }.orEmpty(),
                title = liveTitle ?: document.shownTitle,
                fileName = document.name,
                pagePath = fullTree.pathOf(WikiItem.Document(document)),
                changed = document.modtime.time.takeIf { it > 0 }?.let { document.modtime.toInstant().toString() },
                links = PrintLinks.of(wiki.backend.webClientUrl, fullTree),
                resourceLoader = resources.previewResourceLoader(
                    tree = MutableStateFlow(fullTree),
                    pending = pending,
                    print = PrintKind.PAGE,
                    pendingLabel = { pendingLabel(context.resources, it) },
                ),
                resources = resources,
            )
        )
    }

    /** @param shown the tree on screen, which is the one of the selected wiki, as the one [loadWikiTree] reads */
    private suspend fun treeOf(wiki: BoundWiki, shown: WikiTree?): WikiTree? {
        val tree = if (wiki.isSelected()) shown ?: loadWikiTree() else null
        // another wiki is selected, maybe since the tree loaded: the tree of this one is as the device last saw it
        return tree?.takeIf { wiki.isSelected() } ?: withContext(Dispatchers.IO) { dataRepository.storedTree(wiki) }?.let(::WikiTree)
    }

    private suspend fun ownFilesOf(wiki: BoundWiki): List<PendingFile> = withContext(Dispatchers.IO) {
        val store = wiki.uploads.store
        store.ofOwner(wiki.owner).map { it.toPendingFile(store.bytesOf(it)) }
    }
}
