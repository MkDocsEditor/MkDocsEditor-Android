package de.markusressel.mkdocsrestclient.sync.text

import timber.log.Timber

/**
 * Three-way merge of plain texts: moves the local edits (from [base] to [local])
 * onto [server], a text that was edited independently from the same [base].
 *
 * Used when the server started a new document lineage (a new epoch) and the client
 * still holds unsynced edits made against the old one.
 *
 * A local edit only deletes text of [base] that is still in [server]: text the server
 * inserted into a range the local edit replaced stays, behind the local insert. So a
 * replaced range never takes the edits of other people with it. Two exceptions:
 *
 * - an edit both made the same way (the same base range, the same insert) is applied once;
 * - a small server insert (a word or less) inside text a local deletion removed on both sides of it goes with that
 *   text, so deleting a line does not leave a fixed typo of it behind as a stray fragment.
 *
 * The diffs are those for a merge ([TextDiff.diffForMerge]): a diff that merged splices or gave up early would put
 * text others changed inside a local edit, which replaces it.
 *
 * @param serverDiff the diff from [base] to [server], if already known
 * @param deadline [System.nanoTime] by which the diffs must be done
 * @param maxSplices the most splices returned: neighbours are merged beyond that, see [limitTo]
 * @return splices (applied in order) that apply the local edits to [server], or null when the diffs were not done by
 * [deadline]: then the edits cannot be told apart, and the caller must keep the local text in another way
 */
fun rebaseSplices(
    base: String,
    local: String,
    server: String,
    serverDiff: List<TextSplice>? = null,
    deadline: Long = System.nanoTime() + REBASE_BUDGET_MS * 1_000_000,
    maxSplices: Int = TextDiff.MAX_SPLICES,
): List<TextSplice>? {
    val localHunks = (TextDiff.diffForMerge(base, local, deadline) ?: return null).toBaseHunks()
    if (localHunks.isEmpty()) {
        return emptyList()
    }
    val serverHunks = (serverDiff ?: TextDiff.diffForMerge(base, server, deadline) ?: return null).toBaseHunks()
    // shift[i]: how far the server hunks in front of hunk i moved the text
    val shift = IntArray(serverHunks.size + 1)
    serverHunks.forEachIndexed { i, hunk -> shift[i + 1] = shift[i] + hunk.insert.length - (hunk.end - hunk.start) }

    val result = ArrayList<TextSplice>()
    var resultDelta = 0
    fun emit(serverIndex: Int, deleteCount: Int, insert: String) {
        result.add(TextSplice(serverIndex + resultDelta, deleteCount, insert))
        resultDelta += insert.length - deleteCount
    }

    localHunks.forEach { hunk ->
        var i = firstHunkAt(serverHunks, hunk.start)
        val same = serverHunks.getOrNull(i)
        if (same != null && same.start == hunk.start && same.end == hunk.end && same.insert == hunk.insert) {
            // the server has this edit already
            return@forEach
        }
        // where the local insert goes, like transformIndex: in front of what the server inserted at the same place,
        // and at the start of what the server replaced around it
        val first = serverHunks.getOrNull(i)
        val insertAt = if (first != null && first.start < hunk.start) first.start + shift[i] else hunk.start + shift[i]

        // the text of the replaced base range that is still in the server text, as (server index, length)
        val deletes = ArrayList<IntArray>()
        var position = hunk.start
        while (i < serverHunks.size && serverHunks[i].start < hunk.end) {
            val server = serverHunks[i]
            // only a pure deletion: a replacement keeps what the server changed in it, like a number it corrected
            val enclosed = hunk.insert.isEmpty() && server.start > hunk.start && server.end < hunk.end
            if (enclosed && server.insert.isFragment()) {
                // removed with the text around it, see above
                Timber.i("Rebase drops a server insert of ${server.insert.length} characters inside a local deletion")
                deletes.add(intArrayOf(position + shift[i], server.start - position + server.insert.length))
            } else if (server.start > position) {
                deletes.add(intArrayOf(position + shift[i], server.start - position))
            }
            position = maxOf(position, server.end)
            i++
        }
        if (position < hunk.end) deletes.add(intArrayOf(position + shift[i], hunk.end - position))

        val firstDelete = deletes.firstOrNull()
        if (firstDelete != null && firstDelete[0] == insertAt) {
            emit(insertAt, firstDelete[1], hunk.insert)
            deletes.drop(1).forEach { emit(it[0], it[1], "") }
        } else {
            if (hunk.insert.isNotEmpty()) emit(insertAt, 0, hunk.insert)
            deletes.forEach { emit(it[0], it[1], "") }
        }
    }
    // merging only replaces text of the server by itself
    return result.limitTo(maxSplices, server)
}

/**
 * How long the diffs of a rebase may take. It runs off the main thread, and a diff that gives up loses the difference
 * between the edits of both sides, so this is generous.
 */
const val REBASE_BUDGET_MS = 20_000L

/** the most a server insert can be to go with the text a local edit removed around it */
private const val MAX_FRAGMENT_LENGTH = 24

/** a word or less: no whitespace, so no line break and no second word */
private fun String.isFragment() = isNotEmpty() && length <= MAX_FRAGMENT_LENGTH && none { it.isWhitespace() }

/** A splice in the coordinates of the base text: [start, end) of it is replaced with [insert] */
private class BaseHunk(val start: Int, val end: Int, val insert: String)

/** @receiver splices applied in order, ascending and not overlapping, as [TextDiff.diff] returns them */
private fun List<TextSplice>.toBaseHunks(): List<BaseHunk> {
    var delta = 0
    return map { splice ->
        val start = splice.index - delta
        delta += splice.insert.length - splice.deleteCount
        BaseHunk(start, start + splice.deleteCount, splice.insert)
    }
}

/**
 * @return the index of the first hunk that is not entirely in front of [position]. An insert right at [position] is
 * not in front of it, a hunk that replaced text up to it is.
 */
private fun firstHunkAt(hunks: List<BaseHunk>, position: Int): Int {
    var low = 0
    var high = hunks.size
    while (low < high) {
        val middle = (low + high) ushr 1
        val hunk = hunks[middle]
        val before = hunk.end < position || (hunk.end == position && hunk.start < hunk.end)
        if (before) low = middle + 1 else high = middle
    }
    return low
}
