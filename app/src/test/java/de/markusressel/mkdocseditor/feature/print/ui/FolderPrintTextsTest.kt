package de.markusressel.mkdocseditor.feature.print.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.print.domain.FolderPrintLimit
import de.markusressel.mkdocseditor.feature.print.domain.FolderPrintPlan
import de.markusressel.mkdocseditor.feature.print.domain.UnavailablePage
import de.markusressel.mkdocseditor.feature.print.domain.UnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertNull(texts.warning)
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
            texts.warning,
        )
    }

    @Test
    fun `a large folder without subfolders warns`() {
        val texts = folderPrintTexts(
            resources,
            "Kitchen",
            FolderPrintPlan(listOf(0, 1), 160, emptyList(), FolderPrintLimit.Large(pages = 2, images = 160)),
        )

        assertEquals("2 pages with 160 images is a lot: the print may take a long while.", texts.warning)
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
