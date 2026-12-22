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
 * replaced range never takes the edits of other people with it. Three exceptions:
 *
 * - an edit both made the same way is applied once, and so is the part of an insert that both have, see [withoutKnown];
 * - where both replaced the same words, whole words of both versions stay, the local one first, see [replacedByBoth]
 *   and [separatorBetween];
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
    val allLocalHunks = (TextDiff.diffForMerge(base, local, deadline) ?: return null).toBaseHunks()
    if (allLocalHunks.isEmpty()) {
        return emptyList()
    }
    val allServerHunks = (serverDiff ?: TextDiff.diffForMerge(base, server, deadline) ?: return null).toBaseHunks()
    val unknown = withoutKnown(base, allLocalHunks, allServerHunks)
    val words = replacedByBoth(unknown.base, unknown.local, unknown.server)
    val localHunks = unknown.local.withWhole(words, unknown.base)
    val serverHunks = unknown.server.withWhole(words, unknown.base)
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
        var i = firstHunkAt(serverHunks, hunk)
        // where the local insert goes, like transformIndex: in front of what the server inserted at the same place,
        // and at the start of what the server replaced around it. What replaces text stays at that text, behind what the
        // server inserted in front of it
        val first = serverHunks.getOrNull(i)
        val insertAt = if (first != null && first.start < hunk.start) first.start + shift[i] else hunk.start + shift[i]

        // the versions of others of the words this hunk replaces are kept apart from it, and from each other
        val apart = words.hasOneIn(hunk)
        val next = if (apart) serverHunks.firstInsertIn(hunk, from = i) else ""
        val insert = hunk.insert + separatorBetween(hunk.insert, next)
        var previous = ""

        // the text of the replaced base range that is still in the server text, as (server index, length)
        val deletes = ArrayList<IntArray>()
        val separators = ArrayList<String>()
        var position = hunk.start
        while (i < serverHunks.size && serverHunks[i].start < hunk.end) {
            val server = serverHunks[i]
            val separator = if (apart) separatorBetween(previous, server.insert) else ""
            if (server.insert.isNotEmpty()) previous = server.insert
            // only a pure deletion: a replacement keeps what the server changed in it, like a number it corrected
            val enclosed = hunk.insert.isEmpty() && server.start > hunk.start && server.end < hunk.end
            if (enclosed && server.insert.isFragment()) {
                // removed with the text around it, see above
                Timber.i("Rebase drops a server insert of ${server.insert.length} characters inside a local deletion")
                deletes.add(intArrayOf(position + shift[i], server.start - position + server.insert.length))
                separators.add("")
            } else if (server.start > position) {
                deletes.add(intArrayOf(position + shift[i], server.start - position))
                separators.add(separator)
            }
            position = maxOf(position, server.end)
            i++
        }
        if (position < hunk.end) {
            deletes.add(intArrayOf(position + shift[i], hunk.end - position))
            separators.add("")
        }

        val firstDelete = deletes.firstOrNull()
        val inOne = firstDelete != null && firstDelete[0] == insertAt
        if (inOne) emit(insertAt, firstDelete[1], insert) else if (insert.isNotEmpty()) emit(insertAt, 0, insert)
        for (index in (if (inOne) 1 else 0) until deletes.size) emit(deletes[index][0], deletes[index][1], separators[index])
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

/** @return what stands first of the inserts in the text [hunk] deletes, empty when there is none */
private fun List<BaseHunk>.firstInsertIn(hunk: BaseHunk, from: Int): String {
    var i = from
    while (i < size && this[i].start < hunk.end) if (this[i].insert.isNotEmpty()) return this[i].insert else i++
    return ""
}

/**
 * What keeps two versions of the same words apart, [first] and the [second] behind it. Without it, "pear" as "cherry" and
 * as "banana" would become one word.
 */
private fun separatorBetween(first: String, second: String): String = when {
    first.isEmpty() || second.isEmpty() || first.last().isWhitespace() || second.first().isWhitespace() -> ""
    '\n' in first || '\n' in second -> "\n"
    else -> " "
}

/** A range [from, to) of the base text */
private class Span(val from: Int, val to: Int)

/** letters and digits by Unicode, and marks that combine with them: everything else separates words. As in the web client. */
private val WORDS = Regex("[\\p{L}\\p{Nd}\\p{M}]+")
private val WORD_CHARACTER = Regex("[\\p{L}\\p{Nd}\\p{M}]")

