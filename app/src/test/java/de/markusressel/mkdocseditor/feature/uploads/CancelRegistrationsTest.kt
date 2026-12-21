package de.markusressel.mkdocseditor.feature.uploads

import de.markusressel.mkdocseditor.feature.backendconfig.common.data.RegisteredFile
import de.markusressel.mkdocseditor.feature.uploads.domain.cancelRegistrations
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Discarding the files of another account cancels its registrations on the server, as far as it can */
class CancelRegistrationsTest {

    private val api = FakeReservationApi()

    @Test
    fun `each registration is cancelled with the hash of its file`() = runTest {
        val cancelled = cancelRegistrations(api, listOf(RegisteredFile("a", "aaaa"), RegisteredFile("b", "bbbb")))

        assertEquals(2, cancelled)
        assertEquals(mapOf<String, String?>("a" to "aaaa", "b" to "bbbb"), api.cancelledWithHash)
    }

    @Test
    fun `a refused cancel does not stop the others`() = runTest {
        api.cancelRefused += "a"

        val cancelled = cancelRegistrations(api, listOf(RegisteredFile("a", "aaaa"), RegisteredFile("b", "bbbb")))

        assertEquals(1, cancelled)
        assertEquals(listOf("b"), api.cancelled)
    }

    @Test
    fun `offline nothing is cancelled and nothing fails`() = runTest {
        api.cancelUnreachable = true

        assertEquals(0, cancelRegistrations(api, listOf(RegisteredFile("a", "aaaa"))))
    }
}
