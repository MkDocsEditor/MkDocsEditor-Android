package de.markusressel.mkdocseditor.feature.print.domain

import android.content.Context
import androidx.annotation.StringRes
import com.github.ajalt.timberkt.Timber
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.data.persistence.DocumentContentPersistenceManager
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigUseCase
import de.markusressel.mkdocseditor.feature.editor.domain.EditorResources
import de.markusressel.mkdocseditor.feature.editor.domain.GetDocumentUrlUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.data.withPending
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.LoadWikiTreeUseCase
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFiles
import de.markusressel.mkdocseditor.feature.uploads.ui.pendingLabel
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Provider

/**
 * Gets a page ready for the print template (`docs/pdf.md` of the backend, section 5), from the editor and from the
 * file browser. It works offline, with the copies on the device.
 */
internal class PrintPageUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val localDocumentStore: LocalDocumentStore,
    private val documentContentPersistenceManager: DocumentContentPersistenceManager,
    private val restClient: IMkDocsRestClient,
    private val loadWikiTree: LoadWikiTreeUseCase,
    private val pendingFiles: PendingFiles,
    private val getCurrentBackendConfig: GetCurrentBackendConfigUseCase,
    private val getDocumentUrl: GetDocumentUrlUseCase,
    private val editorResources: Provider<EditorResources>,
) {
    sealed interface Outcome {
        /** the page, which the caller closes when the print has ended */
        data class Ready(val page: PrintPage) : Outcome
        data class Failed(@StringRes val message: Int) : Outcome
    }

    /**
     * @param tree the wiki tree the screen has, without the files on their way to the server; null loads it
     * @param liveText the text the editor shows, null outside the editor
     * @param liveTitle the title the editor shows, which follows the front matter while it is edited
     */
    suspend operator fun invoke(
        documentId: String,
        tree: WikiTree? = null,
        liveText: String? = null,
        liveTitle: String? = null,
    ): Outcome {
        val baseTree = (tree?.takeIf { it.documentById(documentId) != null } ?: loadWikiTree())
            ?: return Outcome.Failed(R.string.print_page_unknown)
        // own files on their way print from their staged copies, others' as their placeholder
        val pending = pendingFiles.files
        val fullTree = baseTree.withPending(pending.value)
        val document = fullTree.documentById(documentId) ?: return Outcome.Failed(R.string.print_page_unknown)
        val text = loadText(documentId, liveText) ?: return Outcome.Failed(R.string.print_page_not_on_device)

        val backendConfig = getCurrentBackendConfig()
        val section = fullTree.parentOfDocument(documentId)
        val resources = editorResources.get()
        return Outcome.Ready(
            PrintPage(
                text = text,
                sectionPath = section?.let { fullTree.pathOf(it) }.orEmpty(),
                title = liveTitle ?: document.shownTitle,
                fileName = document.name,
                pagePath = fullTree.pathOf(WikiItem.Document(document)),
                changed = document.modtime.time.takeIf { it > 0 }?.let { document.modtime.toInstant().toString() },
                url = backendConfig?.let { getDocumentUrl.pageUrl(it, document.url) },
                wikiUrl = backendConfig?.let { getDocumentUrl.wikiUrl(it) },
                resourceLoader = resources.previewResourceLoader(
                    tree = MutableStateFlow(fullTree),
                    pending = pending,
                    pendingLabel = { pendingLabel(context.resources, it) },
                    forPrint = true,
                ),
                resources = resources,
            )
        )
    }

    /** see [printText]; a page that was never opened on the device comes from the server */
    private suspend fun loadText(documentId: String, liveText: String?): String? = withContext(Dispatchers.IO) {
        printText(
            live = liveText,
            automerge = { readOrNull("the local copy") { localDocumentStore.load(documentId)?.let { AutomergeTextDocument.load(it.documentState).text } } },
            stored = { readOrNull("the stored text") { documentContentPersistenceManager.findByDocumentId(documentId)?.text } },
        ) ?: restClient.getDocumentContent(documentId).fold(
            success = { it },
            failure = { e ->
                Timber.w(e) { "Could not load page $documentId for the print" }
                null
            },
        )
    }

    private inline fun readOrNull(what: String, read: () -> String?): String? = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e) { "Could not read $what of a page for the print" }
        null
    }
}
