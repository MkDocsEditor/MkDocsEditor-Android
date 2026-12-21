package de.markusressel.mkdocseditor.feature.filebrowser.ui

import com.github.kittinunf.fuel.core.FuelError
import de.markusressel.mkdocseditor.R
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.fuel.core.requests.DefaultBody
import java.io.ByteArrayInputStream
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CreateConflictTest {

    private fun fuelError(status: Int, body: String) = FuelError.wrap(
        RuntimeException("HTTP $status"),
        Response(
            url = URL("http://localhost/document/"),
            statusCode = status,
            body = DefaultBody.from({ ByteArrayInputStream(body.toByteArray()) }, { body.length.toLong() }),
        ),
    )

    @Test
    fun `a path a file on its way holds is named`() {
        val error = fuelError(409, """{"code":"conflict","message":"garden is reserved","details":{"reason":"exists","path":"garden","reserved":true}}""")

        assertEquals(BrowserMessage.PathReserved("garden"), createConflictMessage(error))
    }

    @Test
    fun `a name that is taken says so`() {
        val error = fuelError(409, """{"code":"conflict","message":"garden exists","details":{"reason":"exists","path":"garden"}}""")

        assertEquals(BrowserMessage.Text(R.string.new_item_name_exists), createConflictMessage(error))
    }

    @Test
    fun `other errors are left to the screen`() {
        assertNull(createConflictMessage(fuelError(500, """{"code":"internal","message":"boom"}""")))
        assertNull(createConflictMessage(fuelError(409, "Conflict")))
        assertNull(createConflictMessage(fuelError(409, """{"code":"conflict","details":{"reason":"invalid-name"}}""")))
    }
}
