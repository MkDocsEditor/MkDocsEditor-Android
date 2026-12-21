package de.markusressel.mkdocseditor.feature.common

import de.markusressel.mkdocseditor.feature.common.data.WebClientLinks
import de.markusressel.mkdocseditor.feature.common.data.WebClientLinks.Kind
import de.markusressel.mkdocseditor.feature.common.data.WebClientLinks.Target
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebClientLinksTest {

    @Test
    fun `a page links to the web client by its id`() {
        assertEquals("https://wiki.example.com/document/d1", WebClientLinks.document("https://wiki.example.com/", "d1"))
        assertEquals("https://example.com/wiki/document/a%20b", WebClientLinks.document("https://example.com/wiki", "a b"))
    }

    @Test
    fun `links to pages, folders and files are read back`() {
        assertEquals(Target(Kind.DOCUMENT, "d1", "https://wiki.example.com"), WebClientLinks.parse("https://wiki.example.com/document/d1"))
        assertEquals(Target(Kind.SECTION, "s1", "https://wiki.example.com"), WebClientLinks.parse("https://wiki.example.com/section/s1/"))
        assertEquals(Target(Kind.RESOURCE, "r1", "http://wiki.local:8080"), WebClientLinks.parse("http://wiki.local:8080/resource/r1?x=1"))
        assertEquals(Target(Kind.DOCUMENT, "a b", "https://example.com/wiki"), WebClientLinks.parse("https://Example.com:443/wiki/document/a%20b"))
    }

    @Test
    fun `other links of the web client are none`() {
        assertNull(WebClientLinks.parse("https://wiki.example.com/q/wm"))
        assertNull(WebClientLinks.parse("https://wiki.example.com/join/d1"))
        assertNull(WebClientLinks.parse("https://wiki.example.com/document/"))
        assertNull(WebClientLinks.parse("https://wiki.example.com/files"))
        assertNull(WebClientLinks.parse("mkdocseditor://document/d1"))
    }

    @Test
    fun `the web client of a link is found with or without its usual port and trailing slash`() {
        val target = WebClientLinks.parse("https://wiki.example.com/document/d1")!!
        assertTrue(WebClientLinks.isWebClientOf("https://wiki.example.com/", target))
        assertTrue(WebClientLinks.isWebClientOf("https://WIKI.example.com:443", target))
        assertFalse(WebClientLinks.isWebClientOf("https://other.example.com/", target))
        assertFalse(WebClientLinks.isWebClientOf("https://wiki.example.com/sub/", target))
    }
}
