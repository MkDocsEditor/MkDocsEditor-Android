package de.markusressel.mkdocsrestclient.sync.text

import timber.log.Timber

/**
 * Three-way merge of plain texts: moves the local edits (from [base] to [local])
 * onto [server], a text that was edited independently from the same [base].
 *
 * Used when the server started a new document lineage (a new epoch) and the client
 * still holds unsynced edits made against the old one.
 *
 * The web client has the same rules (`rebaseChanges` in rebase.ts), in the same functions, and the same test cases
 * (`rebaseCases.json`): change both together.
 *
 * - When the local text has all of [server] in it, in order, and no word that is gone there, it is the result: the server
 *   has an earlier version of it. So it is when [server] only has fewer lines than [base]. In both cases all that is
 *   gone there, also marks and blank lines, must be gone in the local text too, in the same place ([onTop]).
 * - A change that [server] has as well counts once. So does new text of which [server] has a part in the same place, or the
 *   other way round, unless the shorter one is only white space ([withoutKnown]).
 * - New text goes before what others inserted at the same place, and before what they put in the place of the text around
 *   it. But of two inserts, one that continues the word before it goes first, and one that continues in the word after it
 *   goes last ([goesFirst]). What replaces text stays behind what they inserted before that.
 * - When both replaced the same word, both versions of the word stay, apart by a space, or by a line break when one of them
 *   has one. So do several versions of others in one replacement ([replacedByBoth]).
 * - Only text of [base] is removed. What others inserted into it stays, after the new text. But a word or less goes with the
 *   text on both sides of it that is only removed: a deleted line leaves no corrected typo behind.
 * - A removed line stays as a whole, with the change of others, when a part of it would end up in another line: when the
 *   words around the change are in the new text (the line was moved, or the diff took a wrong one of several equal lines
 *   for the one that stayed), when others put more than a word into the line or left no word of it, and when several lines
 *   were replaced. A line that is there twice is better than a part of it in another line.
 * - Text for a line that others deleted, and text before a new line of others, ends with a line break. Nothing of others
 *   gets into a new word ([withoutChance]).
 * - Words of both that end up next to each other are kept apart, by a line break in a blank line, else by a space
 *   (`toSplices`). So is text that others typed into a blank line that is removed: it keeps its line, and so does the next one.
 *
 * Known limits, as nothing tells who typed what [server] has: the same edit of two people in the same place counts once.
 * That is right for a line in a list, but when both add an "I" to the tally "III", it becomes "IIII". And a short insert
 * that is a part of the other one's by chance is not there on its own: "e" here and "hello" there become "hello". Two
 * inserts in the same place that only have a part in common both stay as a whole: "one two" and "one three" become
 * "one two one three". And a line that was cut can be lost when the server got only that, and it was pasted one place away:
 * that looks like others had deleted the line next to it.
 *
 * @param serverDiff the diff from [base] to [server] ([diffForMerge]), if already known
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
    if (base == local) return emptyList()
    val mine = (diffForMerge(base, local, deadline) ?: return null).toChanges()
    val splices = onTop(base, local, server, deadline) ?: run {
        val others = (serverDiff ?: diffForMerge(base, server, deadline) ?: return null).toChanges()
        rebaseChanges(base, mine, others, server)
    }
    // merging only replaces text of the server by itself
    return splices.limitTo(maxSplices, server)
}

/**
 * How long the diffs of a rebase may take. It runs off the main thread, and a diff that gives up loses the difference
 * between the edits of both sides, so this is generous.
 */
const val REBASE_BUDGET_MS = 20_000L

/** The most an insert by others can be to go with the text around it that a change removes */
private const val MAX_FRAGMENT = 24

/** The most of a line on each side of a change that is searched for the next word */
private const val MAX_AROUND = 200

/** A change of the base text: the range is replaced with [insert]. All positions are those in the base text. */
private class Change(from: Int, to: Int, val insert: String) : TextRange(from, to) {
    val isInsert: Boolean
        get() = from == to
}

/** @receiver splices applied in order, ascending and not overlapping, as [diffForMerge] returns them */
private fun List<TextSplice>.toChanges(): List<Change> {
    var shift = 0
    return map { splice ->
        val from = splice.index - shift
        shift += splice.insert.length - splice.deleteCount
        Change(from, from + splice.deleteCount, splice.insert)
    }
}

/** @return whether this is a word or less: without white space, so no line break and no second word */
private fun String.isFragment() = isNotEmpty() && length <= MAX_FRAGMENT && none { it.isWhitespace() }

/**
 * @return the words of [range] in [base] with the word before them, and with the one after them, as pairs in the order of
 * the text: as far as [within] and the line have them
 */
private fun wordsAround(base: String, range: TextRange, within: TextRange): List<Pair<String, String>> {
    val last = base.substring(maxOf(within.from, range.from - MAX_AROUND), range.from).substringAfterLast('\n')
    val first = base.substring(range.to, maxOf(range.to, minOf(within.to, range.to + MAX_AROUND))).substringBefore('\n')
    val start = last.startOfWord()
    val end = first.endOfWord()
    val text = (last.substring(start) + base.substring(range) + first.substring(0, end)).trim()
    val before = last.substring(0, start)
    val after = first.substring(end)
    val previous = before.words().lastOrNull()?.let(before::substring)
    val next = after.words().firstOrNull()?.let(after::substring)
    if (text.isEmpty()) return if (previous != null && next != null) listOf(previous to next) else emptyList()
    if (previous == null && next == null) return listOf(text to "")
    return listOfNotNull(previous?.let { it to text }, next?.let { text to it })
}

