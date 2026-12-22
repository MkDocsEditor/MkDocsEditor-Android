package de.markusressel.mkdocsrestclient.sync.text

/** A range [from, to) of a text */
internal open class TextRange(val from: Int, val to: Int) {
    val length: Int
        get() = to - from

    operator fun contains(other: TextRange) = other.from >= from && other.to <= to
}

/** Letters, digits, and the marks that combine with them, by Unicode; everything else separates words. As in the web client. */
internal fun isWordCharacter(codePoint: Int): Boolean = Character.isLetter(codePoint) || when (Character.getType(codePoint).toByte()) {
    Character.DECIMAL_DIGIT_NUMBER, Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK -> true
    else -> false
}

/** @return where the letters and digits end that start at [from] */
internal fun String.endOfWord(from: Int = 0, limit: Int = length): Int {
    var at = from
    while (at < limit) {
        val codePoint = codePointAt(at)
        if (!isWordCharacter(codePoint)) break
        at += Character.charCount(codePoint)
    }
    return minOf(at, limit)
}

/** @return where the letters and digits start that end at [to] */
internal fun String.startOfWord(to: Int = length, limit: Int = 0): Int {
    var at = to
    while (at > limit) {
        val codePoint = codePointBefore(at)
        if (!isWordCharacter(codePoint)) break
        at -= Character.charCount(codePoint)
    }
    return maxOf(at, limit)
}

/** @return whether a letter or digit starts at [index] */
internal fun String.hasWordAt(index: Int = 0) = index < length && isWordCharacter(codePointAt(index))

/** @return whether a letter or digit ends at [index] */
internal fun String.hasWordBefore(index: Int = length) = index > 0 && isWordCharacter(codePointBefore(index))

/** @return the words of this text, in order */
internal fun String.words(): Sequence<TextRange> = sequence {
    var at = 0
    while (at < length) {
        val end = endOfWord(at)
        if (end > at) {
            yield(TextRange(at, end))
            at = end
        } else {
            at += Character.charCount(codePointAt(at))
        }
    }
}

internal fun String.substring(range: TextRange) = substring(range.from, range.to)

/** @return the words of this text, and each other character on its own */
internal fun String.tokens(): List<String> {
    val result = ArrayList<String>()
    var at = 0
    while (at < length) {
        val end = maxOf(endOfWord(at), at + Character.charCount(codePointAt(at)))
        result += substring(at, end)
        at = end
    }
    return result
}
