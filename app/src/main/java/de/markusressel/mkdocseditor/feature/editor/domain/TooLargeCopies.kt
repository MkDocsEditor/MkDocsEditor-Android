package de.markusressel.mkdocseditor.feature.editor.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The local copies whose changes the server refused as too large (close code 1009, docs/sync-protocol.md "Limits").
 * The changes stay in the copy, and every other try would send them again: the background upload leaves these
 * copies alone until the app starts again, or until the user tries again in the editor and the server takes them.
 */
@Singleton
internal class TooLargeCopies @Inject constructor() {
    private val _copies = MutableStateFlow<Set<CopyOfPage>>(emptySet())
    val copies: StateFlow<Set<CopyOfPage>> = _copies.asStateFlow()

    fun set(copy: CopyOfPage, tooLarge: Boolean) {
        _copies.update { old -> if (tooLarge) old + copy else old - copy }
    }
}
