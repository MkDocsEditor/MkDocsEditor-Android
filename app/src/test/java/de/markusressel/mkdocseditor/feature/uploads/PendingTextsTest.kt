package de.markusressel.mkdocseditor.feature.uploads

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingState
import de.markusressel.mkdocseditor.feature.uploads.ui.pendingLabel
import de.markusressel.mkdocseditor.feature.uploads.ui.pendingPlaceholder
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
    fun `the placeholder is a PNG`() {
        val png = pendingPlaceholder("Waiting for upload from Anna (Pixel 8)", 0.5f)

        assertTrue(png.size > 8)
        assertEquals(0x89.toByte(), png[0])
        assertEquals('P'.code.toByte(), png[1])
    }
}
