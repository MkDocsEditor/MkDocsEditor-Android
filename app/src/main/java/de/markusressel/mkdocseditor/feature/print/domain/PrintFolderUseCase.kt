package de.markusressel.mkdocseditor.feature.print.domain

import android.content.Context
import androidx.annotation.StringRes
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigUseCase
import de.markusressel.mkdocseditor.feature.editor.domain.EditorResources
import de.markusressel.mkdocseditor.feature.editor.domain.GetDocumentUrlUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.withPending
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.LoadWikiTreeUseCase
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFiles
import de.markusressel.mkdocseditor.feature.uploads.ui.pendingLabel
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject
import javax.inject.Provider

/** the name of the whole wiki in a folder print, as in the web client */
private const val WIKI_TITLE = "Wiki"

/**
 * Gets the pages of a folder ready for the print template (`docs/pdf.md` of the backend, section 7), with the texts of
 * this device where the server is out of reach.
 */
internal class PrintFolderUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val textSource: PrintTextSource,
    private val loadWikiTree: LoadWikiTreeUseCase,
    private val pendingFiles: PendingFiles,
    private val getCurrentBackendConfig: GetCurrentBackendConfigUseCase,
    private val getDocumentUrl: GetDocumentUrlUseCase,
    private val editorResources: Provider<EditorResources>,
) {
    sealed interface Outcome {
        /** the folder, which the caller closes when the print has ended */
        data class Ready(val print: FolderPrint) : Outcome
        data class Failed(@StringRes val message: Int) : Outcome
    }

    /** @param progress how many of the `total` pages are got, after each one */
    suspend operator fun invoke(sectionId: String, progress: (done: Int, total: Int) -> Unit = { _, _ -> }): Outcome {
        // everything of the print comes from this server, also after a switch while it loads
        val backendConfig = getCurrentBackendConfig()
        val origin = backendConfig?.serverConfig?.let { AutomergeDocumentSyncManager.originOf(it.domain, it.port) }
        val pending = pendingFiles.files
        val tree = loadWikiTree()?.withPending(pending.value) ?: return Outcome.Failed(R.string.print_folder_unknown)
        val section = tree.section(sectionId) ?: return Outcome.Failed(R.string.print_folder_unknown)

        val all = folderDocuments(tree, section, recursive = true)
        val firstLevel = folderDocuments(tree, section, recursive = false)
        val firstLevelIds = firstLevel.mapTo(HashSet()) { it.id }
        val subfolders = firstLevel.size < all.size
        val overPages = all.size > FOLDER_PRINT_MAX_PAGES
        // a folder over the page limit does not get what it will not print
        val documents = if (overPages && subfolders) firstLevel else all
        progress(0, documents.size)
        val texts = textSource.loadFolder(documents, origin) { progress(it, documents.size) }

        val pageUrl = { url: String -> backendConfig?.let { getDocumentUrl.pageUrl(it, url) } }
        val pages = documents.mapNotNull { document ->
            val text = texts.texts[document.id] ?: return@mapNotNull null
            FolderPrintPage(
                document = document,
                text = text,
                header = PrintHeader(
                    title = document.shownTitle,
                    path = tree.pathOf(WikiItem.Document(document)),
                    changed = document.modtime.time.takeIf { it > 0 }?.let { document.modtime.toInstant().toString() },
                    url = pageUrl(document.url),
                ),
                firstLevel = document.id in firstLevelIds,
            )
        }
        val isRoot = section.id == tree.root.id
        val title = if (isRoot) WIKI_TITLE else section.name
        val resources = editorResources.get()
        return Outcome.Ready(
            FolderPrint(
                sectionId = section.id,
                title = title,
                folder = PrintHeader(
                    title = title,
                    path = tree.pathOf(section),
                    url = tree.indexOf(section)?.let { pageUrl(it.url) },
                ),
                pages = pages,
                unavailable = texts.unavailable.map { (document, reason) ->
                    UnavailablePage(document.shownTitle, reason, document.id in firstLevelIds)
                },
                allPages = all.size,
                subfolders = subfolders,
                overPages = overPages,
                wikiUrl = backendConfig?.let { getDocumentUrl.wikiUrl(it) },
                resourceLoader = resources.previewResourceLoader(
                    tree = MutableStateFlow(tree),
                    pending = pending,
                    print = PrintKind.FOLDER,
                    sameServer = { getCurrentBackendConfig()?.id == backendConfig?.id },
                    pendingLabel = { pendingLabel(context.resources, it) },
                ),
                resources = resources,
            )
        )
    }
}
