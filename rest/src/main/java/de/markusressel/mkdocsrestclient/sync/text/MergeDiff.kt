package de.markusressel.mkdocsrestclient.sync.text

import org.bitbucket.cowwoc.diffmatchpatch.DiffMatchPatch
import org.bitbucket.cowwoc.diffmatchpatch.DiffMatchPatch.Diff
import org.bitbucket.cowwoc.diffmatchpatch.DiffMatchPatch.Operation
import timber.log.Timber

/** How long the diff for a merge may compare the characters of changed lines */
private const val CHARACTERS_BUDGET_MS = 2_000L

/** The most changed lines (of both texts) that are compared without a limit on the time */
private const val MAX_UNLIMITED_LINES = 4_000

/** The most words (and other characters) that [onlyInserts] compares */
private const val MAX_INSERTED = 5_000

/** The different words or lines that one [Char] each can stand for */
private const val MAX_CODES = 0xffff

/**
 * The diff for a three-way merge, which has to tell the text that stayed from the text that changed: a line that stayed is
 * never part of a splice, also when all around it is new. Changed lines are compared by characters, each with the one in
 * its place when there are as many as before; they count as changed as a whole when that takes too long. When all words of
 * a changed part, or of the whole text, are still there in the same order, no word in it counts as removed ([onlyInserts]).
 *
 * The web client compares texts in the same way (`diffForMerge` in session.ts), with the same library (diff-match-patch).
 * [rebaseSplices] depends on that: other diffs cut the same edit into other parts, and the texts of the clients differ.
 *
 * @param deadline [System.nanoTime] by which the diff must be done
 * @return the splices (UTF-16 indices, applied in order) that turn [old] into [new], or null when the diff was not done by
 * [deadline]
 */
fun diffForMerge(old: String, new: String, deadline: Long): List<TextSplice>? {
    if (old == new) return emptyList()
    val lines = lineDiffs(old, new, deadline) ?: return null

    val now = System.nanoTime()
    val charactersUntil = now + minOf(CHARACTERS_BUDGET_MS * 1_000_000, (deadline - now) / 2)
    val diffs = ArrayList<Diff>()
    val removed = ArrayList<String>()
    val added = ArrayList<String>()
    fun compareLines() {
        val changed = when {
            removed.isEmpty() && added.isEmpty() -> return
            removed.size == added.size -> removed.indices.flatMap { compare(removed[it], added[it], charactersUntil) }
            else -> compare(removed.joinToString(""), added.joinToString(""), charactersUntil)
        }
        val inserts = if (added.isNotEmpty() && changed.haveRemoved()) {
            onlyInserts(removed.joinToString(""), added.joinToString(""))
        } else {
            null
        }
        diffs += inserts ?: changed
        removed.clear()
        added.clear()
    }
    lines.forEach { (operation, texts) ->
        when (operation) {
            Operation.DELETE -> removed += texts
            Operation.INSERT -> added += texts
            Operation.EQUAL -> {
                compareLines()
                diffs += Diff(Operation.EQUAL, texts.joinToString(""))
            }
        }
    }
    compareLines()
    // a wrong one of several equal lines may count as the one that stayed
    val inserts = if (diffs.haveRemoved()) onlyInserts(old, new) else null
    if (System.nanoTime() > deadline) return null
    return (inserts ?: diffs).toSplices(old, new)
}

/** @return the diff of whole lines, or null when it was not done by [deadline] */
private fun lineDiffs(old: String, new: String, deadline: Long): List<Pair<Operation, List<String>>>? {
    val oldLines = old.linesWithBreaks()
    val newLines = new.linesWithBreaks()
    val known = LinkedHashMap<String, Int>()
    val oldCodes = oldLines.encoded(known)
    val newCodes = newLines.encoded(known)
    if (known.size > MAX_CODES) {
        Timber.w("Not comparing texts with ${known.size} different lines")
        return null
    }
    val same = oldCodes.commonPrefixWith(newCodes).length + oldCodes.commonSuffixWith(newCodes).length
    val seconds = secondsUntil(deadline)
    if (seconds <= 0) return null
    val differ = DiffMatchPatch()
    // with a limit, the library takes a shortcut that can give a longer diff
    differ.diffTimeout = if (oldCodes.length + newCodes.length - 2 * same <= MAX_UNLIMITED_LINES) 0f else seconds
    val diffs = differ.diffMain(oldCodes, newCodes, false)
    if (System.nanoTime() > deadline) return null
    val texts = known.keys.toList()
    return diffs.map { diff -> diff.operation to diff.text.map { texts[it.code] } }
}

/** @return the parts that differ, by lines, or null when they were not found by [deadline] */
internal fun lineHunks(old: String, new: String, deadline: Long): List<Hunk>? {
    val diffs = lineDiffs(old, new, deadline) ?: return null
    return hunksOf(diffs.map { (operation, lines) -> operation to lines.size })
}

internal fun String.linesWithBreaks(): List<String> {
    val result = ArrayList<String>()
    var from = 0
    while (from < length) {
        val end = indexOf('\n', from).let { if (it < 0) length else it + 1 }
        result += substring(from, end)
        from = end
    }
    return result
}

