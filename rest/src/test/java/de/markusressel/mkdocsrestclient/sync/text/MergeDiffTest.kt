package de.markusressel.mkdocsrestclient.sync.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MergeDiffTest {

    private fun diff(old: String, new: String) = diffForMerge(old, new, deadline = System.nanoTime() + 60_000_000_000)!!
        .also { assertEquals(new, old.applySplices(it)) }

    @Test
    fun `a diff out of time gives up instead of merging splices`() {
        val old = (0 until 3000).joinToString("") { "line $it\n" }
        val new = old.replace("line", "LINE")
        assertNull(diffForMerge(old, new, deadline = System.nanoTime() - 1))
        assertEquals(3000, diff(old, new).size)
    }

    @Test
    fun `a line that stayed is in no splice when all around it is new`() {
        assertEquals(
            listOf(TextSplice(0, 4, "Obst"), TextSplice(9, 4, "Hut")),
            diff("eins\ntee\ndrei\n", "Obst\ntee\nHut\n"),
        )
    }

    @Test
    fun `no word counts as removed when text was only added`() {
        // by characters, the "t" of "Brot" would be the one of "gut"
        assertEquals(listOf(TextSplice(0, 0, "gut und ")), diff("Brot", "gut und Brot"))
        assertNotNull(onlyInserts("a b", "a x b"))
        assertNull(onlyInserts("a b", "b a"))
        // the space between two inserts was typed with them
        assertEquals(listOf(TextSplice(0, 1, "x y")), onlyInserts(" ", "x y")!!.toSplices(" ", "x y"))
    }

    @Test
    fun `random texts - the splices give the new text and split no surrogate pair`() {
        repeat(20_000) { seed ->
            val random = RandomNumbers(seed)
            fun text() = List(random(12)) { random.of(listOf("a", "ü", " ", "\n", "😀", "😁", "🠀", "b.")) }.joinToString("")
            diff(text(), text()).forEach { splice ->
                assertEquals(splice.insert, String(splice.insert.toByteArray()), "seed $seed")
            }
        }
    }
}