/** @return whether this line has the first one of [words], and the other one somewhere after it */
private fun String.hasInOrder(words: Pair<String, String>): Boolean {
    val at = indexOf(words.first)
    return at >= 0 && indexOf(words.second, at + words.first.length) >= 0
}

/**
 * @return whether [theirs] goes before [mine], both inserted into [base] at [at]: only when it goes on with the word before
 * that place and [mine] does not, or [mine] starts the word after it and [theirs] does not. "6 Liter" and "65" become
 * "65 Liter".
 */
private fun goesFirst(base: String, at: Int, mine: String, theirs: String): Boolean {
    val isAfterWord = base.hasWordBefore(at)
    val isBeforeWord = base.hasWordAt(at)
    fun continues(text: String) = if (isAfterWord && text.hasWordAt()) 1 else 0
    fun leadsOn(text: String) = if (isBeforeWord && text.hasWordBefore()) 1 else 0
    return continues(theirs) + leadsOn(mine) > continues(mine) + leadsOn(theirs)
}

private fun isLineStart(base: String, index: Int) = index == 0 || base[index - 1] == '\n'

/** @return whether this change only puts lines between others */
private fun Change.isNewLine(base: String) = isInsert && insert.endsWith('\n') && isLineStart(base, from)

/** @return what keeps two versions of the same words apart, [first] right before [second] */
private fun separatorBetween(first: String, second: String): String = when {
    first.isEmpty() || second.isEmpty() || first.last().isWhitespace() || second.first().isWhitespace() -> ""
    '\n' in first || '\n' in second -> "\n"
    else -> " "
}

/** What a change does to the base text, the same for all changes with the same effect, see [effect] */
private data class Effect(val from: Int, val to: Int, val insert: String)

/**
 * A diff may put an inserted or a removed line one line break earlier or later, so the change is moved to the start of the
 * text as far as that makes no difference.
 */
private fun Change.effect(base: String): Effect {
    var from = from
    var to = to
    var start = 0
    var end = insert.length
    while (to > from && end > start && base[to - 1] == insert[end - 1]) {
        to--
        end--
    }
    while (to > from && end > start && base[from] == insert[start]) {
        from++
        start++
    }
    val insert = insert.substring(start, end)
    if (from == to) {
        var moved = 0
        while (insert.isNotEmpty() && from > 0 && base[from - 1] == insert[insert.length - 1 - moved % insert.length]) {
            from--
            moved++
        }
        return Effect(from, from, insert.rotated(-moved))
    }
    while (insert.isEmpty() && from > 0 && base[from - 1] == base[to - 1]) {
        from--
        to--
    }
    return Effect(from, to, insert)
}

/** @return this text with its first [by] characters at its end, or its last ones at its start */
private fun String.rotated(by: Int): String {
    if (isEmpty()) return this
    val cut = by.mod(length)
    return substring(cut) + substring(0, cut)
}

/**
 * @param isOthers whether [changes] are those of others. Words that only got something inserted, or that are gone, are only
 * in the result then.
 * @return the part of each of [words] that [changes] replace, by the index of the word. It takes the word as a whole, so it
 * does not depend on what a diff kept in it.
 */
private fun replacedParts(base: String, words: List<TextRange>, changes: List<Change>, isOthers: Boolean): Map<Int, TextRange> {
    val parts = LinkedHashMap<Int, TextRange>()
    var first = 0
    words.forEachIndexed { index, word ->
        while (first < changes.size && changes[first].to < word.from) first++
        // no change touches the word
        if (first == changes.size || changes[first].from > word.to) return@forEachIndexed
        val version = StringBuilder()
        var position = word.from
        var part = TextRange(word.to, word.from)
        var isWithin = true
        var i = first
        while (i < changes.size && changes[i].from <= word.to) {
            val change = changes[i++]
            when {
                // text inserted right before or after the word is a part of it as far as it is glued to it
                change.isInsert && change.from == word.from ->
                    version.append(change.insert, change.insert.startOfWord(), change.insert.length)
                change.isInsert && change.from == word.to -> {
                    version.append(base, position, change.from).append(change.insert, 0, change.insert.endOfWord())
                    position = change.from
                }
                change.from < word.to && change.to > word.from -> {
                    // what a change replaces as a whole has nothing that stayed
                    if (change !in word || change.length >= word.length) isWithin = false
                    version.append(base, position, maxOf(position, change.from)).append(change.insert)
                    position = minOf(change.to, word.to)
                    part = TextRange(minOf(part.from, maxOf(change.from, word.from)), position)
                }
            }
        }
        version.append(base, position, word.to)
        if (isWithin) part = changedPart(base, word, version)
        val isReplaced = part.from < part.to
        val isIn = if (isReplaced) version.isNotEmpty() || isOthers else isOthers && !version.contentEquals(base.substring(word))
        if (isIn) parts[index] = part
    }
    return parts
}

/** @return the part of [word] that is different in [version]: without the same end, then the same start */
private fun changedPart(base: String, word: TextRange, version: CharSequence): TextRange {
    var from = word.from
    var to = word.to
    var end = version.length
    while (to > from && end > 0 && base[to - 1] == version[end - 1]) {
        to--
        end--
    }
    while (from < to && from - word.from < end && base[from] == version[from - word.from]) from++
    return TextRange(from, to)
}

