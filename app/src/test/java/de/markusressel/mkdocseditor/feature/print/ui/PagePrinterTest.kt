package de.markusressel.mkdocseditor.feature.print.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewResourceLoader
import de.markusressel.mkdocseditor.feature.print.domain.PrintLinks
import de.markusressel.mkdocseditor.feature.print.domain.PrintPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

/**
 * The life of a print around the activity (docs/pdf.md of the backend, section 5). The WebView renders nothing under
 * Robolectric, so the tests answer for `print.js` through its bridge.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class PagePrinterTest {

    /** what ends each run that reached the print system */
    private val sent = mutableListOf<() -> Unit>()
    private val printer = PagePrinter { _, _, _, _, onFinished -> sent += onFinished }
    private val closed = mutableListOf<String>()

    private fun activity(): ActivityController<ComponentActivity> =
        Robolectric.buildActivity(ComponentActivity::class.java).setup()

    private fun page(documentId: String = "d1") = PrintPage(
        documentId = documentId,
        text = "# Pie",
        sectionPath = "",
        title = "Pie",
        fileName = "pie",
        pagePath = "pie.md",
        changed = null,
        links = PrintLinks.NONE,
        resourceLoader = PreviewResourceLoader { null },
        resources = AutoCloseable { closed += documentId },
    )

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** `print.js` says that the page is ready, with the images that could not be loaded */
    private fun ready(missing: String = "[]") {
        printer.runs.single().bridge.ready(missing)
        idle()
    }

    @Test
    fun `a prepared page goes to the print system, and the run ends when the print system is done`() {
        val activity = activity()
        printer.print(activity.get(), page(), darkTheme = false)
        ready()

        assertEquals(1, sent.size)
        assertTrue(printer.isPrinting("d1"))

        sent.single().invoke()

        assertFalse(printer.isPrinting("d1"))
        assertEquals(listOf("d1"), closed)
    }

    @Test
    fun `a page prepared while the app is in the background waits until the user is back`() {
        val activity = activity()
        printer.print(activity.get(), page(), darkTheme = false)
        activity.pause().stop()
        ready()

        assertTrue(sent.isEmpty())

        activity.start().resume()
        idle()

        assertEquals(1, sent.size)
    }

    @Test
    fun `an activity that goes while the page is prepared ends the print and says so`() {
        val activity = activity()
        printer.print(activity.get(), page(), darkTheme = false)

        activity.pause().stop().destroy()

        assertFalse(printer.isPrinting("d1"))
        assertEquals(listOf("d1"), closed)
        assertEquals(activity.get().getString(R.string.print_page_cancelled), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `an activity that goes while the print system has the page ends the run too`() {
        val activity = activity()
        printer.print(activity.get(), page(), darkTheme = false)
        ready()

        activity.pause().stop().destroy()
        idle()

        assertFalse(printer.isPrinting("d1"))
        assertEquals(listOf("d1"), closed)
    }

    @Test
    fun `missing images are asked about first, and Cancel ends the print`() {
        val activity = activity()
        printer.print(activity.get(), page(), darkTheme = false)
        ready("""["Garden"]""")

        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        assertTrue(sent.isEmpty())

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()

        assertFalse(printer.isPrinting("d1"))
        assertEquals(listOf("d1"), closed)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `Print anyway sends the page to the print system`() {
        val activity = activity()
        printer.print(activity.get(), page(), darkTheme = true)
        ready("""["Garden", "Kitchen"]""")

        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()

        assertEquals(1, sent.size)
        assertTrue(printer.isPrinting("d1"))
    }

    @Test
    fun `a rotation with the question open ends the print instead of keeping the activity`() {
        val activity = activity()
        printer.print(activity.get(), page(), darkTheme = false)
        ready("""["Garden"]""")
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog

        activity.pause().stop().destroy()

        assertFalse(dialog.isShowing)
        assertFalse(printer.isPrinting("d1"))
        assertEquals(listOf("d1"), closed)
    }

    @Test
    fun `a second tap while the page prints does not print it twice`() {
        val activity = activity()
        printer.print(activity.get(), page(), darkTheme = false)
        printer.print(activity.get(), page(), darkTheme = false)

        assertEquals(1, printer.runs.size)
        // the second page is closed at once
        assertEquals(listOf("d1"), closed)

        printer.print(activity.get(), page("d2"), darkTheme = false)
        assertEquals(2, printer.runs.size)
    }

    @Test
    fun `a page the page script could not prepare ends the print with a message`() {
        val activity = activity()
        printer.print(activity.get(), page(), darkTheme = false)

        printer.runs.single().bridge.failed("TypeError")
        idle()

        assertFalse(printer.isPrinting("d1"))
        assertNotNull(ShadowToast.getLatestToast())
        assertEquals(activity.get().getString(R.string.print_page_failed), ShadowToast.getTextOfLatestToast())
    }
}