/** @return one character for each of these texts, its index in [known], which gets the new ones */
private fun List<String>.encoded(known: MutableMap<String, Int>) =
    String(CharArray(size) { known.getOrPut(this[it]) { known.size }.toChar() })

private fun secondsUntil(time: Long) = (time - System.nanoTime()) / 1e9f

/** @return the diff by characters, whole words where that reads better; out of time, the text as a whole */
private fun compare(removed: String, added: String, until: Long): List<Diff> {
    val seconds = secondsUntil(until)
    if (removed.isEmpty() || added.isEmpty() || seconds <= 0) {
        return listOf(Diff(Operation.DELETE, removed), Diff(Operation.INSERT, added)).filter { it.text.isNotEmpty() }
    }
    val differ = DiffMatchPatch()
    differ.diffTimeout = seconds
    return differ.diffMain(removed, added).also(differ::diffCleanupSemantic)
}

private fun List<Diff>.haveRemoved() = any { it.operation == Operation.DELETE }

/**
 * @return the diff of two texts when all words of [old] are in [new], in the same order: then text was only added, and no
 * word counts as removed. Null when that is not so, or too much was added.
 */
internal fun onlyInserts(old: String, new: String): List<Diff>? {
    val before = old.tokens()
    val now = new.tokens()
    if (now.size - before.size > MAX_INSERTED) return null
    var found = 0
    now.forEach { if (found < before.size && it == before[found]) found++ }
    if (found < before.size) return null
    val known = LinkedHashMap<String, Int>()
    val newCodes = now.encoded(known)
    // all of them are in the new text
    val oldCodes = before.encoded(known)
    if (known.size > MAX_CODES) return null
    val differ = DiffMatchPatch()
    differ.diffTimeout = 0f
    val diffs = differ.diffMain(oldCodes, newCodes, false)
    if (diffs.haveRemoved()) return null
    val tokens = known.keys.toList()
    return diffs.flatMapIndexed { i, diff ->
        val text = diff.text.map { tokens[it.code] }.joinToString("")
        // a space or a point between two inserts is one that was typed with them
        val isTyped = diff.operation == Operation.EQUAL && i > 0 && i < diffs.size - 1 && '\n' !in text && text.words().none()
        if (isTyped) listOf(Diff(Operation.DELETE, text), Diff(Operation.INSERT, text)) else listOf(Diff(diff.operation, text))
    }
}

/** A part that differs: [oldFrom, oldTo) of the old text is [newFrom, newTo) of the new one, by characters or by lines */
internal class Hunk(var oldFrom: Int, var oldTo: Int, var newFrom: Int, var newTo: Int)

/** @param diffs what stayed and what changed, with the length of each. @return the parts that differ. */
private fun hunksOf(diffs: List<Pair<Operation, Int>>): List<Hunk> {
    val hunks = ArrayList<Hunk>()
    var oldAt = 0
    var newAt = 0
    diffs.forEach { (operation, length) ->
        if (operation == Operation.EQUAL) {
            oldAt += length
            newAt += length
            return@forEach
        }
        val hunk = hunks.lastOrNull()?.takeIf { it.oldTo == oldAt && it.newTo == newAt }
            ?: Hunk(oldAt, oldAt, newAt, newAt).also { hunks += it }
        if (operation == Operation.DELETE) oldAt += length else newAt += length
        hunk.oldTo = oldAt
        hunk.newTo = newAt
    }
    return hunks
}

/** @receiver the diff from [old] to [new]. @return its splices, never within a surrogate pair */
internal fun List<Diff>.toSplices(old: String, new: String): List<TextSplice> {
    val hunks = hunksOf(map { it.operation to it.text.length })
    fun String.hasLowSurrogateAt(index: Int) = index < length && this[index].isLowSurrogate()
    val merged = ArrayList<Hunk>(hunks.size)
    hunks.forEach { hunk ->
        // a pair split at an edge: the whole pair is in the part
        if (hunk.oldFrom > 0 && (old.hasLowSurrogateAt(hunk.oldFrom) || new.hasLowSurrogateAt(hunk.newFrom))) {
            hunk.oldFrom--
            hunk.newFrom--
        }
        if (old.hasLowSurrogateAt(hunk.oldTo) || new.hasLowSurrogateAt(hunk.newTo)) {
            hunk.oldTo++
            hunk.newTo++
        }
        val last = merged.lastOrNull()
        // parts that grew into each other are one
        if (last != null && hunk.oldFrom <= last.oldTo) {
            last.oldTo = maxOf(last.oldTo, hunk.oldTo)
            last.newTo = maxOf(last.newTo, hunk.newTo)
        } else {
            merged += hunk
        }
    }

    var shift = 0
    return merged.map { hunk ->
        val insert = new.substring(hunk.newFrom, hunk.newTo)
        val deleted = hunk.oldTo - hunk.oldFrom
        TextSplice(hunk.oldFrom + shift, deleted, insert).also { shift += insert.length - deleted }
    }
}
