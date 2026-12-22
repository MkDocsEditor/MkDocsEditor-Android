package de.markusressel.mkdocseditor.feature.uploads.domain

import de.markusressel.mkdocseditor.feature.filebrowser.data.LinkPaths

/** Finds the links of a page to one path, for the registration of what they lead to */
internal object LinkDestinations {
    private const val ANGLE = "<[^<>\\n]*>"
    private const val BARE = "[^\\s<>()]*(?:\\([^\\s()]*\\)[^\\s()]*)*"

    /** `](destination` of a link or image, and `[label]: destination` */
    private val DESTINATION = Regex("\\]\\([ \\t]*($ANGLE|$BARE)|^ {0,3}\\[[^\\]\\n]+\\]:[ \\t]*($ANGLE|\\S+)", RegexOption.MULTILINE)

    /** a link as it is written in a page that is at [pagePath], or was when the link was written */
    data class Written(val pagePath: String, val destination: String)

    /**
     * @param pagePaths where the page with [text] is and was, relative to the docs folder
     * @return the links by the path they lead to, each destination once per path of the page
     */
    fun byTarget(pagePaths: List<String>, text: String): Map<String, List<Written>> {
        val destinations = DESTINATION.findAll(text)
            .map { match -> match.groupValues[1].ifEmpty { match.groupValues[2] } }
            .map { it.removeSurrounding("<", ">") }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        val targets = mutableMapOf<String, MutableList<Written>>()
        pagePaths.forEach { from ->
            destinations.forEach { destination ->
                LinkPaths.resolvePath(from, destination)?.let { targets.getOrPut(it) { mutableListOf() } += Written(from, destination) }
            }
        }
        return targets
    }
}
