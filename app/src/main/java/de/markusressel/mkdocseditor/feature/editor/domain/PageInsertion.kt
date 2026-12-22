package de.markusressel.mkdocseditor.feature.editor.domain

import de.markusressel.mkdocsrestclient.sync.text.TextDiff

/**
 * Links that go into a page, whoever has its document then
 *
 * @param place null adds them at the end of the page
 */
internal class PageInsertion(private val snippets: List<String>, private val place: Place?) {

    /**
     * Where the cursor was, or the selection the text of a single link comes from
     *
     * @param text the page at that time
     */
    data class Place(val text: String, val start: Int, val end: Int)

    /** @return [text], the page as it is now, with the links in it. At its end when their place is gone. */
    fun insertInto(text: String): String {
        val now = place?.let { rangeIn(text, it) }
            ?: return MarkdownFormatting.appendParagraphs(text, 0, 0, snippets).text
        val (start, end) = now
        // several stay behind the selected text, as in the editor
        if (snippets.size > 1) return MarkdownFormatting.insertSnippets(text, end, snippets).text
        return MarkdownFormatting.replaceSelection(text, start, end, snippets.single()).text
    }

    /** @return the range of [place] in [text], null when the text around it is gone. What someone changed in a selection stays. */
    private fun rangeIn(text: String, place: Place): Pair<Int, Int>? {
        val splices = if (text == place.text) emptyList() else TextDiff.diff(place.text, text)
        fun moved(position: Int): Int? = splices.fold(position as Int?) { at, splice ->
            when {
                at == null || at <= splice.index -> at
                at >= splice.index + splice.deleteCount -> at + splice.insert.length - splice.deleteCount
                else -> null
            }
        }

        val end = moved(place.end) ?: return null
        val start = moved(place.start) ?: end
        val unchanged = start <= end && text.substring(start, end) == place.text.substring(place.start, place.end)
        return if (unchanged) start to end else end to end
    }
}
