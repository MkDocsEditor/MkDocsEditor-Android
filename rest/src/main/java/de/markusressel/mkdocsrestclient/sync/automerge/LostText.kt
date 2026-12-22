package de.markusressel.mkdocsrestclient.sync.automerge

/**
 * What a replaced copy has that got lost with it
 *
 * @param text the whole text of the replaced copy
 * @param lines the lines the user typed that are missing in the current copy
 */
internal class LostText(val text: String, val lines: Set<String>)

/**
 * Two sessions of older versions of the app could change one copy with the same actor without knowing each other. Automerge
 * refuses to put such copies together, so the edits of one of them stayed in a backup and nobody was told.
 *
 * This looks for exactly that: changes of an actor the current copy knows, in the same epoch, that are not in the current
 * copy. A copy of an older epoch is not judged. Its edits may have come into the new epoch by a rebase, which makes other
 * changes of them, so nothing tells whether they were lost or edited since.
 *
 * @param current the copy that has the page now
 * @return null when nothing the user typed is missing, or when that can't be told
 */
internal fun StoredDocument.lostText(current: StoredDocument): LostText? {
    if (epoch != current.epoch || isUnregistered || serverHeadsUnusable || serverHeads.isEmpty() || !hasUnsyncedChanges) return null
    if (actorId != current.actorId && actorId !in current.formerActors) return null
    return AutomergeTextDocument.load(documentState).use { replaced ->
        if (!replaced.hasHeads(serverHeads)) return null
        AutomergeTextDocument.load(current.documentState).use { now ->
            val unsent = replaced.changesSince(serverHeads)
            // what both copies have is not lost, whatever became of it since
            val shared = replaced.textAt(commonHeads(serverHeads, unsent, now) ?: serverHeads).lines().toSet()
            val shown = now.text.lines().toSet()
            val text = replaced.text
            val lost = text.lines().filterTo(mutableSetOf()) { it.isNotBlank() && it !in shared && it !in shown }
            if (lost.isEmpty()) null else LostText(text, lost)
        }
    }
}
