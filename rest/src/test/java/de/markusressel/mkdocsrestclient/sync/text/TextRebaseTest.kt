package de.markusressel.mkdocsrestclient.sync.text

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class TextRebaseTest {

    private fun rebase(base: String, local: String, server: String) =
        server.applySplices(rebaseSplices(base, local, server))

    @Test
    fun `local and server edits in different places are both kept`() {
        assertEquals("ALPHA\nbeta\ngamma\n", rebase("alpha\nbeta\n", "alpha\nbeta\ngamma\n", "ALPHA\nbeta\n"))
    }

    @Test
    fun `no local edits leave the server text alone`() {
        assertEquals(emptyList(), rebaseSplices("same", "same", "other"))
    }

    @Test
    fun `local insert moves with server inserts before it`() {
        assertEquals("server: hello brave world", rebase("hello world", "hello brave world", "server: hello world"))
    }

    @Test
    fun `local delete of text the server changed does not delete the server text around it`() {
        assertEquals("a  c", rebase("a b c", "a  c", "a b c"))
        assertEquals("X c", rebase("a b c", "a c", "X b c"))
    }

    @Test
    fun `a local replace keeps what the server inserted inside the replaced text`() {
        assertEquals("aXZZf", rebase("abcdef", "aXf", "abcZZdef"))
    }

    @Test
    fun `a local replace does not delete twice what the server deleted too`() {
        assertEquals("aX", rebase("abcdef", "aX", "abf"))
    }

    @Test
    fun `a concurrent server edit inside a large local rewrite survives`() {
        val base = (1..300).joinToString("") { "line $it of the page\n" }
        // far more than the edit distance diffed by character
        val local = base.replace("line", "LINE")
        val server = base.replace("line 150 of", "line 150 (by the server) of")

        assertEquals(local.replace("LINE 150 of", "LINE 150 (by the server) of"), rebase(base, local, server))
    }

    @Test
    fun `server edits survive even a local rewrite that is a single splice`() {
        val random = Random(7)
        val base = String(CharArray(3000) { 'a' + random.nextInt(26) })
        val local = String(CharArray(3000) { 'a' + random.nextInt(26) })
        val server = base.substring(0, 1500) + "SERVER" + base.substring(1500)
        assertEquals(1, TextDiff.diff(base, local).size)

        assertEquals(local + "SERVER", rebase(base, local, server))
    }
}
