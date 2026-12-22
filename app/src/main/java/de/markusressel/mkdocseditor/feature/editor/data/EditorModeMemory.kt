package de.markusressel.mkdocseditor.feature.editor.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.auth.token.KeyValueStore
import de.markusressel.mkdocseditor.auth.token.SharedPreferencesKeyValueStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Remembers for a while whether a document was left in the edit mode, so a page the user is working on opens in it
 * again. Left alone for longer than [TTL_MS] it opens as the setting says: after a long break the rendered page avoids
 * edits by accident. Only on this device; the entries outlive the process.
 *
 * @param now the time in milliseconds since the epoch
 */
@Singleton
internal class EditorModeMemory(
    private val store: KeyValueStore,
    private val now: () -> Long,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        SharedPreferencesKeyValueStore(context.getSharedPreferences("editor_mode_memory", Context.MODE_PRIVATE)),
        System::currentTimeMillis,
    )

    /**
     * @param wiki where the document is, see `WikiSelection.scope`: another wiki can have a document with the same id
     * @param alwaysEdit the setting to always open the edit mode, which wins: a remembered rendered page never overrides it
     * @return whether the document opens in the edit mode
     */
    @Synchronized
    fun opensInEditMode(wiki: String, documentId: String, alwaysEdit: Boolean): Boolean =
        alwaysEdit || fresh().firstOrNull { it.isOf(wiki, documentId) }?.editing == true

    /**
     * Keeps the mode of the document as of now, when the user changes it or leaves the page. Forgets the entries that
     * are too old, and the oldest beyond [MAX_ENTRIES].
     */
    @Synchronized
    fun remember(wiki: String, documentId: String, editing: Boolean) {
        val entries = listOf(Entry(wiki, documentId, editing, now())) + fresh().filterNot { it.isOf(wiki, documentId) }
        store.put(KEY, entries.take(MAX_ENTRIES).joinToString("\n") { "${it.leftAt}\t${if (it.editing) EDIT else VIEW}\t${it.wiki}\t${it.documentId}" })
    }

    /** newest first */
    private fun fresh(): List<Entry> {
        val time = now()
        return store.get(KEY)?.lines().orEmpty()
            .mapNotNull { line ->
                val parts = line.split('\t', limit = 4)
                val leftAt = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
                val documentId = parts.getOrNull(3)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                Entry(parts[2], documentId, parts[1] == EDIT, leftAt)
            }
            // a clock set back keeps the entry no longer than the time to live
            .filter { time - it.leftAt in 0 until TTL_MS }
    }

    private data class Entry(val wiki: String, val documentId: String, val editing: Boolean, val leftAt: Long) {
        fun isOf(wiki: String, documentId: String) = this.wiki == wiki && this.documentId == documentId
    }

    companion object {
        /** how long the mode of a document is remembered after the user left it */
        const val TTL_MS = 60 * 60 * 1000L

        /** enough for the pages of a working session */
        const val MAX_ENTRIES = 50

        private const val KEY = "entries"
        private const val EDIT = "edit"
        private const val VIEW = "view"
    }
}