/**
 * The words that both replaced; [others] may also have removed them. A diff keeps the letters that two words share: with
 * "Birne" changed to "Kirsche" here and to "Banane" there, the letters would mix, and 10 changed to 15 and to 20 would be
 * 25. Changes apart from each other in a word do not count, like two corrected typos.
 */
private fun replacedByBoth(base: String, mine: List<Change>, others: List<Change>): List<TextRange> {
    if (mine.isEmpty() || others.isEmpty()) return emptyList()
    val words = base.words().toList()
    val theirs = replacedParts(base, words, others, isOthers = true)
    return replacedParts(base, words, mine, isOthers = false).mapNotNull { (index, part) ->
        val word = words[index]
        val other = theirs[index]
        if (other == null || other.from > part.to || part.from > other.to) return@mapNotNull null
        // what others only added to a word stays with it when that is a new word here
        val isNew = part.from == word.from && part.to == word.to
        word.takeIf { other.from < other.to || isNew }
    }
}

/** A change, and where its insert is in the text with all changes: [start, end) */
private class Placed(val change: Change, val start: Int, val end: Int) {
    val from get() = change.from
    val to get() = change.to
}

/**
 * [mine], where a new word has no letters that stayed in it by chance (less than half of it, or of the old word), if others
 * changed something there: their text would get into my word. "Saft" in place of "Milch" and "Brot" keeps the "t", and a new
 * line before "Brot" would come before it.
 */
private fun withoutChance(base: String, mine: List<Change>, others: List<Change>): List<Change> {
    if (mine.isEmpty() || others.isEmpty()) return mine
    val withMine = StringBuilder()
    var position = 0
    val placed = mine.mapTo(ArrayList()) { change ->
        withMine.append(base, position, change.from)
        val start = withMine.length
        withMine.append(change.insert)
        position = change.to
        Placed(change, start, withMine.length)
    }
    val text = withMine.append(base, position, base.length).toString()

    val result = ArrayList<Change>()
    var next = 0
    var firstOther = 0
    for (word in text.words()) {
        while (next < placed.size && placed[next].end < word.from) result += placed[next++].change
        if (next == placed.size) break
        var after = next
        while (after < placed.size && placed[after].start <= word.to) after++
        val near = placed.subList(next, after)
        // nothing of the old text is gone: it did not make room for a new word
        if (near.all { it.change.isInsert }) continue
        val olds = oldWordsByChance(base, near, word)
        if (olds.isEmpty()) continue
        // the one before can be a part of the last word already
        val one = near.first()
        val last = near.last()
        val from = one.from - maxOf(one.start - word.from, 0)
        val to = last.to + maxOf(word.to - last.end, 0)
        while (firstOther < others.size && others[firstOther].to < from) firstOther++
        var isTouched = false
        var i = firstOther
        while (i < others.size && others[i].from <= to) {
            val other = others[i++]
            // two that replaced the same word have their own rules
            if (other.isInsert || olds.none { other in it }) isTouched = true
        }
        if (!isTouched) continue
        val start = minOf(one.start, word.from)
        val end = maxOf(last.end, word.to)
        placed[after - 1] = Placed(Change(from, to, text.substring(start, end)), start, end)
        next = after - 1
    }
    for (i in next until placed.size) result += placed[i].change
    return result
}

/**
 * @return the old words of which little is in the new [word], with the changes [near] it; none when it is an old word that
 * only changed
 */
private fun oldWordsByChance(base: String, near: List<Placed>, word: TextRange): List<TextRange> {
    class Old(val range: TextRange, var stayed: Int)

    val olds = ArrayList<Old>()
    fun keep(from: Int, to: Int) {
        if (from >= to) return
        val range = TextRange(
            base.startOfWord(from, limit = maxOf(from - MAX_AROUND, 0)),
            base.endOfWord(to, limit = minOf(to + MAX_AROUND, base.length)),
        )
        val last = olds.lastOrNull()
        if (last?.range?.from == range.from) last.stayed += to - from else olds += Old(range, to - from)
    }

    var typed = 0
    near.forEachIndexed { i, change ->
        val before = near.getOrNull(i - 1)
        keep(before?.to ?: (change.from - maxOf(change.start - word.from, 0)), change.from)
        typed += minOf(change.end, word.to) - maxOf(change.start, word.from)
    }
    val last = near.last()
    keep(last.to, last.to + maxOf(word.to - last.end, 0))
    // when all of an old word is there, I only added to it
    val isChanged = olds.any { it.stayed == it.range.length || 2 * it.stayed >= maxOf(it.range.length, word.length) }
    return if (typed > 0 && !isChanged) olds.map { it.range } else emptyList()
}

