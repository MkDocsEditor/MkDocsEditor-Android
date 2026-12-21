package de.markusressel.mkdocsrestclient.sync.text

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TextRebaseTest {

    private fun rebase(base: String, local: String, server: String) =
        server.applySplices(rebaseSplices(base, local, server)!!)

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
        assertEquals("aXZ Zf", rebase("abcdef", "aXf", "abcZ Zdef"))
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
        val server = base.substring(0, 1500) + "SERVER TEXT" + base.substring(1500)
        assertEquals(1, TextDiff.diff(base, local).size)

        assertEquals(local + "SERVER TEXT", rebase(base, local, server))
    }

    @Test
    fun `an edit both sides made the same way is applied once`() {
        assertEquals("hello big world", rebase("hello world", "hello big world", "hello big world"))
        assertEquals("hello earth", rebase("hello world", "hello earth", "hello earth"))
    }

    @Test
    fun `a deleted line takes a typo fix of the server inside it along`() {
        val base = "first line\nsecnd line\nthird line\n"
        assertEquals("first line\nthird line\n", rebase(base, "first line\nthird line\n", "first line\nsecond line\nthird line\n"))
    }

    @Test
    fun `a deleted line keeps a sentence the server inserted inside it`() {
        val base = "first line\nsecond line\nthird line\n"
        val server = "first line\nsecond, as the server says, line\nthird line\n"
        assertEquals("first line\n, as the server says,third line\n", rebase(base, "first line\nthird line\n", server))
    }

    /** lines that each start with a unique number, of lower case words */
    private fun randomLines(random: Random, count: Int) = MutableList(count) { line ->
        "L$line: " + List(6) { String(CharArray(random.nextInt(3, 8)) { 'a' + random.nextInt(26) }) }.joinToString(" ") + "\n"
    }

    /** replaces one word of the line with [word] */
    private fun String.withWord(random: Random, word: String): String {
        val words = removeSuffix("\n").split(" ").toMutableList()
        words[random.nextInt(1, words.size)] = word
        return words.joinToString(" ") + "\n"
    }

    @Test
    fun `random edits on different lines merge exactly`() {
        val random = Random(5)
        repeat(300) {
            val base = randomLines(random, 30)
            val local = base.toMutableList()
            val server = base.toMutableList()
            val expected = base.toMutableList()
            // lines apart from each other, each edited by one side only
            (0 until 30 step 2).shuffled(random).take(8).forEachIndexed { n, line ->
                val word = if (n % 2 == 0) "LOCAL$n" else "${n}0000"
                val edited = base[line].withWord(random, word)
                (if (n % 2 == 0) local else server)[line] = edited
                expected[line] = edited
            }
            val result = rebase(base.joinToString(""), local.joinToString(""), server.joinToString(""))
            assertEquals(expected.joinToString(""), result)
        }
    }

    @Test
    fun `random overlapping edits keep every server insert of more than a word`() {
        val random = Random(9)
        repeat(300) {
            val base = randomLines(random, 10).joinToString("")
            var server = base
            val serverInserts = List(4) { n -> "[${n}11 ${n}22]" }
            serverInserts.forEach { insert ->
                val at = random.nextInt(server.length + 1)
                server = server.substring(0, at) + insert + server.substring(at)
            }
            var local = base
            val localInserts = List(4) { n -> "<LOCAL$n>" }
            localInserts.forEach { insert ->
                val start = random.nextInt(local.length + 1)
                val end = minOf(local.length, start + random.nextInt(0, 60))
                local = local.substring(0, start) + insert + local.substring(end)
            }
            val result = rebase(base, local, server)
            // a later insert of the same side may have gone into or over an earlier one
            (serverInserts.filter { it in server } + localInserts.filter { it in local }).forEach { assertTrue(it in result, "$it missing in <$result>") }
        }
    }

    @Test
    fun `a replacement keeps a small correction of the server inside it`() {
        assertEquals(
            "Cost is 20 euros each.\n",
            rebase("Price: 10 euro per item.\n", "Cost is 10 euros each.\n", "Price: 20 euro per item.\n"),
        )
        assertEquals("AA 2027 BB\n", rebase("aa 2026 bb\n", "AA 2026 BB\n", "aa 2027 bb\n"))
    }

    @Test
    fun `a rewrite of a big page is rebased within the time budget`() {
        val random = Random(17)
        fun page() = (0 until 8_000).joinToString("") { i ->
            "$i " + String(CharArray(60) { 'a' + random.nextInt(26) }) + "\n"
        }
        val base = page()
        val local = page()
        val server = base.replaceFirst("\n", " and the server\n")
        assertTrue(base.length > 500_000)

        val start = System.nanoTime()
        val result = rebase(base, local, server)
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue("and the server" in result)
        // far below the 5 seconds of an ANR, also on a slow phone
        assertTrue(ms < 1_500, "took $ms ms")
    }

    @Test
    fun `a server fix amid many local line edits stays in place`() {
        val base = (0 until 3000).joinToString("") { "line $it word$it\n" }
        // a change on every line
        val local = (0 until 3000).joinToString("") { "line $it word$it.\n" }
        val server = base.replace("line 1505 word1505\n", "line 1505 FIXED\n")
        val splices = rebaseSplices(base, local, server)!!
        assertTrue(splices.size <= TextDiff.MAX_SPLICES, "${splices.size}")
        val merged = server.applySplices(splices)
        assertTrue("line 1504 word1504.\nline 1505 FIXED.\nline 1506 word1506.\n" in merged, merged.lines()[1505])
        assertTrue("word1505" !in merged)
        assertEquals(local.replace("line 1505 word1505.", "line 1505 FIXED."), merged)
    }

    @Test
    fun `a server fix inside an indent of every line stays in place`() {
        val base = (0 until 2000).joinToString("") { "line $it word$it\n" }
        val local = (0 until 2000).joinToString("") { "  line $it word$it\n" }
        val server = base.replace("line 1000 word1000\n", "line 1000 FIXED\n")
        val splices = rebaseSplices(base, local, server)!!
        assertTrue(splices.size <= TextDiff.MAX_SPLICES, "${splices.size}")
        assertTrue(splices.all { it.deleteCount <= 60 }, "${splices.maxOf { it.deleteCount }}")
        assertEquals(local.replace("line 1000 word1000", "line 1000 FIXED"), server.applySplices(splices))
    }

    @Test
    fun `a rebase out of time gives up instead of merging edits`() {
        val base = (0 until 3000).joinToString("") { "line $it\n" }
        assertEquals(null, rebaseSplices(base, base.replace("line", "LINE"), base, deadline = System.nanoTime() - 1))
    }
}
