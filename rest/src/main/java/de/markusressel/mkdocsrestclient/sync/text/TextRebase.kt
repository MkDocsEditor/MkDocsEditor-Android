package de.markusressel.mkdocsrestclient.sync.text

/**
 * Three-way merge of plain texts: moves the local edits (from [base] to [local])
 * onto [server], a text that was edited independently from the same [base].
 *
 * Used when the server started a new document lineage (a new epoch) and the client
 * still holds unsynced edits made against the old one.
 *
 * A local edit only deletes text of [base] that is still in [server]: text the server
 * inserted into a range the local edit replaced stays, behind the local insert. So a
 * replaced range never takes the edits of other people with it.
 *
 * @return splices (applied in order) that apply the local edits to [server]
 */
fun rebaseSplices(base: String, local: String, server: String): List<TextSplice> {
    val localHunks = TextDiff.diff(base, local).toBaseHunks()
    if (localHunks.isEmpty()) {
        return emptyList()
    }
    val serverHunks = TextDiff.diff(base, server).toBaseHunks()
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
        // where the local insert goes, like transformIndex: in front of what the server inserted at the same place,
        // and at the start of what the server replaced around it
        val first = serverHunks.getOrNull(i)
        val insertAt = if (first != null && first.start < hunk.start) first.start + shift[i] else hunk.start + shift[i]

        // the text of the replaced base range that is still in the server text, as (server index, length)
        val deletes = ArrayList<IntArray>()
        var position = hunk.start
        while (i < serverHunks.size && serverHunks[i].start < hunk.end) {
            val server = serverHunks[i]
            if (server.start > position) deletes.add(intArrayOf(position + shift[i], server.start - position))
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
    return result
}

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
