package de.markusressel.mkdocsrestclient.sync.text

import kotlin.math.abs

/**
 * Computes the splices that turn one text into another.
 *
 * The diff works on Unicode code points, so a splice never splits a surrogate pair.
 * Common prefix and suffix are trimmed first, which makes the usual case (a single edit
 * while typing) cheap. The remaining middle part is diffed with the Myers algorithm so
 * that unrelated text between several edits (e.g. formatting markers around a selection)
 * is kept instead of being deleted and inserted again. If the middle part differs too
 * much for that, whole lines are diffed first (see [lineHunks]). A diff for a merge always starts with whole lines: by
 * character, a short line between two new ones can match letters of theirs, and an edit would end up in another line.
 */
object TextDiff {

    /**
     * Upper bound for the edit distance computed by the Myers algorithm.
     * Memory usage grows with the square of this value.
     */
    const val MAX_EDIT_DISTANCE = 1000

    /** An edit at the caret that replaces more than this much text is not treated as typing */
    private const val MAX_CARET_REPLACE = 64

    /**
     * The edit a user made by typing, where the caret is known. A text alone does not tell
     * where an edit was: typing "a" into "a|a" looks like typing it at the end. With other
     * users typing at the same time the place matters, and cursors follow it.
     *
     * @param caret the caret in [new], right behind the edit
     * @return one splice for an edit in front of the caret, or the result of [diff] if the
     * change is something else
     */
    fun diffAtCaret(old: String, new: String, caret: Int): List<TextSplice> {
        if (old == new) {
            return emptyList()
        }
        if (caret !in 0..new.length || new.length - caret > old.length ||
            !old.regionMatches(old.length - (new.length - caret), new, caret, new.length - caret)
        ) {
            return diff(old, new)
        }
        var suffix = new.length - caret
        var prefix = 0
        val maxPrefix = minOf(old.length - suffix, new.length - suffix)
        while (prefix < maxPrefix && old[prefix] == new[prefix]) {
            prefix++
        }
        // never split a surrogate pair
        if (prefix > 0 && old[prefix - 1].isHighSurrogate()) {
            prefix--
        }
        if (suffix > 0 && old[old.length - suffix].isLowSurrogate()) {
            suffix--
        }
        val deleted = old.length - suffix - prefix
        val inserted = new.length - suffix - prefix
        if (minOf(deleted, inserted) > MAX_CARET_REPLACE) {
            // not typing, keep the text that stayed the same
            return diff(old, new)
        }
        return listOf(TextSplice(prefix, deleted, new.substring(prefix, new.length - suffix)))
    }

    /**
     * How long a diff may take before it settles for one splice over everything that changed: it runs on the main
     * thread, and a rewritten page of hundreds of kilobytes could take seconds otherwise. The splices are correct either
     * way. A merge must never use such a diff, see [diffForMerge].
     */
    const val TIME_BUDGET_MS = 250L

    /**
     * The most splices a diff returns. Automerge takes about a millisecond for each splice on a big page, so a rewrite
     * diffed into tens of thousands of them would block for minutes. Beyond this, neighbouring splices are merged,
     * the smallest merged splice first, see [mergeSmallest].
     */
    const val MAX_SPLICES = 1000

    /**
     * @return the splices (UTF-16 indices, applied in order) that turn [old] into [new], at most [maxSplices]
     */
    fun diff(old: String, new: String, budgetMs: Long = TIME_BUDGET_MS, maxSplices: Int = MAX_SPLICES): List<TextSplice> =
        compute(old, new, System.nanoTime() + budgetMs * 1_000_000, maxSplices, exact = false)!!

    /**
     * The diff for a three-way merge, which tells the text that stayed the same from the text that changed: without a
     * limit on the number of splices, and never one splice over everything that changed (that would replace the edits
     * of others in between).
     *
     * @param deadline [System.nanoTime] by which the diff must be done
     * @return the splices (UTF-16 indices, applied in order) that turn [old] into [new], or null when the diff was not
     * done by [deadline]
     */
    fun diffForMerge(old: String, new: String, deadline: Long): List<TextSplice>? =
        compute(old, new, deadline, Int.MAX_VALUE, exact = true)

