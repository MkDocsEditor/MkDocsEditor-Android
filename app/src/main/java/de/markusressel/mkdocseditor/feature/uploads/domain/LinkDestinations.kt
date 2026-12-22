package de.markusressel.mkdocseditor.feature.uploads.domain

import de.markusressel.mkdocseditor.feature.filebrowser.data.LinkPaths

/** Finds the links of a page to one path, for the registration of what they lead to */
internal object LinkDestinations {
    private const val ANGLE = "<[^<>\\n]*>"
    private const val BARE = "[^\\s<>()]*(?:\\([^\\s()]*\\)[^\\s()]*)*"

    /** `](destination` of a link or image, and `[label]: destination` */
    private val DESTINATION = Regex("\\]\\([ \\t]*($ANGLE|$BARE)|^ {0,3}\\[[^\\]\\n]+\\]:[ \\t]*($ANGLE|\\S+)", RegexOption.MULTILINE)

    /**
     * @param pagePath of the page with [text]
     * @param targetPath the path the links lead to, both relative to the docs folder
     * @return the destinations as they are written, each once
     */
    fun to(targetPath: String, pagePath: String, text: String): List<String> = DESTINATION.findAll(text)
        .map { match -> match.groupValues[1].ifEmpty { match.groupValues[2] } }
        .map { it.removeSurrounding("<", ">") }
        .filter { it.isNotEmpty() && LinkPaths.resolvePath(pagePath, it) == targetPath }
        .distinct()
        .toList()
}
