package de.markusressel.mkdocseditor.feature.print.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.print.domain.FolderPrintLimit
import de.markusressel.mkdocseditor.feature.print.domain.FolderPrintPlan
import de.markusressel.mkdocseditor.feature.print.domain.UnavailablePage
import de.markusressel.mkdocseditor.feature.print.domain.UnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The words of the folder print dialog, the same as the web client's */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class FolderPrintTextsTest {

    private val resources = ApplicationProvider.getApplicationContext<Application>().resources

    @Test
    fun `the summary counts pages and images`() {
        val texts = folderPrintTexts(resources, "Kitchen", FolderPrintPlan(listOf(0), 1, emptyList(), null))

        assertEquals(
            "1 page with 1 image from “Kitchen”, after a contents page. Every page starts on a new sheet.",
            texts.summary,
        )
        assertEquals(emptyList<String>(), texts.warnings)
    }

    @Test
    fun `a folder over the page limit prints its first level and says why`() {
        val texts = folderPrintTexts(
            resources,
            "Kitchen",
            FolderPrintPlan(listOf(0, 1), 0, emptyList(), FolderPrintLimit.FirstLevel(pages = 80, images = null)),
        )

        assertEquals(
            "With its subfolders it has 80 pages, more than 50: printing that much at once takes long and may fail. " +
                "Only the pages directly in “Kitchen” are printed; print the subfolders one by one.",
            texts.warnings.single(),
        )
    }

    @Test
    fun `a large folder without subfolders warns`() {
        val texts = folderPrintTexts(
            resources,
            "Kitchen",
            FolderPrintPlan(listOf(0, 1), 160, emptyList(), FolderPrintLimit.Large(pages = 2, images = 160)),
        )

        assertEquals(listOf("2 pages with 160 images is a lot: the print may take a long while."), texts.warnings)
    }

    @Test
    fun `a first level that is large itself warns about both`() {
        val limit = FolderPrintLimit.FirstLevel(pages = 80, images = null, large = FolderPrintLimit.Large(pages = 60, images = 10))

        val texts = folderPrintTexts(resources, "Kitchen", FolderPrintPlan(listOf(0), 10, emptyList(), limit))

        assertEquals(2, texts.warnings.size)
        assertEquals("60 pages with 10 images is a lot: the print may take a long while.", texts.warnings[1])
    }

    @Test
    fun `the pages left out are listed by reason`() {
        val unavailable = listOf(
            UnavailablePage("Soup", UnavailableReason.OFFLINE, true),
            UnavailablePage("Pie", UnavailableReason.OFFLINE, true),
            UnavailablePage("Bread", UnavailableReason.GONE, true),
        )

        val texts = folderPrintTexts(resources, "Kitchen", FolderPrintPlan(emptyList(), 0, unavailable, null))

        assertEquals("“Kitchen” has no pages to print.", texts.summary)
        assertEquals(
            listOf(
                "Not on this device and the server is out of reach, so left out: “Soup”, “Pie”.",
                "Not on the server any more, so left out: “Bread”.",
            ),
            texts.unavailable,
        )
    }
}
