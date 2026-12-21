package de.markusressel.mkdocsrestclient.sync.text

import timber.log.Timber

/**
 * Replaces [deleteCount] characters at [index] with [insert].
 *
 * Indices and counts are UTF-16 code units, like [String] indices in Kotlin. A list of
 * splices is always applied in order, so the index of each splice refers to the text
 * after all previous splices of the list have been applied.
 */
data class TextSplice(
    val index: Int,
    val deleteCount: Int,
    val insert: String,
) {
    init {
        require(index >= 0) { "index must not be negative: $index" }
        require(deleteCount >= 0) { "deleteCount must not be negative: $deleteCount" }
    }

    fun applyTo(text: String): String {
        return text.substring(0, index) + insert + text.substring(index + deleteCount)
    }
}

/**
 * Applies the given splices to this text, in order.
 */
fun String.applySplices(splices: List<TextSplice>): String {
    if (!splices.isAscendingIn(length)) {
        return splices.fold(this) { text, splice -> splice.applyTo(text) }
    }
    // one pass: thousands of splices on a big page would copy it thousands of times
    val result = StringBuilder(length)
    var oldPosition = 0
    var delta = 0
    splices.forEach { splice ->
        val oldIndex = splice.index - delta
        result.append(this, oldPosition, oldIndex).append(splice.insert)
        oldPosition = oldIndex + splice.deleteCount
        delta += splice.insert.length - splice.deleteCount
    }
    return result.append(this, oldPosition, length).toString()
}

/**
 * Whether each splice comes after the one before, as [TextDiff.diff] returns them, so they can be applied in one pass
 * over the text, of [textLength] before them
 */
fun List<TextSplice>.isAscendingIn(textLength: Int): Boolean {
    var oldPosition = 0
    var delta = 0
    forEach { splice ->
        val oldIndex = splice.index - delta
        if (oldIndex < oldPosition || splice.deleteCount < 0 || oldIndex + splice.deleteCount > textLength) return false
        oldPosition = oldIndex + splice.deleteCount
        delta += splice.insert.length - splice.deleteCount
    }
    return true
}

/**
 * At most [max] splices that do the same to [text] as these: neighbours are merged, with the text between them replaced
 * by itself, see [mergeSmallest]. Each splice costs Automerge time on a big page, so a list of thousands is slow to apply.
 *
 * @receiver splices for [text], ascending (see [isAscendingIn]); others stay as they are
 */
fun List<TextSplice>.limitTo(max: Int, text: String): List<TextSplice> {
    if (size <= max) return this
    if (!isAscendingIn(text.length)) {
        Timber.w("Not merging $size splices that are not ascending")
        return this
    }
    // in the coordinates of text
    val starts = IntArray(size)
    var delta = 0
    forEachIndexed { i, splice ->
        starts[i] = splice.index - delta
        delta += splice.insert.length - splice.deleteCount
    }
    val firsts = mergeSmallest(size, { starts[it] }, { starts[it] + this[it].deleteCount }, { this[it].insert.length }, max)
    val result = ArrayList<TextSplice>(firsts.size)
    delta = 0
    firsts.forEachIndexed { group, first ->
        val last = (firsts.getOrNull(group + 1) ?: size) - 1
        val insert = StringBuilder()
        for (i in first..last) {
            if (i > first) insert.append(text, starts[i - 1] + this[i - 1].deleteCount, starts[i])
            insert.append(this[i].insert)
        }
        val start = starts[first]
        val end = starts[last] + this[last].deleteCount
        result.add(TextSplice(start + delta, end - start, insert.toString()))
        delta += insert.length - (end - start)
    }
    return result
}

/**
 * Groups neighbouring changes until at most [max] groups are left. It merges the two neighbours whose merged change is
 * the smallest first (the text deleted plus the text inserted, the unchanged text between them counting as both), so
 * the merges spread over the text instead of growing one change over all of it.
 *
 * @param start where change i starts, ascending and not overlapping
 * @param end where change i ends
 * @param insertLength how much text change i inserts
 * @return the index of the first change of each group, ascending
 */
internal fun mergeSmallest(
    count: Int, start: (Int) -> Int, end: (Int) -> Int, insertLength: (Int) -> Int, max: Int,
): IntArray {
    if (count <= max) return IntArray(count) { it }
    val groupStart = IntArray(count) { start(it) }
    val groupEnd = IntArray(count) { end(it) }
    val groupInsert = LongArray(count) { insertLength(it).toLong() }
    val next = IntArray(count) { if (it + 1 < count) it + 1 else -1 }
    val previous = IntArray(count) { it - 1 }
    val version = IntArray(count)
    val alive = BooleanArray(count) { true }

    class Candidate(val size: Long, val left: Int, val right: Int, val leftVersion: Int, val rightVersion: Int)

    fun candidate(left: Int, right: Int): Candidate {
        val gap = groupStart[right] - groupEnd[left]
        val size = (groupEnd[right] - groupStart[left]).toLong() + groupInsert[left] + groupInsert[right] + gap
        return Candidate(size, left, right, version[left], version[right])
    }

    val queue = java.util.PriorityQueue<Candidate>(count, compareBy<Candidate>({ it.size }, { it.left }))
    for (i in 0 until count - 1) queue.add(candidate(i, i + 1))
    var groups = count
    while (groups > max) {
        val pair = queue.poll() ?: break
        val left = pair.left
        val right = pair.right
        if (!alive[left] || !alive[right] || next[left] != right ||
            version[left] != pair.leftVersion || version[right] != pair.rightVersion
        ) continue
        groupInsert[left] += groupInsert[right] + (groupStart[right] - groupEnd[left])
        groupEnd[left] = groupEnd[right]
        alive[right] = false
        next[left] = next[right]
        if (next[left] >= 0) previous[next[left]] = left
        version[left]++
        groups--
        if (previous[left] >= 0) queue.add(candidate(previous[left], left))
        if (next[left] >= 0) queue.add(candidate(left, next[left]))
    }
    return (0 until count).filter { alive[it] }.toIntArray()
}
