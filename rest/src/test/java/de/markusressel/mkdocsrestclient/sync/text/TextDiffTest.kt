package de.markusressel.mkdocsrestclient.sync.text

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TextDiffTest {

    /** for the tests of how fine the splices are, which a slow machine must not make coarse */
    private val NO_TIME_LIMIT = 600_000L

    @Test
    fun `equal texts produce no splices`() {
        assertEquals(emptyList(), TextDiff.diff("same", "same"))
    }

    @Test
    fun `typing a character is a single insert`() {
        assertEquals(listOf(TextSplice(5, 0, "!")), TextDiff.diff("hello world", "hello! world"))
    }

    @Test
    fun `deleting a character is a single delete`() {
        assertEquals(listOf(TextSplice(4, 1, "")), TextDiff.diff("hello", "hell"))
    }

    @Test
    fun `replacing a word is a single splice`() {
        assertEquals(listOf(TextSplice(6, 5, "there")), TextDiff.diff("hello world", "hello there"))
    }

    @Test
    fun `inserting into an empty text and clearing a text`() {
        assertEquals(listOf(TextSplice(0, 0, "abc")), TextDiff.diff("", "abc"))
        assertEquals(listOf(TextSplice(0, 3, "")), TextDiff.diff("abc", ""))
    }

    @Test
    fun `wrapping a selection keeps the selected text`() {
        val splices = TextDiff.diff("make this bold", "make **this** bold")
        assertEquals(listOf(TextSplice(5, 0, "**"), TextSplice(11, 0, "**")), splices)
    }

    @Test
    fun `repeated characters are diffed at the edit position`() {
        // ambiguous: the inserted "a" could be anywhere in the run
        val splices = TextDiff.diff("aaaa", "aaaaa")
        assertEquals("aaaaa", "aaaa".applySplices(splices))
        assertEquals(1, splices.size)
        assertEquals(1, splices.single().insert.length)
    }

    @Test
    fun `surrogate pairs are never split`() {
        // both emojis share the high surrogate
        val old = "x😀y"
        val new = "x😁y"
        val splices = TextDiff.diff(old, new)
        assertEquals(listOf(TextSplice(1, 2, "😁")), splices)
    }

    @Test
    fun `random edits always reproduce the new text`() {
        val random = Random(42)
        val alphabet = "ab \n#*😀ä"
        fun randomText(length: Int) = buildString {
            repeat(length) {
                val start = random.nextInt(alphabet.length)
                val c = alphabet[start]
                if (c.isHighSurrogate()) append(alphabet, start, start + 2)
                else if (c.isLowSurrogate()) append(alphabet, start - 1, start + 1)
                else append(c)
            }
        }

        repeat(500) {
            val old = randomText(random.nextInt(0, 60))
            val new = randomText(random.nextInt(0, 60))
            val splices = TextDiff.diff(old, new)
            assertEquals(new, old.applySplices(splices), "old=<$old> new=<$new> splices=$splices")

            var current = old
            splices.forEach { splice ->
                assertTrue(splice.index == 0 || !current[splice.index - 1].isHighSurrogate(), "split pair in $splices")
                current = splice.applyTo(current)
            }
        }
    }

    @Test
    fun `large rewrites fall back to a single splice`() {
        val random = Random(1)
        val old = String(CharArray(5000) { 'a' + random.nextInt(26) })
        val new = String(CharArray(5000) { 'a' + random.nextInt(26) })
        val splices = TextDiff.diff(old, new)
        assertEquals(new, old.applySplices(splices))
    }

    @Test
    fun `texts that differ too much by character are diffed by line, the lines that stayed are kept`() {
        val random = Random(3)
        fun randomLine() = String(CharArray(80) { 'a' + random.nextInt(26) }) + "\n"
        val oldLines = List(200) { randomLine() }
        // every tenth line rewritten
        val newLines = oldLines.mapIndexed { i, line -> if (i % 10 == 0) randomLine() else line }
        val old = oldLines.joinToString("")
        val new = newLines.joinToString("")

        val splices = TextDiff.diff(old, new, budgetMs = NO_TIME_LIMIT)
        assertEquals(new, old.applySplices(splices))
        // only the rewritten lines are replaced
        assertTrue(splices.sumOf { it.deleteCount } <= 20 * 80, "$splices")
    }

    @Test
    fun `every line edited is diffed line by line`() {
        val old = (1..300).joinToString("") { "line $it\n" }
        val new = old.replace("line", "LINE")
        val splices = TextDiff.diff(old, new, budgetMs = NO_TIME_LIMIT)
        assertEquals(new, old.applySplices(splices))
        assertTrue(splices.all { it.deleteCount == 4 && it.insert == "LINE" }, "$splices")
    }

    @Test
    fun `random large edits by line always reproduce the new text`() {
        val random = Random(11)
        val lines = List(30) { i -> "line $i ${"x".repeat(random.nextInt(0, 80))}\n" }
        repeat(20) {
            val old = List(300) { lines.random(random) }.joinToString("")
            val new = List(300) { lines.random(random) }.joinToString("")
            assertEquals(new, old.applySplices(TextDiff.diff(old, new)))
        }
    }

    @Test
    fun `a big page with many changed lines is still diffed by line`() {
        val random = Random(13)
        fun randomLine(n: Int) = "$n " + String(CharArray(30) { 'a' + random.nextInt(26) }) + "\n"
        val oldLines = List(5000) { randomLine(it) }
        // a fifth of the lines rewritten, more line edits than the limit of the line diff
        val newLines = oldLines.mapIndexed { i, line -> if (i % 5 == 0) randomLine(i) else line }
        val old = oldLines.joinToString("")
        val new = newLines.joinToString("")

        val splices = TextDiff.diff(old, new, budgetMs = NO_TIME_LIMIT)
        assertEquals(new, old.applySplices(splices))
        assertEquals(TextDiff.MAX_SPLICES, splices.size)
        assertTrue(splices.all { it.deleteCount <= 36 }, "a splice over more than a line")
    }

    @Test
    fun `an indent of every line is diffed line by line`() {
        // more inserts than the limit of the diff by character, so it goes by line
        val old = (1..1500).joinToString("") { "line $it of the page\n" }
        val new = old.lines().filter { it.isNotEmpty() }.joinToString("") { "  $it\n" }
        val splices = TextDiff.diff(old, new, budgetMs = NO_TIME_LIMIT, maxSplices = Int.MAX_VALUE)
        assertEquals(new, old.applySplices(splices))
        assertEquals(1500, splices.size)
        assertTrue(splices.all { it.deleteCount == 0 && it.insert == "  " }, "${splices.take(3)}")
    }

    @Test
    fun `splices beyond the limit are merged all over the text, not into one`() {
        val old = (1..2000).joinToString("") { "line $it of the page\n" }
        val new = old.lines().filter { it.isNotEmpty() }.joinToString("") { "  $it\n" }
        val splices = TextDiff.diff(old, new, budgetMs = NO_TIME_LIMIT)
        assertEquals(new, old.applySplices(splices))
        assertEquals(TextDiff.MAX_SPLICES, splices.size)
        // two lines each
        assertTrue(splices.all { it.deleteCount <= 50 }, "${splices.maxOf { it.deleteCount }}")
    }

    @Test
    fun `a diff for a merge gives up instead of merging splices`() {
        val old = (0 until 3000).joinToString("") { "line $it\n" }
        val new = old.replace("line", "LINE")
        assertEquals(null, TextDiff.diffForMerge(old, new, deadline = System.nanoTime() - 1))
        val splices = TextDiff.diffForMerge(old, new, deadline = System.nanoTime() + NO_TIME_LIMIT * 1_000_000)!!
        assertEquals(new, old.applySplices(splices))
        assertEquals(3000, splices.size)
    }

    @Test
    fun `many splices are merged where the least text is between them`() {
        val old = (0 until 3000).joinToString("") { "line $it\n" }
        // one change in each line, and a second one close to it in every tenth line
        val new = (0 until 3000).joinToString("") { if (it % 10 == 0) "LINE $it!\n" else "LINE $it\n" }
        val splices = TextDiff.diff(old, new, budgetMs = NO_TIME_LIMIT)
        assertEquals(new, old.applySplices(splices))
        assertEquals(TextDiff.MAX_SPLICES, splices.size)
    }

    @Test
    fun `a diff out of time is one splice over what changed`() {
        val old = (0 until 3000).joinToString("") { "line $it\n" }
        val new = old.replace("line", "LINE")
        val splices = TextDiff.diff(old, new, budgetMs = 0)
        assertEquals(new, old.applySplices(splices))
        assertEquals(1, splices.size)
    }
}
