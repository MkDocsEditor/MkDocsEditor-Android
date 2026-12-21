package de.markusressel.mkdocseditor.feature.print.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewResourceLoader
import de.markusressel.mkdocseditor.feature.print.domain.FolderPrint
import de.markusressel.mkdocseditor.feature.print.domain.PrintLinks
import de.markusressel.mkdocseditor.feature.print.domain.PrintFolderUseCase
import de.markusressel.mkdocseditor.feature.print.domain.PrintHeader
import de.markusressel.mkdocseditor.feature.print.domain.UnavailablePage
import de.markusressel.mkdocseditor.feature.print.domain.UnavailableReason
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/**
 * The life of a folder print around its dialog and the activity (docs/pdf.md of the backend, section 7). The WebView
 * renders nothing under Robolectric, so these follow the print up to the rendering of the pages.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class FolderPrinterTest {

    private var outcome = CompletableDeferred<PrintFolderUseCase.Outcome>()
    private var progress: ((Int, Int) -> Unit)? = null
    private var collected = 0
    private val closed = mutableListOf<String>()
    private val printer = FolderPrinter(
        sender = { _, _, _, _, _ -> error("nothing reaches the print system in these tests") },
        collect = { _, onProgress ->
            collected++
            progress = onProgress
            outcome.await()
        },
    )

    private fun activity(): ActivityController<ComponentActivity> =
        Robolectric.buildActivity(ComponentActivity::class.java).setup()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun emptyFolder() = FolderPrint(
        sectionId = "s1",
        title = "Kitchen",
        folder = PrintHeader("Kitchen", "Kitchen"),
        pages = emptyList(),
        unavailable = listOf(UnavailablePage("Soup", UnavailableReason.OFFLINE, firstLevel = true)),
        allPages = 1,
        subfolders = false,
        overPages = false,
        links = PrintLinks.NONE,
        resourceLoader = PreviewResourceLoader { null },
        resources = AutoCloseable { closed += "s1" },
    )

    @Test
    fun `the dialog follows the pages being got`() {
        val activity = activity()
        printer.print(activity.get(), "s1", "Kitchen")
        idle()

        progress!!(2, 5)
        idle()

        assertEquals(FolderPrintState("Kitchen", FolderPrintStep.Collecting(2, 5)), printer.state.value)
    }

    @Test
    fun `a folder without pages it could get says so, and has nothing to print`() {
        val activity = activity()
        printer.print(activity.get(), "s1", "Kitchen")
        outcome.complete(PrintFolderUseCase.Outcome.Ready(emptyFolder()))
        idle()

        val step = printer.state.value!!.step as FolderPrintStep.Ready
        assertTrue(step.plan.printed.isEmpty())
        assertEquals(listOf("Soup"), step.plan.unavailable.map { it.title })

        printer.confirm()
        idle()

        assertEquals(step, printer.state.value!!.step)
    }

    @Test
    fun `Cancel closes the dialog and lets go of the pages`() {
        val activity = activity()
        printer.print(activity.get(), "s1", "Kitchen")
        outcome.complete(PrintFolderUseCase.Outcome.Ready(emptyFolder()))
        idle()

        printer.cancel()

        assertNull(printer.state.value)
        assertEquals(listOf("s1"), closed)
        assertTrue(printer.runs.isEmpty())
    }

    @Test
    fun `a folder that could not be got ends the print with a message`() {
        val activity = activity()
        printer.print(activity.get(), "s1", "Kitchen")
        outcome.complete(PrintFolderUseCase.Outcome.Failed(R.string.print_folder_unknown))
        idle()

        assertNull(printer.state.value)
        assertEquals(activity.get().getString(R.string.print_folder_unknown), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `an activity that goes while the pages are got ends the print and says so`() {
        val activity = activity()
        printer.print(activity.get(), "s1", "Kitchen")
        idle()

        activity.pause().stop().destroy()
        outcome.complete(PrintFolderUseCase.Outcome.Ready(emptyFolder()))
        idle()

        assertNull(printer.state.value)
        assertTrue(printer.runs.isEmpty())
        assertEquals(activity.get().getString(R.string.print_page_cancelled), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `a second folder waits until the dialog of the first is closed`() {
        val activity = activity()
        printer.print(activity.get(), "s1", "Kitchen")
        printer.print(activity.get(), "s2", "Garden")
        idle()

        assertEquals(1, collected)
        assertEquals("Kitchen", printer.state.value!!.title)

        printer.cancel()
        printer.print(activity.get(), "s2", "Garden")
        idle()

        assertEquals(2, collected)
        assertEquals("Garden", printer.state.value!!.title)
    }
}