/** @return the letters and digits this text starts with */
private fun String.wordAtStart(): String = WORDS.find(this)?.takeIf { it.range.first == 0 }?.value.orEmpty()

/** @return the letters and digits this text ends with. Not a regex for the end: that takes quadratic time for a long word. */
private fun String.wordAtEnd(): String {
    var start = length
    while (start > 0) {
        val before = offsetByCodePoints(start, -1)
        if (!WORD_CHARACTER.matches(substring(before, start))) break
        start = before
    }
    return substring(start)
}

/**
 * The words of the base text both sides replaced. The diffs compare characters, so they keep the letters two words share:
 * "Birne" as "Kirsche" and as "Banane" would become "Kanasche", and 10 as 11 and as 12 would become 112. Changes at
 * different places of a word do not count, like two corrected typos: they merge.
 *
 * A word the server deleted counts too: what the user made of it stays whole, instead of the letters that are new in it.
 * One the user deleted does not: small edits of others in it go with the text around them.
 */
private fun replacedByBoth(base: String, local: List<BaseHunk>, server: List<BaseHunk>): List<Span> {
    if (local.isEmpty() || server.isEmpty()) return emptyList()
    val words = WORDS.findAll(base).map { Span(it.range.first, it.range.last + 1) }.toList()
    val theirs = replacedParts(base, words, server, withGone = true)
    return replacedParts(base, words, local, withGone = false).mapNotNull { (index, mine) ->
        words[index].takeIf { theirs[index]?.let { it.from <= mine.to && mine.from <= it.to } == true }
    }
}

/**
 * The part of each of [words] that [hunks] replace, by the index of the word. Words that only got something inserted at one
 * place are not in it, and those that are gone only [withGone].
 */
private fun replacedParts(base: String, words: List<Span>, hunks: List<BaseHunk>, withGone: Boolean): Map<Int, Span> {
    val parts = LinkedHashMap<Int, Span>()
    var first = 0
    words.forEachIndexed { index, word ->
        while (first < hunks.size && hunks[first].end < word.from) first++
        val version = StringBuilder()
        var position = word.from
        var from = word.to
        var to = word.from
        var within = true
        var i = first
        while (i < hunks.size && hunks[i].start <= word.to) {
            val hunk = hunks[i++]
            when {
                // text inserted right in front of or behind the word is a part of it as far as it is glued to it
                hunk.start == hunk.end && hunk.start == word.from -> version.append(hunk.insert.wordAtEnd())
                hunk.start == hunk.end && hunk.start == word.to -> {
                    version.append(base, position, word.to).append(hunk.insert.wordAtStart())
                    position = word.to
                }
                hunk.start < word.to && hunk.end > word.from -> {
                    if (hunk.start < word.from || hunk.end > word.to) within = false
                    version.append(base, position, maxOf(position, hunk.start)).append(hunk.insert)
                    position = minOf(hunk.end, word.to)
                    from = minOf(from, maxOf(hunk.start, word.from))
                    to = position
                }
            }
        }
        // no hunk touches the word
        if (i == first) return@forEachIndexed
        version.append(base, position, word.to)
        // as a whole, so it does not depend on what a diff kept in the word
        val part = if (within) BaseHunk(word.from, word.to, version.toString()).changedPart(base) else Span(from, to)
        if ((withGone || version.isNotEmpty()) && part.from < part.to) parts[index] = part
    }
    return parts
}

/** @return the part of the base text this hunk changes, without what it ends and then what it starts with anyway */
private fun BaseHunk.changedPart(base: String): Span {
    var from = start
    var to = end
    var length = insert.length
    while (to > from && length > 0 && base[to - 1] == insert[length - 1]) {
        to--
        length--
    }
    while (from < to && from - start < length && base[from] == insert[from - start]) from++
    return Span(from, to)
}

/** @receiver ascending words. @return whether one of them is in the text [hunk] deletes */
private fun List<Span>.hasOneIn(hunk: BaseHunk): Boolean {
    val found = binarySearch { it.from.compareTo(hunk.start) }
    return getOrNull(if (found < 0) -found - 1 else found)?.let { it.to <= hunk.end } == true
}

