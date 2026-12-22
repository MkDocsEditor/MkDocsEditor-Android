package de.markusressel.mkdocseditor.feature.editor.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class PageInsertionTest {

    private fun insert(before: String, now: String, vararg snippets: String): String {
        val start = before.indexOf('|')
        val end = before.lastIndexOf('|')
        val place = PageInsertion.Place(before.replace("|", ""), start, if (end == start) end else end - 1)
        return PageInsertion(snippets.toList(), place).insertInto(now)
    }

    @Test
    fun `a link goes where the cursor was`() = assertEquals("one ![a](a.png)two", insert("one |two", "one two", "![a](a.png)"))

    @Test
    fun `the place moves with what others typed in front of it`() =
        assertEquals("new\none ![a](a.png)two more", insert("one |two", "new\none two more", "![a](a.png)"))

    @Test
    fun `a selected text goes into the link, unless someone changed it`() {
        assertEquals("x my [plan](p.pdf) here", insert("my |plan| here", "x my plan here", "[plan](p.pdf)"))
        assertEquals("my plain[plan](p.pdf) here", insert("my |plan| here", "my plain here", "[plan](p.pdf)"))
    }

    @Test
    fun `when the place is gone the link goes to the end`() =
        assertEquals("first\n\nlast\n\n![a](a.png)\n", insert("first\n\nin the mid|dle\n\nlast", "first\n\nlast", "![a](a.png)"))

    @Test
    fun `several links get lines of their own behind the place`() =
        assertEquals("one\na\nb\n two", insert("one| two", "one two", "a", "b"))

    @Test
    fun `without a place the links are paragraphs at the end`() =
        assertEquals("one\n\na\n\nb\n", PageInsertion(listOf("a", "b"), place = null).insertInto("one"))

    @Test
    fun `an emoji in front of the place stays whole`() =
        assertEquals("\uD83C\uDF33\uD83C\uDF31![a](a.png)", insert("\uD83C\uDF31|", "\uD83C\uDF33\uD83C\uDF31", "![a](a.png)"))
}