/** @return these changes, where those that change one of [words] replace it as a whole */
private fun List<Change>.withWhole(base: String, words: List<TextRange>): List<Change> {
    if (words.isEmpty()) return this
    class Group(val from: Int, var to: Int, val changes: MutableList<Change>)

    val groups = ArrayList<Group>()
    var word = 0
    forEach { change ->
        var from = change.from
        var to = change.to
        while (word < words.size && words[word].to < change.from) word++
        var touched = word
        while (touched < words.size && words[touched].from <= change.to) {
            from = minOf(from, words[touched].from)
            to = maxOf(to, words[touched].to)
            touched++
        }
        val last = groups.lastOrNull()
        // an insert right behind removed text stays on its own: others may have changed that text
        if (last != null && from < last.to) {
            last.to = to
            last.changes += change
        } else {
            groups += Group(from, to, mutableListOf(change))
        }
    }
    return groups.map { group ->
        val insert = StringBuilder()
        var position = group.from
        group.changes.forEach { change ->
            insert.append(base, position, change.from).append(change.insert)
            position = change.to
        }
        Change(group.from, group.to, insert.append(base, position, group.to).toString())
    }
}

/**
 * The changes of [mine] that are in [others] too, as pairs of their indexes: the server can have a change whose
 * acknowledgement got lost. Anything less certain than the same effect is not one, so a change is rather there twice than
 * lost.
 */
private fun sameChanges(base: String, mine: List<Change>, others: List<Change>): Map<Int, Int> {
    val there = HashMap<Effect, ArrayDeque<Int>>()
    others.forEachIndexed { index, change -> there.getOrPut(change.effect(base)) { ArrayDeque() } += index }
    val pairs = HashMap<Int, Int>()
    // each one stands for one change only
    mine.forEachIndexed { index, change -> there[change.effect(base)]?.removeFirstOrNull()?.let { pairs[index] = it } }
    return pairs
}

/** An insert at [from], which could as well be, moved along equal text, anywhere up to [to] */
private class Insert(from: Int, to: Int, val insert: String) : TextRange(from, to) {
    /** @return what is inserted when it is moved to [at] */
    fun movedTo(at: Int) = insert.rotated(at - from)
}

/**
 * @return each of these changes that only inserts something, null for the others. It can be moved up to the next change on
 * both sides, not past it.
 */
private fun List<Change>.toInserts(base: String): List<Insert?> = mapIndexed { i, change ->
    val (first, end, insert) = change.effect(base)
    if (first != end || insert.isEmpty()) return@mapIndexed null
    var last = first
    while (last < base.length && base[last] == insert[(last - first) % insert.length]) last++
    val from = maxOf(first, getOrNull(i - 1)?.to ?: 0)
    val to = minOf(last, getOrNull(i + 1)?.from ?: base.length)
    Insert(from, to, insert.rotated(from - first))
}

/**
 * The splices from [server] to [local] when the server has an earlier version of the local text: all that is gone there is gone
 * here too, in the same place ([isGoneInBoth]), and it has nothing that is not here. So nothing can get lost. Null when that is
 * not so, or not certain.
 *
 * Known limits with equal lines next to each other, as nothing tells which one of them somebody changed:
 * - I replace a word in several of them, and the server has a part of that: one can get lost, and another one be there twice.
 * - The server has my deletion of one of two, and others removed the blank line below: both can be gone.
 * - Trailing spaces or an indent that others removed in one of two can come back, also with a blank line between the two.
 *
 * And one with a new line: the server has that I took a mark or an indent out of a line, and I typed a new line with the same one
 * next to it. A mark, the indent or a last digit of the new line can get lost.
 */
private fun onTop(base: String, local: String, server: String, deadline: Long): List<TextSplice>? {
    fun count(text: String) = text.words().map(text::substring).groupingBy { it }.eachCount()
    val there = count(server)
    val own = count(local)
    // a word that is gone there, and still here
    if (count(base).any { (word, count) -> (there[word] ?: 0).let { it < count && (own[word] ?: 0) > it } }) return null
    val onlyAdded = onlyInserts(server, local)
    if (onlyAdded == null && !base.lines().hasInOrder(server.lines())) return null
    if (!isGoneInBoth(Page(base), Page(local), Page(server), deadline)) return null
    // when the server only has fewer lines than the base, a diff can cut my edits together with that deletion, in another way
    // than the deletion alone
    return onlyAdded?.toSplices(server, local) ?: diffForMerge(server, local, deadline)
}

/** @return whether all of [part] are in this list, in the same order */
private fun List<String>.hasInOrder(part: List<String>): Boolean {
    var found = 0
    forEach { if (found < part.size && it == part[found]) found++ }
    return found == part.size
}

/** The [lines] of a text that are not blank, and how many blank ones are in front of each, and at the end */
private class Page(text: String) {
    val lines: List<String>
    val blanks: IntArray

    init {
        val all = text.linesWithBreaks()
        lines = all.filter { it.isNotBlank() }
        blanks = IntArray(lines.size + 1)
        var line = 0
        all.forEach { if (it.isBlank()) blanks[line]++ else line++ }
    }

    /** @return the parts of this page that differ in [other], in lines that are not blank, or null when out of time */
    fun hunksTo(other: Page, deadline: Long) = lineHunks(lines.joinToString(""), other.lines.joinToString(""), deadline)
}

/**
 * @return whether all that others took away is gone here too, also marks, indents and blank lines: each line of [base] that is
 * not in [server] is not in [local] either, and where others changed a line, no part that they took out of it is here
 */
