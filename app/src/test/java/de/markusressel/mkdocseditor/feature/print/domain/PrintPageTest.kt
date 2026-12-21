package de.markusressel.mkdocseditor.feature.print.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

class PrintPageTest {

    @Test
    fun `the editor text wins over the stored copies, which are then not read`() {
        val text = printText(
            live = "typed just now",
            automerge = { fail("the local copy is not needed") },
            stored = { fail("the stored text is not needed") },
        )

        assertEquals("typed just now", text)
    }

    @Test
    fun `without the editor the local copy wins over the stored text`() {
        assertEquals("local", printText(live = null, automerge = { "local" }, stored = { fail("not needed") }))
    }

    @Test
    fun `without a local copy the stored text is printed`() {
        assertEquals("stored", printText(live = null, automerge = { null }, stored = { "stored" }))
    }

    @Test
    fun `an empty page is a page, not a missing one`() {
        assertEquals("", printText(live = "", automerge = { "old" }, stored = { "older" }))
    }

    @Test
    fun `nothing on the device`() {
        assertNull(printText(live = null, automerge = { null }, stored = { null }))
    }

    @Test
    fun `the job is named after the page title, so the PDF is too`() {
        assertEquals("Apple pie", printJobName("Apple pie", "apple-pie"))
        assertEquals("Küche – Rezepte", printJobName("  Küche – Rezepte ", "kueche"))
    }

    @Test
    fun `characters a file name can not have become spaces`() {
        assertEquals("Heating 1 2 notes", printJobName("Heating 1/2: notes", "heating"))
        assertEquals("a b c", printJobName("a\\b\"c", "x"))
        assertEquals("line break", printJobName("line\nbreak", "x"))
    }

    @Test
    fun `a title without anything usable takes the file name`() {
        assertEquals("notes", printJobName("///", "notes"))
        assertEquals("notes", printJobName("...", "notes"))
        assertEquals("page", printJobName("?", "*"))
    }

    @Test
    fun `a long title is cut`() {
        assertEquals(100, printJobName("a".repeat(300), "x").length)
    }

    @Test
    fun `Letter in the countries that use it, A4 everywhere else`() {
        assertEquals(PaperSize.LETTER, paperSizeFor("US"))
        assertEquals(PaperSize.LETTER, paperSizeFor("CA"))
        assertEquals(PaperSize.LETTER, paperSizeFor("mx"))
        assertEquals(PaperSize.A4, paperSizeFor("DE"))
        assertEquals(PaperSize.A4, paperSizeFor("GB"))
        assertEquals(PaperSize.A4, paperSizeFor(""))
        assertEquals(PaperSize.A4, paperSizeFor(null))
    }
}
