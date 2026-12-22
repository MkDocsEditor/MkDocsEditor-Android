package de.markusressel.mkdocseditor.feature.uploads

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingState
import de.markusressel.mkdocseditor.feature.uploads.ui.pendingLabel
import de.markusressel.mkdocseditor.feature.uploads.ui.pendingPlaceholder
import de.markusressel.mkdocseditor.feature.uploads.ui.rejectionText
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class PendingTextsTest {

    private val resources = ApplicationProvider.getApplicationContext<Application>().resources

    private fun file(state: PendingState, own: Boolean = false, uploader: String? = "Anna", device: String? = "Pixel 8", reason: String? = null) =
        PendingFile(
            reservationId = "r", path = "garten/beet.jpg", own = own, state = state, size = 10, received = 0, mimeType = null,
            uploader = uploader, device = device, reason = reason,
        )

    @Test
    fun `others' files say whose upload they wait for`() {
        assertEquals("Waiting for upload from Anna (Pixel 8)", pendingLabel(resources, file(PendingState.Waiting)))
        assertEquals("Waiting for upload from Anna", pendingLabel(resources, file(PendingState.Waiting, device = null)))
        assertEquals("Waiting for upload", pendingLabel(resources, file(PendingState.Waiting, uploader = null)))
        assertEquals("Waiting for upload from this device", pendingLabel(resources, file(PendingState.Waiting, own = true)))
    }

    @Test
    fun `failed and expired files say why`() {
        assertEquals(
            "Upload from Anna failed. It is too large for the server.",
            pendingLabel(resources, file(PendingState.Failed, reason = ReservationReason.TOO_LARGE)),
        )
        assertEquals("Upload from Anna stopped. It was not sent for too long.", pendingLabel(resources, file(PendingState.Expired)))
        assertEquals("Upload failed", pendingLabel(resources, file(PendingState.Failed, own = true)))
    }

    @Test
    fun `an own file the server found malformed names the field to report`() {
        val upload = StagedUpload(
            reservationId = "a", owner = UploadOwner("host:1", "anna"), path = "a.png", sha256 = "00", size = 1,
            mimeType = "image/png", state = StagedState.Rejected, reason = ReservationReason.INVALID, message = "size",
        )
        assertEquals(
            "The app sent it in a form the server does not take (field: size). This is a bug in the app, please report it.",
            rejectionText(resources, upload),
        )
        assertEquals(
            "The app sent it in a form the server does not take. This is a bug in the app, please report it.",
            rejectionText(resources, upload.copy(message = null)),
        )
        assertEquals("It is too large for the server.", rejectionText(resources, upload.copy(reason = ReservationReason.TOO_LARGE)))
    }

    @Test
    fun `an own file whose page was deleted tells when another page links to it`() {
        val upload = StagedUpload(
            reservationId = "a", owner = UploadOwner("host:1", "anna"), path = "a.png", sha256 = "00", size = 1,
            mimeType = "image/png", state = StagedState.Rejected, reason = ReservationReason.PAGE_DELETED,
        )
        assertEquals("No page uses this file any more.", rejectionText(resources, upload))
        assertEquals(
            "The page you added this file to was deleted. Another page links to the file: once that page is on the server, you can try again.",
            rejectionText(resources, upload.copy(addedLinks = listOf(LinkingPage("beet", "actor", "beet.md", "a.png")))),
        )
    }

    @Test
    fun `the placeholder is a PNG`() {
        val png = pendingPlaceholder("Waiting for upload from Anna (Pixel 8)", 0.5f)

        assertTrue(png.size > 8)
        assertEquals(0x89.toByte(), png[0])
        assertEquals('P'.code.toByte(), png[1])
    }
}