private fun isGoneInBoth(base: Page, local: Page, server: Page, deadline: Long): Boolean {
    val mine = base.hunksTo(local, deadline) ?: return false
    val theirs = base.hunksTo(server, deadline) ?: return false
    val isGone = BooleanArray(base.lines.size)
    mine.forEach { isGone.fill(true, it.oldFrom, it.oldTo) }
    /**
     * Whether this line is gone here, or an equal one next to it, as a diff can take any of them. Each counts for one change of
     * others.
     */
    fun takeGone(line: Int): Boolean {
        var at = line
        while (at > 0 && base.lines[at - 1] == base.lines[line]) at--
        while (at < base.lines.size && base.lines[at] == base.lines[line]) {
            if (isGone[at]) {
                isGone[at] = false
                return true
            }
            at++
        }
        return false
    }
    /**
     * Whether these lines are gone here, as one block, which a diff can also take one or more lines earlier or later. By single
     * lines, a line that is still here could count as gone.
     */
    fun takeBlockGone(oldFrom: Int, oldTo: Int): Boolean {
        fun take(from: Int, to: Int): Boolean {
            if ((from until to).any { !isGone[it] }) return false
            isGone.fill(false, from, to)
            return true
        }
        var from = oldFrom
        var to = oldTo
        while (from > 0 && base.lines[from - 1] == base.lines[to - 1]) {
            from--
            to--
        }
        var isFound = take(from, to)
        while (!isFound && to < base.lines.size && base.lines[from] == base.lines[to]) isFound = take(++from, ++to)
        return isFound
    }
    return theirs.all { hunk ->
        if (System.nanoTime() > deadline) return false
        val isDeletion = hunk.newFrom == hunk.newTo
        (isDeletion && takeBlockGone(hunk.oldFrom, hunk.oldTo) || (hunk.oldFrom until hunk.oldTo).all(::takeGone)) &&
            (isDeletion || isPartGoneInBoth(base, local, server, hunk, mine, theirs))
    } && areBlanksGoneInBoth(base, local, server, base.placesWith(mine), base.placesWith(theirs))
}

/** @return how many lines these changes add up to [line] of the base, where none of them is */
private fun List<Hunk>.shiftAt(line: Int) = filter { it.oldTo <= line }.sumOf { (it.newTo - it.newFrom) - (it.oldTo - it.oldFrom) }

/** @return whether nothing that others took out of the lines of [hunk], one of [theirs], is in these lines here */
private fun isPartGoneInBoth(base: Page, local: Page, server: Page, hunk: Hunk, mine: List<Hunk>, theirs: List<Hunk>): Boolean {
    // up to where no change of either side crosses the edge
    var from = hunk.oldFrom
    var to = hunk.oldTo
    do {
        val length = to - from
        (mine + theirs).filter { it.oldFrom <= to && it.oldTo >= from }.forEach {
            from = minOf(from, it.oldFrom)
            to = maxOf(to, it.oldTo)
        }
    } while (to - from > length)
    fun count(lines: List<String>) = lines.flatMap { it.parts() }.groupingBy { it }.eachCount()
    fun Page.changedBy(hunks: List<Hunk>) = lines.subList(from + hunks.filter { it.oldTo < from }.shiftAt(from), to + hunks.shiftAt(to))
    val before = count(base.lines.subList(from, to))
    val there = count(server.changedBy(theirs))
    // a word that is new there is here as well, or the local text would not be compared: then it is my own edit. Unless a word
    // of the base is left there: then others can have taken something away next to it
    val isLeft = before.keys.any { it.hasWordAt() && it in there }
    if (!isLeft && there.any { (part, count) -> part.hasWordAt() && count > (before[part] ?: 0) }) return true
    val own = count(local.changedBy(mine))
    return before.all { (part, count) -> (there[part] ?: 0).let { it >= count || (own[part] ?: 0) <= it } }
}

/** @return the indent of this line, its words, and each mark; spaces between them do not count */
private fun String.parts(): List<String> = listOf(takeWhile { it.isWhitespace() }).filter { it.isNotEmpty() } + tokens().filter { it.isNotBlank() }

/** @return for each line of this page where it is in the text with [hunks], -1 when it is gone, then the number of lines there */
private fun Page.placesWith(hunks: List<Hunk>): IntArray {
    val places = IntArray(lines.size + 1)
    var line = 0
    var shift = 0
    hunks.forEach { hunk ->
        while (line < hunk.oldFrom) places[line] = line++ + shift
        while (line < hunk.oldTo) places[line++] = -1
        shift = hunk.newTo - hunk.oldTo
    }
    while (line <= lines.size) places[line] = line++ + shift
    return places
}

/**
 * Whether the blank lines that others took away are gone here too: as many of them, between each two lines that are still in all
 * texts. One next to a line that others deleted or changed does not count, as it may be here because I added one in that place.
 *
 * @param here where the lines of [base] are in [local]
 * @param there where they are in [server]
 */
private fun areBlanksGoneInBoth(base: Page, local: Page, server: Page, here: IntArray, there: IntArray): Boolean {
    var before = 0
    var gone = 0
    var localFrom = 0
    for (line in here.indices) {
        before += base.blanks[line]
        val thereFrom = if (line == 0) 0 else there[line - 1] + 1
        val isNextToLast = there[line] >= 0 && (line == 0 || there[line - 1] >= 0)
        if (isNextToLast) gone += maxOf(base.blanks[line] - (thereFrom..there[line]).sumOf { server.blanks[it] }, 0)
        if (here[line] < 0 || there[line] < 0) continue
        val own = (localFrom..here[line]).sumOf { local.blanks[it] }
        if (gone > 0 && own > before - gone) return false
        before = 0
        gone = 0
        localFrom = here[line] + 1
    }
    return true
}

