package de.markusressel.mkdocseditor.feature.print.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class PrintPageTest {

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