    /** @param exact null when out of time, instead of one splice over everything that changed */
    private fun compute(old: String, new: String, deadline: Long, maxSplices: Int, exact: Boolean): List<TextSplice>? {
        if (old == new) {
            return emptyList()
        }

        val a = old.codePoints().toArray()
        val b = new.codePoints().toArray()

        var prefix = 0
        while (prefix < a.size && prefix < b.size && a[prefix] == b[prefix]) {
            prefix++
        }
        var suffix = 0
        while (suffix < a.size - prefix && suffix < b.size - prefix &&
            a[a.size - 1 - suffix] == b[b.size - 1 - suffix]
        ) {
            suffix++
        }

        var start = prefix
        var bMid = b.copyOfRange(prefix, b.size - suffix)
        val byCharacter = if (exact) null else myers(a.copyOfRange(prefix, a.size - suffix), bMid, deadline)
        val hunks = byCharacter?.let(::mergeShortEqualities) ?: run {
            // whole lines: what is left must start and end at line boundaries, or a change on every line (an indent)
            // would leave a partial line at one end, and the line counts would differ
            while (start > 0 && a[start - 1] != '\n'.code) start--
            var end = suffix - 1
            while (end > 0 && a[a.size - end - 1] != '\n'.code) end--
            val lineSuffix = maxOf(end, 0)
            bMid = b.copyOfRange(start, b.size - lineSuffix)
            lineHunks(a.copyOfRange(start, a.size - lineSuffix), bMid, deadline)
        }

        val outOfTime = System.nanoTime() > deadline
        if (outOfTime && exact) return null
        val limited = if (hunks.size > 1 && outOfTime) {
            // out of time, so the splices are a mix of fine and coarse ones: Automerge takes far longer for many coarse
            // splices than for one (minutes against seconds on a rewritten big page), so it is one, as without a budget
            listOf(Hunk(hunks.first().aStart, hunks.last().aEnd, hunks.first().bStart, hunks.last().bEnd))
        } else {
            limitHunks(hunks, maxSplices)
        }

        // UTF-16 offset of every code point index in the old text
        val oldOffsets = IntArray(a.size + 1)
        for (i in a.indices) {
            oldOffsets[i + 1] = oldOffsets[i] + Character.charCount(a[i])
        }

        var delta = 0
        return limited.map { hunk ->
            val from = oldOffsets[start + hunk.aStart]
            val to = oldOffsets[start + hunk.aEnd]
            val insert = String(bMid, hunk.bStart, hunk.bEnd - hunk.bStart)
            TextSplice(
                index = from + delta,
                deleteCount = to - from,
                insert = insert,
            ).also {
                delta += insert.length - (to - from)
            }
        }
    }

    /**
     * A changed region: code points [aStart, aEnd) of the old text are replaced
     * with code points [bStart, bEnd) of the new text.
     */
    private data class Hunk(val aStart: Int, val aEnd: Int, val bStart: Int, val bEnd: Int) {
        val size: Int
            get() = maxOf(aEnd - aStart, bEnd - bStart)
    }

    /** @return at most [max] hunks: neighbours merged, with the text between them replaced by itself */
    private fun limitHunks(hunks: List<Hunk>, max: Int): List<Hunk> {
        if (hunks.size <= max) return hunks
        val firsts = mergeSmallest(hunks.size, { hunks[it].aStart }, { hunks[it].aEnd }, { hunks[it].bEnd - hunks[it].bStart }, max)
        return firsts.indices.map { group ->
            val first = hunks[firsts[group]]
            val last = hunks[(firsts.getOrNull(group + 1) ?: hunks.size) - 1]
            Hunk(first.aStart, last.aEnd, first.bStart, last.bEnd)
        }
    }

    /**
     * Merges neighbouring hunks when the unchanged text between them is not longer than
     * the changes on both sides (like the semantic cleanup of diff-match-patch).
     * This avoids splices that keep single matching characters inside replaced words.
     */
    private fun mergeShortEqualities(hunks: List<Hunk>): List<Hunk> {
        val result = ArrayList<Hunk>(hunks.size)
        hunks.forEach { hunk ->
            val previous = result.lastOrNull()
            if (previous != null) {
                val gap = hunk.aStart - previous.aEnd
                if (gap <= previous.size && gap <= hunk.size) {
                    result[result.size - 1] = Hunk(previous.aStart, hunk.aEnd, previous.bStart, hunk.bEnd)
                    return@forEach
                }
            }
            result.add(hunk)
        }
        return result
    }

