package de.markusressel.mkdocseditor.feature.print.domain

import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import org.json.JSONObject

/**
 * Where links to pages and files that are not printed go (`PrintLinks` of the renderer): to the web client, by their
 * id. The renderer asks a function for the target of a path; a function can't cross into the WebView, so `print.js`
 * answers from [targets].
 *
 * @param webClientUrl the web client of the server, null when it is not known: links keep only their text then
 * @param targets `{type, id}` by the path from the top of the wiki (`Kitchen/Recipes.md`, the form of
 * [PrintHeader.path]), of every page and file the server has
 */
internal class PrintLinks(val webClientUrl: String?, val targets: Map<String, PrintLinkTarget>) {

    /** puts `webClientUrl` and `linkTargets` (the data `print.js` turns into `linkTarget`) into [options] */
    fun putInto(options: JSONObject) {
        val url = webClientUrl?.takeIf { it.isNotBlank() } ?: return
        val map = JSONObject()
        targets.forEach { (path, target) -> map.put(path, JSONObject().put("type", target.type).put("id", target.id)) }
        options.put("webClientUrl", url).put("linkTargets", map)
    }

    companion object {
        val NONE = PrintLinks(null, emptyMap())

        /** the pages and files of [tree]; files on their way to the server have no page in the web client yet */
        fun of(webClientUrl: String?, tree: WikiTree): PrintLinks {
            if (webClientUrl.isNullOrBlank()) return NONE
            val targets = tree.allItems().mapNotNull { item ->
                when (item) {
                    is WikiItem.Document -> tree.pathOf(item) to PrintLinkTarget("document", item.id)
                    is WikiItem.Resource -> item.takeIf { it.resource.pending == null }
                        ?.let { tree.pathOf(it) to PrintLinkTarget("resource", it.id) }
                    is WikiItem.Section -> null
                }
            }.toMap()
            return PrintLinks(webClientUrl, targets)
        }
    }
}

/** @param type `document` or `resource` */
internal data class PrintLinkTarget(val type: String, val id: String)