/**
 * What an insert of mine and one of others in the same place have in common
 *
 * @param before what is only in mine, in front of [part]
 * @param after the same behind it
 */
private class Common(val at: Int, val part: String, val before: String, val after: String)

/**
 * Compares the inserts in all places where both can be, and takes the first where it fits. Not inside an emoji: there, both
 * have halves of others at their ends, which can be equal by chance.
 */
private fun commonInsert(base: String, mine: Insert, theirs: Insert): Common? {
    val isMineShorter = mine.insert.length < theirs.insert.length
    // white space alone does not tell that it is the same text
    if ((if (isMineShorter) mine else theirs).insert.isBlank()) return null
    for (at in maxOf(mine.from, theirs.from)..minOf(mine.to, theirs.to)) {
        if (at in 1 until base.length && base[at - 1].isHighSurrogate() && base[at].isLowSurrogate()) continue
        val own = mine.movedTo(at)
        val part = theirs.movedTo(at)
        // letters that go on with a word are no part of text next to it: "die" to "dier" and "die gern"
        if (goesFirst(base, at, own, part) || isMineShorter && goesFirst(base, at, part, own)) continue
        if (own in part) return Common(at, part, before = "", after = "")
        val start = own.indexOf(part)
        if (start >= 0) return Common(at, part, own.substring(0, start), own.substring(start + part.length))
    }
    return null
}

/** What [withoutKnown] leaves of a rebase */
private class Unknown(val base: String, val mine: List<Change>, val others: List<Change>)

/**
 * Counts what [mine] and [others] have in common as a part of the base: a change that is in both, and an insert that is a
 * part of the other one's insert in the same place. The server got one part of the text before the connection broke, so
 * only what is around it is new. Everything the server has stays, and what someone deleted from its part meanwhile comes
 * back.
 */
private fun withoutKnown(base: String, mine: List<Change>, others: List<Change>): Unknown {
    val same = sameChanges(base, mine, others)
    val known = same.values.toSet()
    val missing = mine.filterIndexed { i, _ -> i !in same }
    val theirs = others.toInserts(base)

    val newBase = StringBuilder()
    val newMine = ArrayList<Change>()
    val newOthers = ArrayList<Change>()
    var position = 0
    var shift = 0
    var next = 0
    var first = 0
    fun Change.shifted() = Change(from + shift, to + shift, insert)

    missing.toInserts(base).forEachIndexed { i, insert ->
        if (insert == null) {
            newMine += missing[i].shifted()
            return@forEachIndexed
        }
        while (first < others.size && others[first].to < insert.from && (theirs[first]?.to ?: 0) < insert.from) first++
        for (j in maxOf(first, next) until others.size) {
            if ((theirs[j] ?: others[j]).from > insert.to) break
            val common = theirs[j]?.takeIf { j !in known }?.let { commonInsert(base, insert, it) } ?: continue
            for (before in next until j) newOthers += others[before].shifted()
            next = j + 1
            newBase.append(base, position, common.at).append(common.part)
            position = common.at
            val start = common.at + shift
            val end = start + common.part.length
            if (common.before.isNotEmpty()) newMine += Change(start, start, common.before)
            if (common.after.isNotEmpty()) newMine += Change(end, end, common.after)
            shift += common.part.length
            return@forEachIndexed
        }
        newMine += missing[i].shifted()
    }
    for (j in next until others.size) newOthers += others[j].shifted()
    return Unknown(newBase.append(base, position, base.length).toString(), newMine, newOthers)
}

/** @return the splices that apply [unsynced] to [server], the text with [theirs], both changes of [synced], see [rebaseSplices] */
private fun rebaseChanges(synced: String, unsynced: List<Change>, theirs: List<Change>, server: String): List<TextSplice> {
    val unknown = withoutKnown(synced, unsynced, theirs)
    val mine = withoutChance(unknown.base, unknown.mine, unknown.others)
    val words = replacedByBoth(unknown.base, mine, unknown.others)
    return ChangeRebase(
        base = unknown.base,
        others = unknown.others.withWhole(unknown.base, words),
        words = words,
        typedLines = unsynced.flatMap { it.insert.split('\n') }.filter { it.isNotEmpty() },
    ).rebase(mine.withWhole(unknown.base, words), server)
}

/**
 * Applies changes of [base] to the text with the changes of [others]
 *
 * @param words the words that both replaced: no change has only a part of one
 * @param typedLines the lines that the changes to apply insert
 */