    /**
     * The diff of whole lines, for a merge and for texts that differ too much for [myers] by character. Then each changed
     * block of lines is diffed by character: line by line when it has as many lines as before, otherwise as a whole where
     * that fits. The text that stayed the same stays out of the splices, so a rebase can tell it from the text that changed
     * (one splice over everything would replace text others edited meanwhile).
     */
    private fun lineHunks(a: IntArray, b: IntArray, deadline: Long): List<Hunk> {
        val aStarts = lineStarts(a)
        val bStarts = lineStarts(b)
        val ids = HashMap<String, Int>()
        fun lineIds(text: IntArray, starts: IntArray) = IntArray(starts.size - 1) { i ->
            ids.getOrPut(String(text, starts[i], starts[i + 1] - starts[i])) { ids.size }
        }
        val lines = ArrayList<Hunk>()
        lineBlocks(lineIds(a, aStarts), 0, aStarts.size - 1, lineIds(b, bStarts), 0, bStarts.size - 1, lines, deadline)
        val result = ArrayList<Hunk>()
        fun refine(aFrom: Int, aTo: Int, bFrom: Int, bTo: Int): Boolean {
            val most = minOf(aTo - aFrom, bTo - bFrom)
            var prefix = 0
            while (prefix < most && a[aFrom + prefix] == b[bFrom + prefix]) prefix++
            var suffix = 0
            while (suffix < most - prefix && a[aTo - 1 - suffix] == b[bTo - 1 - suffix]) suffix++
            val aStart = aFrom + prefix
            val bStart = bFrom + prefix
            if (aStart == aTo - suffix && bStart == bTo - suffix) return true
            val refined = myers(a.copyOfRange(aStart, aTo - suffix), b.copyOfRange(bStart, bTo - suffix), deadline)
                ?.let(::mergeShortEqualities) ?: return false
            refined.forEach { result.add(Hunk(aStart + it.aStart, aStart + it.aEnd, bStart + it.bStart, bStart + it.bEnd)) }
            return true
        }
        lines.forEach { block ->
            val aStart = aStarts[block.aStart]
            val aEnd = aStarts[block.aEnd]
            val bStart = bStarts[block.bStart]
            val bEnd = bStarts[block.bEnd]
            val count = block.aEnd - block.aStart
            if (count > 1 && count == block.bEnd - block.bStart) {
                // as many lines as before, each edited: diffed line by line
                for (line in 0 until count) {
                    val aLineStart = aStarts[block.aStart + line]
                    val aLineEnd = aStarts[block.aStart + line + 1]
                    val bLineStart = bStarts[block.bStart + line]
                    val bLineEnd = bStarts[block.bStart + line + 1]
                    if (!refine(aLineStart, aLineEnd, bLineStart, bLineEnd)) {
                        result.add(Hunk(aLineStart, aLineEnd, bLineStart, bLineEnd))
                    }
                }
            } else if (!refine(aStart, aEnd, bStart, bEnd)) {
                result.add(Hunk(aStart, aEnd, bStart, bEnd))
            }
        }
        return result
    }

    /**
     * Adds the changed blocks of lines [aFrom, aTo) of [a] against [bFrom, bTo) of [b] to [out], in order. [myers] has a
     * limit, so big pages with many changes are split at anchors first, as in the patience diff: lines that are in
     * both ranges exactly once, and in the same order. A range without anchors that still differs too much is one block.
     */
    private fun lineBlocks(
        a: IntArray, aFrom: Int, aTo: Int, b: IntArray, bFrom: Int, bTo: Int, out: MutableList<Hunk>, deadline: Long,
    ) {
        var aStart = aFrom
        var bStart = bFrom
        var aEnd = aTo
        var bEnd = bTo
        while (aStart < aEnd && bStart < bEnd && a[aStart] == b[bStart]) {
            aStart++
            bStart++
        }
        while (aEnd > aStart && bEnd > bStart && a[aEnd - 1] == b[bEnd - 1]) {
            aEnd--
            bEnd--
        }
        if (aStart == aEnd && bStart == bEnd) return
        myers(a.copyOfRange(aStart, aEnd), b.copyOfRange(bStart, bEnd), deadline)?.let { hunks ->
            hunks.forEach { out.add(Hunk(aStart + it.aStart, aStart + it.aEnd, bStart + it.bStart, bStart + it.bEnd)) }
            return
        }
        val anchors = uniqueCommonLines(a, aStart, aEnd, b, bStart, bEnd)
        if (anchors.isEmpty()) {
            out.add(Hunk(aStart, aEnd, bStart, bEnd))
            return
        }
        var aPrevious = aStart
        var bPrevious = bStart
        anchors.forEach { (aLine, bLine) ->
            lineBlocks(a, aPrevious, aLine, b, bPrevious, bLine, out, deadline)
            aPrevious = aLine + 1
            bPrevious = bLine + 1
        }
        lineBlocks(a, aPrevious, aEnd, b, bPrevious, bEnd, out, deadline)
    }