/** @return these hunks, where those that change one of [words] replace it as a whole */
private fun List<BaseHunk>.withWhole(words: List<Span>, base: String): List<BaseHunk> {
    if (words.isEmpty()) return this
    val result = ArrayList<BaseHunk>()
    var word = 0
    var first = 0
    while (first < size) {
        var start = this[first].start
        var end = this[first].end
        while (word < words.size && words[word].to < start) word++
        var last = first
        var touched = word
        // each word can reach the next hunk, and that one the next word
        while (true) {
            if (touched < words.size && words[touched].from <= end) {
                start = minOf(start, words[touched].from)
                end = maxOf(end, words[touched].to)
                touched++
            } else if (last < lastIndex && this[last + 1].start <= end) {
                end = maxOf(end, this[++last].end)
            } else {
                break
            }
        }
        val text = StringBuilder()
        var position = start
        for (index in first..last) {
            text.append(base, position, this[index].start).append(this[index].insert)
            position = this[index].end
        }
        result += BaseHunk(start, end, text.append(base, position, end).toString())
        first = last + 1
    }
    return result
}

/** An edit of the base text at the first of all places where it gives the same text, see [toComparable] */
private data class ComparableEdit(val start: Int, val deleted: Int, val insert: String)

/**
 * A diff can put the same edit in several places: a new line "x" behind another line is "x\n" at the start of the next one,
 * or "\nx" in front of the line break. What it picks depends on the other edits. So an edit loses what it starts and ends
 * with anyway, and an insert or a deletion moves to the front as far as the text stays the same.
 */
private fun BaseHunk.toComparable(base: String): ComparableEdit {
    val range = changedPart(base)
    val deleted = range.to - range.from
    val insert = insert.substring(range.from - start, insert.length - (end - range.to))
    // a replacement has only one place
    if (deleted > 0 && insert.isNotEmpty()) return ComparableEdit(range.from, deleted, insert)
    val text = insert.ifEmpty { base.substring(range.from, range.to) }
    if (text.isEmpty()) return ComparableEdit(range.from, 0, "")
    var moved = 0
    while (moved < MAX_MOVE && moved < range.from && base[range.from - moved - 1] == text[text.length - 1 - moved % text.length]) moved++
    val turned = moved % text.length
    return ComparableEdit(range.from - moved, deleted, if (deleted > 0) "" else text.takeLast(turned) + text.dropLast(turned))
}

/** a limit for texts of one repeated character: an edit that could move further may not be recognized as the same */
private const val MAX_MOVE = 10_000

/** What [withoutKnown] leaves of a rebase */
private class Unknown(val base: String, val local: List<BaseHunk>, val server: List<BaseHunk>)

/**
 * Counts what both sides have in common as a part of the base text: an edit that is in both, and an insert that is a part of
 * the insert of the other side in the same place. The server got one part of the text before the connection broke, so only
 * what is around it is new. Everything the server has stays, and what someone deleted from its part meanwhile comes back.
 * The web client does the same (`withoutKnown` in rebase.ts), with the same test cases (`rebaseCases.json`).
 */
private fun withoutKnown(base: String, local: List<BaseHunk>, server: List<BaseHunk>): Unknown {
    val same = sameEdits(base, local, server)
    val known = same.filterTo(HashSet()) { it >= 0 }
    val missing = local.filterIndexed { index, _ -> same[index] < 0 }
    if (missing.isEmpty()) return Unknown(base, missing, server)
    val theirs = server.toInserts(base)

    val newBase = StringBuilder()
    val newLocal = ArrayList<BaseHunk>()
    val newServer = ArrayList<BaseHunk>()
    var position = 0
    var shift = 0
    // the first hunk of the server that is not in newServer yet
    var next = 0
    // the first one that is not in front of all that follows
    var first = 0
    fun BaseHunk.shifted() = if (shift == 0) this else BaseHunk(start + shift, end + shift, insert)

    missing.toInserts(base).forEachIndexed { index, insert ->
        if (insert == null) {
            newLocal += missing[index].shifted()
            return@forEachIndexed
        }
        while (first < server.size && server[first].end < insert.from && (theirs[first]?.to ?: 0) < insert.from) first++
        for (i in maxOf(first, next) until server.size) {
            if ((theirs[i]?.from ?: server[i].start) > insert.to) break
            val common = theirs[i]?.takeIf { i !in known }?.let { commonInsert(base, insert, it) } ?: continue
            if (common.all) {
                // each insert of the server counts for one of the local ones
                first = i + 1
                return@forEachIndexed
            }
            for (before in next until i) newServer += server[before].shifted()
            next = i + 1
            newBase.append(base, position, common.at).append(common.part)
            position = common.at
            val start = common.at + shift
            val end = start + common.part.length
            if (common.before.isNotEmpty()) newLocal += BaseHunk(start, start, common.before)
            if (common.after.isNotEmpty()) newLocal += BaseHunk(end, end, common.after)
            shift += common.part.length
            return@forEachIndexed
        }
        newLocal += missing[index].shifted()
    }
    for (index in next until server.size) newServer += server[index].shifted()
    return Unknown(newBase.append(base, position, base.length).toString(), newLocal, newServer)
}

