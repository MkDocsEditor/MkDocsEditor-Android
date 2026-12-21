package de.markusressel.mkdocsrestclient.sync.text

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