private class ChangeRebase(
    private val base: String,
    private val others: List<Change>,
    private val words: List<TextRange>,
    private val typedLines: List<String>,
) {
    /** What is left of a removed text in the text of the server, and what keeps the versions around it apart */
    private class Removed(val at: Int, val length: Int, val insert: String)

    /** How far the changes before each one of [others] move the text */
    private val shifts = IntArray(others.size + 1).also { shifts ->
        others.forEachIndexed { i, change -> shifts[i + 1] = shifts[i] + change.insert.length - change.length }
    }

    /** Text of the server that is replaced, by a change with the characters [before] and [after] around it in the text of this device */
    private class Replaced(val at: Int, val length: Int, val insert: String, val before: Char?, val after: Char?)

    private val result = ArrayList<Replaced>()

    fun rebase(changes: List<Change>, server: String): List<TextSplice> {
        var first = 0
        val local = StringBuilder()
        var position = 0
        changes.forEachIndexed { index, change ->
            // the first one that is not entirely before: only an insert right there is not when this is one, or when it is a
            // part of a removed line
            while (first < others.size) {
                val other = others[first]
                if (other.to > change.from || (other.from == change.from && change.isInsert)) break
                if (isInFront(change, other)) break
                first++
            }
            val next = changes.getOrNull(index + 1)
            local.append(base, position, change.from)
            position = change.to
            val after = base.getOrNull(change.to)?.takeIf { next?.from != change.to || next.insert.isEmpty() } ?: next?.insert?.first()
            rebase(change, next, first, before = local.lastOrNull(), after = after)
            local.append(change.insert)
        }
        return toSplices(server)
    }

    /**
     * Keeps words apart that are next to each other now, but in the text of neither side: two people typed in the same place,
     * or one typed where the other one removed something. A line break where one was in the text of this device (both typed into
     * the same blank line), else a space. Text of one side alone always has the neighbours it has there, so it stays as it is.
     * And what starts a line on both sides still does, also a mark like that of a list, behind a removed blank line.
     */
    private fun toSplices(server: String): List<TextSplice> {
        val splices = ArrayList<TextSplice>()
        var shift = 0
        var position = 0
        var last: Char? = null
        result.forEachIndexed { index, replaced ->
            if (replaced.at > position) last = server[replaced.at - 1]
            position = replaced.at + replaced.length
            var insert = replaced.insert
            val next = charBehind(index, server)
            // the text around the replaced one can go on with a word in it: then they are parts of the same word
            val isBegun = server.getOrNull(replaced.at).isInWord()
            val goesOn = server.getOrNull(position - 1).isInWord()
            if (insert.isEmpty()) {
                val isOneWord = replaced.before.isInWord() && replaced.after.isInWord() || isBegun && goesOn
                // it starts a line in the texts of both sides
                val startsLine = replaced.before == '\n' && server.getOrNull(position - 1) == '\n'
                if (startsLine && last != null && last != '\n' && next != null && next != '\n') {
                    insert = "\n"
                } else if (last.isInWord() && next.isInWord() && !isOneWord) {
                    insert = if (server.indexOf('\n', replaced.at) in replaced.at until position) "\n" else " "
                }
            } else {
                if (insert.last().isInWord() && next.isInWord() && !replaced.after.isInWord() && !goesOn) insert += separatorFor(replaced.after)
                if (last.isInWord() && insert.first().isInWord() && !replaced.before.isInWord() && !isBegun) insert = separatorFor(replaced.before) + insert
            }
            if (insert.isNotEmpty()) last = insert.last()
            splices += TextSplice(replaced.at + shift, replaced.length, insert)
            shift += insert.length - replaced.length
        }
        return splices
    }

    private fun separatorFor(neighbour: Char?) = if (neighbour == null || neighbour == '\n') "\n" else " "

    private fun Char?.isInWord() = this != null && isWordCharacter(code)

    /** @return the character that comes behind the one of [result] at [index] */
    private fun charBehind(index: Int, server: String): Char? {
        var position = result[index].at + result[index].length
        for (i in index + 1 until result.size) {
            if (result[i].at > position) break
            result[i].insert.firstOrNull()?.let { return it }
            position += result[i].length
        }
        return server.getOrNull(position)
    }

    /**
     * @param next the change after [change]
     * @param first the index of the first one of [others] that is not entirely before [change]
     * @param before the character in front of it in the text of this device
     * @param after the character behind it there
     */
    private fun rebase(change: Change, next: Change?, first: Int, before: Char?, after: Char?) {
        val firstOther = others.getOrNull(first)
        val at = minOf(change.from, firstOther?.from ?: change.from) + shifts[if (isBehind(change, firstOther)) first + 1 else first]

        val hasVersions = words.hasOneIn(change)
        var insert = change.insert
        val removed = ArrayList<Removed>()
        // the version that the next one comes to stand behind
        var version = change.insert
        var isVersionMine = true
        var position = change.from
        // the end of the last removed line that stays, as others changed it
        var kept = 0
        var i = first
        while (i < others.size && others[i].from < change.to) {
            val index = i++
            val other = others[index]
            if (other.from < kept) {
                // it can take the line break with it: then the next line belongs to the kept one
                if (other.to >= kept) kept = minOf(change.to, lineOf(other).to)
                position = maxOf(kept, other.to)
                continue
            }
            val line = lineOf(other)
            val isLineGone = change.insert.isEmpty() && isWhole(change, line)
            val isEnclosed = change.insert.isEmpty() && (isLineGone || other.from > change.from) && other.to < change.to
            val start = position + shifts[index]
            val isNewLine = other.isNewLine(base)
            if (other in change && !isNewLine && (isTypedAgain(other, change) || isRewritten(change, line, index))) {
                val lineStart = maxOf(position, line.from)
                if (insert.isNotEmpty() && isVersionMine && !insert.endsWith('\n')) insert += '\n'
                if (lineStart > position) removed += Removed(start, lineStart - position, "")
                kept = minOf(change.to, line.to)
                position = kept
                version = "\n"
                isVersionMine = false
                continue
            }
            if (isEnclosed && other.insert.isFragment()) {
                Timber.i("Rebase drops an insert of others of ${other.insert.length} characters inside a local deletion")
                removed += Removed(start, other.from - position + other.insert.length, "")
            } else {
                val between = if (hasVersions) separatorBetween(version, other.insert) else ""
                if (isVersionMine) {
                    insert += when {
                        between.isNotEmpty() -> between
                        isNewLine && insert.isNotEmpty() && !insert.endsWith('\n') -> "\n"
                        other.from > change.from && !base.hasWordBefore(other.from) &&
                            insert.hasWordBefore() && other.insert.hasWordAt() -> " "
                        else -> ""
                    }
                }
                if (other.from > position) removed += Removed(start, other.from - position, if (isVersionMine) "" else between)
                if (other.insert.isNotEmpty()) {
                    version = other.insert
                    isVersionMine = false
                }
            }
            position = other.to
        }
        if (position < change.to) removed += Removed(position + shifts[i], change.to - position, "")

        if (insert.isNotEmpty() && !insert.endsWith('\n') && needsLineBreak(change, next, i)) insert += '\n'
        val length = removed.firstOrNull()?.takeIf { it.at == at }?.length ?: 0
        if (length > 0 || insert.isNotEmpty()) result += Replaced(at, length, insert, before, after)
        val inFront = change.insert.lastOrNull() ?: before
        for (rest in if (length > 0) removed.drop(1) else removed) result += Replaced(rest.at, rest.length, rest.insert, inFront, after)
    }

    /** @return whether [change] goes behind [other], which is in the same place */
    private fun isBehind(change: Change, other: Change?): Boolean {
        if (other == null || !change.isInsert || !other.isInsert || other.from != change.from) return false
        // words in front of a line stay there, behind a new line of others
        return (other.isNewLine(base) && '\n' !in change.insert) || goesFirst(base, change.from, change.insert, other.insert)
    }

    /**
     * Text for a line that others removed does not run into the next line, nor into a new one
     *
     * @param following the index of the first one of [others] behind [change]
     */
    private fun needsLineBreak(change: Change, next: Change?, following: Int): Boolean {
        val other = others.getOrNull(following)
        if (!change.isInsert && other?.from == change.to && other.isNewLine(base)) return true
        val isLast = next == null || base.indexOf('\n', change.to) in change.to until next.from
        return isLast && (removesLineAt(change.to, others.getOrNull(following - 1)) || removesLineAt(change.to, other))
    }

    /** @return whether [other] removes whole lines, with the line break of the one that has [at] */
    private fun removesLineAt(at: Int, other: Change?) = other != null && other.insert.isEmpty() &&
        other.from <= at && at < other.to && base[other.to - 1] == '\n' && isLineStart(base, other.from)

    private fun lineOf(range: TextRange) = TextRange(
        from = if (range.from > 0) base.lastIndexOf('\n', range.from - 1) + 1 else 0,
        to = base.indexOf('\n', range.to).let { if (it < 0) base.length else it + 1 },
    )

    /** @return whether [change] removes all of [line], or all but the line break when it replaces several */
    private fun isWhole(change: Change, line: TextRange): Boolean {
        if (line.length == 0 || base[line.to - 1] != '\n') return false
        if (base.substring(line).isBlank() && (line.length > 1 || change.insert.isNotEmpty())) return false
        val isReplaced = change.insert.isNotEmpty() && base.indexOf('\n', change.from) in change.from until change.to
        return (if (isReplaced) TextRange(line.from, line.to - 1) else line) in change
    }

    /** @return whether [other] stands in front of a line, in this line, that [change] removes */
    private fun isInFront(change: Change, other: Change) = other.isInsert && other.from == change.from &&
        !other.insert.endsWith('\n') && isLineStart(base, other.from) && isWhole(change, lineOf(other))

    private fun isTypedAgain(range: TextRange, within: TextRange) =
        wordsAround(base, range, within).any { words -> typedLines.any { it.hasInOrder(words) } }

    /**
     * @return whether [change] removes the whole [line] of the one of [others] at [index], and others wrote something there
     * that is more than a changed word: more words, or a line without a word of the old one. When [change] puts something in
     * place of several lines, any text of others is.
     */
    private fun isRewritten(change: Change, line: TextRange, index: Int): Boolean {
        if (!isWhole(change, line)) return false
        var i = index
        while (i > 0 && others[i - 1].from >= line.from) i--
        val written = StringBuilder()
        var position = line.from
        var hasText = false
        var hasWords = false
        while (i < others.size && others[i].from < line.to) {
            val other = others[i++]
            if (other.isNewLine(base)) continue
            if (other.insert.isNotBlank()) hasText = true
            if (other.insert.isNotEmpty() && !other.insert.isFragment()) hasWords = true
            written.append(base, position, maxOf(position, other.from)).append(other.insert)
            position = other.to
        }
        if (!hasText) return false
        if (change.insert.isNotEmpty() || hasWords) return true
        if (position < line.to) written.append(base, position, line.to)
        val now = written.toString().let { text -> text.words().mapTo(HashSet(), text::substring) }
        return base.substring(line).let { text -> text.words().none { text.substring(it) in now } }
    }

    /** @receiver ascending words. @return whether one of them is in [change] */
    private fun List<TextRange>.hasOneIn(change: Change): Boolean {
        val found = binarySearch { it.from.compareTo(change.from) }
        return getOrNull(if (found < 0) -found - 1 else found)?.let { it.to <= change.to } == true
    }
}
