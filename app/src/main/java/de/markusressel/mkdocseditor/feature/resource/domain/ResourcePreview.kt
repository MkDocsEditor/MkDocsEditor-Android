package de.markusressel.mkdocseditor.feature.resource.domain

import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceKind
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.model.domain.isModel
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** How the page of a file shows its content. Video and audio only open in other apps. */
internal enum class PreviewKind { Image, Svg, Pdf, Text, Model, None }

internal fun previewKindOf(name: String): PreviewKind = when {
    isModel(name) -> PreviewKind.Model
    name.substringAfterLast('.', "").equals("svg", ignoreCase = true) -> PreviewKind.Svg
    else -> when (ResourceKind.ofName(name)) {
        ResourceKind.IMAGE -> PreviewKind.Image
        ResourceKind.PDF -> PreviewKind.Pdf
        ResourceKind.TEXT -> PreviewKind.Text
        else -> PreviewKind.None
    }
}

/** the start of a text file that the page shows, like the web client */
internal const val MAX_TEXT_PREVIEW_BYTES = 200_000

/** larger drawings are not shown, a WebView would take long for them */
internal const val MAX_SVG_BYTES = 5_000_000

/**
 * @param truncated the file goes on after [text]
 */
internal data class TextPreview(val text: String, val truncated: Boolean)

/**
 * The start of a text file, at most [maxBytes] of it. A character that the limit cuts in two is left out, and bytes that
 * are not UTF-8 show as replacement characters.
 */
internal fun textPreviewOf(bytes: ByteArray, maxBytes: Int = MAX_TEXT_PREVIEW_BYTES): TextPreview {
    val truncated = bytes.size > maxBytes
    var end = minOf(bytes.size, maxBytes)
    if (truncated) {
        // back to the first byte of the character at the cut; continuation bytes are 10xxxxxx
        var start = end
        while (start > 0 && start > end - 4 && bytes[start - 1].toInt() and 0xC0 == 0x80) start--
        if (start > 0 && bytes[start - 1].toInt() and 0x80 != 0 && !isComplete(bytes, start - 1, end)) end = start - 1
    }
    return TextPreview(decode(bytes, end), truncated)
}

/** whether the character starting at [lead] ends before [end] */
private fun isComplete(bytes: ByteArray, lead: Int, end: Int): Boolean {
    val b = bytes[lead].toInt() and 0xFF
    val length = when {
        b >= 0xF0 -> 4
        b >= 0xE0 -> 3
        b >= 0xC0 -> 2
        else -> 1
    }
    return lead + length <= end
}

private fun decode(bytes: ByteArray, end: Int): String = try {
    StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
        .decode(ByteBuffer.wrap(bytes, 0, end))
        .toString()
} catch (e: CharacterCodingException) {
    String(bytes, 0, end, StandardCharsets.UTF_8)
}

/**
 * Changes when the file was replaced, so its preview loads again. A 3D model also changes with the files it includes,
 * which the server tells with its revision.
 */
internal fun ResourceData.version(): String = modelRevision ?: "${modtime.time} $filesize"

/**
 * Where the page of a file stands in the tree
 */
internal sealed interface ResourceLookup {
    /** the tree is not there yet, or a newer one is on the way */
    data object Pending : ResourceLookup

    /** @param path in the wiki, like `folder/file.png` */
    data class Found(val resource: ResourceData, val path: String, val folder: String) : ResourceLookup

    /** not in the newest tree: it moved or is gone */
    data object Missing : ResourceLookup
}

/**
 * @param fresh [tree] came from the server, so a missing file is not just newer than the stored tree
 */
internal fun lookUpResource(tree: WikiTree?, resourceId: String, fresh: Boolean): ResourceLookup {
    if (tree == null) return ResourceLookup.Pending
    val resource = tree.resourceById(resourceId)
        ?: return if (fresh) ResourceLookup.Missing else ResourceLookup.Pending
    val path = tree.pathOf(WikiItem.Resource(resource))
    return ResourceLookup.Found(resource, path, folder = path.substringBeforeLast('/', ""))
}
