package de.markusressel.mkdocseditor.service

import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.AppForeground
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

/**
 * Writes the copies of pages that could not be written, on a full device for example, see [LocalDocumentStore.save]. Until
 * then they are only in memory, and Android can end the app at any time once it is in the background.
 *
 * @param write does it for all wikis
 */
@Singleton
internal class UnwrittenCopies(
    private val foreground: Flow<Boolean>,
    private val write: () -> Unit,
    private val io: CoroutineContext = Dispatchers.IO,
) {
    @Inject
    constructor(appForeground: AppForeground, wikiScope: WikiScope) : this(appForeground.isForeground(), wikiScope::writeUnwrittenCopies)

    fun start(scope: CoroutineScope) {
        scope.launch {
            // right away when the app goes to the background too
            foreground.collectLatest {
                while (true) {
                    withContext(io) { write() }
                    delay(INTERVAL_MS)
                }
            }
        }
    }

    internal companion object {
        const val INTERVAL_MS = 30_000L
    }
}
