package de.markusressel.mkdocseditor.feature.common.data

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Links to a page, folder or file in the web client: `<web client>/document/<id>`, `/section/<id>` and `/resource/<id>`.
 * They work for anyone with an account, and the app opens them too (App Links, see `AndroidManifest.xml`).
 */
internal object WebClientLinks {

    enum class Kind(val segment: String) {
        DOCUMENT("document"),
        SECTION("section"),
        RESOURCE("resource"),
    }

    /**
     * @param webClient the web client the link points into, without a trailing slash
     */
    data class Target(val kind: Kind, val id: String, val webClient: String)

    /** @param webClientUrl the web client, with or without a trailing slash */
    fun build(webClientUrl: String, kind: Kind, id: String): String =
        "${webClientUrl.trimEnd('/')}/${kind.segment}/${URLEncoder.encode(id, Charsets.UTF_8).replace("+", "%20")}"

    fun document(webClientUrl: String, documentId: String): String = build(webClientUrl, Kind.DOCUMENT, documentId)

    /** @return what [text] links to, null if it is no such link */
    fun parse(text: String): Target? {
        val uri = webUri(text) ?: return null
        val segments = segments(uri)
        if (segments.size < 2) return null
        val kind = Kind.entries.firstOrNull { it.segment == segments[segments.size - 2] } ?: return null
        val id = try {
            URLDecoder.decode(segments.last().replace("+", "%2B"), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return null
        }.trim().takeIf { it.isNotEmpty() } ?: return null
        // a web client under a path, like https://example.com/wiki/document/<id>
        return Target(kind, id, origin(uri) + segments.dropLast(2).joinToString("") { "/$it" })
    }

    /** @return [text] if it is an http(s) address with a host, as a web client address has to be; else null */
    fun webClientUrlOrNull(text: String?): String? = text?.trim()?.takeIf { webUri(it) != null }

    /** @return whether [webClientUrl] is the web client [target] points into */
    fun isWebClientOf(webClientUrl: String, target: Target): Boolean {
        val uri = webUri(webClientUrl) ?: return false
        return origin(uri) + segments(uri).joinToString("") { "/$it" } == target.webClient
    }

    private fun webUri(text: String): URI? {
        val uri = try {
            URI(text.trim())
        } catch (_: Exception) {
            return null
        }
        return uri.takeIf { it.scheme?.lowercase() in setOf("https", "http") && !it.host.isNullOrBlank() }
    }

    private fun segments(uri: URI) = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }

    /** scheme, host and port, without the usual port */
    private fun origin(uri: URI): String {
        val scheme = uri.scheme.lowercase()
        val usual = if (scheme == "https") 443 else 80
        val port = if (uri.port != -1 && uri.port != usual) ":${uri.port}" else ""
        return "$scheme://${uri.host.lowercase()}$port"
    }
}