    /**
     * @return the longest list of pairs (line in [a], line in [b]) of lines that are in both ranges exactly once, in
     * ascending order on both sides
     */
    private fun uniqueCommonLines(a: IntArray, aFrom: Int, aTo: Int, b: IntArray, bFrom: Int, bTo: Int): List<Pair<Int, Int>> {
        val aCount = HashMap<Int, Int>()
        val aIndex = HashMap<Int, Int>()
        for (i in aFrom until aTo) {
            aCount[a[i]] = (aCount[a[i]] ?: 0) + 1
            aIndex[a[i]] = i
        }
        val bCount = HashMap<Int, Int>()
        for (i in bFrom until bTo) {
            bCount[b[i]] = (bCount[b[i]] ?: 0) + 1
        }
        // in the order of b, so the longest ascending run of their lines in a are the anchors
        val pairs = (bFrom until bTo)
            .filter { bCount[b[it]] == 1 && aCount[b[it]] == 1 }
            .map { aIndex.getValue(b[it]) to it }
        // patience sorting: tails[k] is the pair ending the best run of length k + 1
        val tails = ArrayList<Int>()
        val previous = IntArray(pairs.size) { -1 }
        pairs.forEachIndexed { i, (aLine, _) ->
            var low = 0
            var high = tails.size
            while (low < high) {
                val middle = (low + high) ushr 1
                if (pairs[tails[middle]].first < aLine) low = middle + 1 else high = middle
            }
            if (low > 0) previous[i] = tails[low - 1]
            if (low == tails.size) tails.add(i) else tails[low] = i
        }
        val result = ArrayList<Pair<Int, Int>>()
        var i = tails.lastOrNull() ?: return emptyList()
        while (i >= 0) {
            result.add(pairs[i])
            i = previous[i]
        }
        result.reverse()
        return result
    }

    /** @return the index of the first code point of each line, then the length of [text] */
    private fun lineStarts(text: IntArray): IntArray {
        val starts = ArrayList<Int>()
        starts.add(0)
        for (i in text.indices) {
            if (text[i] == '\n'.code && i + 1 < text.size) starts.add(i + 1)
        }
        starts.add(text.size)
        return starts.toIntArray()
    }

    /**
     * Myers' O((N+M)D) diff.
     *
     * @return the changed regions in ascending order, or null if the edit distance
     * exceeds [MAX_EDIT_DISTANCE] or the time is past [deadline] ([System.nanoTime])
     */
    private fun myers(a: IntArray, b: IntArray, deadline: Long): List<Hunk>? {
        val n = a.size
        val m = b.size
        if (n == 0 || m == 0) {
            return listOf(Hunk(0, n, 0, m))
        }

        val limit = minOf(n + m, MAX_EDIT_DISTANCE)
        if (abs(n - m) > limit) {
            // the edit distance is at least the difference in length
            return null
        }
        val offset = limit + 1
        val v = IntArray(2 * limit + 3)
        // trace[d] holds v[-d-1..d+1] as it was before step d
        val trace = ArrayList<IntArray>()

        for (d in 0..limit) {
            if (d % 32 == 0 && System.nanoTime() > deadline) return null
            trace.add(v.copyOfRange(offset - d - 1, offset + d + 2))
            var k = -d
            while (k <= d) {
                var x = if (k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])) {
                    v[offset + k + 1]
                } else {
                    v[offset + k - 1] + 1
                }
                var y = x - k
                while (x < n && y < m && a[x] == b[y]) {
                    x++
                    y++
                }
                v[offset + k] = x
                if (x >= n && y >= m) {
                    return backtrack(trace, n, m)
                }
                k += 2
            }
        }
        return null
    }

    private fun backtrack(trace: List<IntArray>, n: Int, m: Int): List<Hunk> {
        // edits from the end to the start: true = changed position, collected as ranges
        val hunks = ArrayList<Hunk>()
        var x = n
        var y = m

        // current hunk, built backwards
        var hunkAEnd = -1
        var hunkBEnd = -1

        fun closeHunk(aStart: Int, bStart: Int) {
            if (hunkAEnd >= 0) {
                hunks.add(Hunk(aStart, hunkAEnd, bStart, hunkBEnd))
                hunkAEnd = -1
                hunkBEnd = -1
            }
        }

        for (d in trace.size - 1 downTo 0) {
            val row = trace[d]
            // row index of k is k + d + 1
            fun vAt(k: Int) = row[k + d + 1]

            val k = x - y
            val prevK = if (k == -d || (k != d && vAt(k - 1) < vAt(k + 1))) k + 1 else k - 1
            val prevX = if (d == 0) 0 else vAt(prevK)
            val prevY = prevX - prevK

            // diagonal: equal elements
            if (x > prevX && y > prevY) {
                val snake = minOf(x - prevX, y - prevY)
                closeHunk(x, y)
                x -= snake
                y -= snake
            }

            if (d > 0) {
                // a single insertion or deletion from (prevX, prevY) to (x, y)
                if (hunkAEnd < 0) {
                    hunkAEnd = x
                    hunkBEnd = y
                }
                x = prevX
                y = prevY
            }
        }
        closeHunk(x, y)
        hunks.reverse()
        return hunks
    }
}