/**
 * @return for each of the [local] hunks the index of the one of the [server] with the same effect, or -1. Each hunk of the
 * server is the same as one of the local ones at most.
 */
private fun sameEdits(base: String, local: List<BaseHunk>, server: List<BaseHunk>): List<Int> {
    val there = HashMap<ComparableEdit, ArrayDeque<Int>>()
    server.forEachIndexed { index, hunk -> there.getOrPut(hunk.toComparable(base)) { ArrayDeque() } += index }
    return local.map { hunk -> there[hunk.toComparable(base)]?.removeFirstOrNull() ?: -1 }
}

/** An [insert] at [from], which could as well be, moved along equal text, anywhere up to [to] */
private class Insert(val from: Int, val to: Int, val insert: String) {
    /** @return what is inserted when it is moved to [at] */
    fun movedTo(at: Int): String {
        val turned = (at - from) % insert.length
        return insert.substring(turned) + insert.substring(0, turned)
    }
}

/** @return for each hunk that only inserts something where it can be: up to its neighbours, not past them. Null for the others. */
private fun List<BaseHunk>.toInserts(base: String): List<Insert?> = mapIndexed { index, hunk ->
    val edit = hunk.toComparable(base)
    if (edit.deleted > 0 || edit.insert.isEmpty()) return@mapIndexed null
    var last = edit.start
    while (last < base.length && last - edit.start < 2 * MAX_MOVE && base[last] == edit.insert[(last - edit.start) % edit.insert.length]) last++
    val from = maxOf(edit.start, getOrNull(index - 1)?.end ?: 0)
    val to = minOf(last, getOrNull(index + 1)?.start ?: base.length)
    Insert(from, to, Insert(edit.start, last, edit.insert).movedTo(from))
}

/**
 * What a local insert and one of the server have in common
 *
 * @param before what only the local one has, in front of [part]
 * @param after the same behind it
 * @param all the local one is a part of the other one
 */
private class CommonInsert(val at: Int, val part: String, val before: String, val after: String, val all: Boolean)

/**
 * Compares two inserts in all places where both can be, and takes the first where one is a part of the other. Not inside an
 * emoji: there, both have halves of others at their ends, which can be equal by chance.
 */
private fun commonInsert(base: String, local: Insert, server: Insert): CommonInsert? {
    // white space alone does not tell that it is the same text
    if (minOf(local.insert, server.insert, compareBy { it.length }).isBlank()) return null
    for (at in maxOf(local.from, server.from)..minOf(local.to, server.to)) {
        if (at in 1 until base.length && base[at - 1].isHighSurrogate() && base[at].isLowSurrogate()) continue
        val own = local.movedTo(at)
        val part = server.movedTo(at)
        if (own in part) return CommonInsert(at, part, before = "", after = "", all = true)
        val start = own.indexOf(part)
        if (start >= 0) return CommonInsert(at, part, own.substring(0, start), own.substring(start + part.length), all = false)
    }
    return null
}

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
 * @return the index of the first of [hunks] that is not entirely in front of [other]. A hunk that replaced text up to it is in
 * front of it. An insert right at its start is too, unless [other] is an insert itself.
 */
private fun firstHunkAt(hunks: List<BaseHunk>, other: BaseHunk): Int {
    val position = other.start
    val isInsert = other.start == other.end
    var low = 0
    var high = hunks.size
    while (low < high) {
        val middle = (low + high) ushr 1
        val hunk = hunks[middle]
        val before = hunk.end < position || (hunk.end == position && (hunk.start < hunk.end || !isInsert))
        if (before) low = middle + 1 else high = middle
    }
    return low
}
