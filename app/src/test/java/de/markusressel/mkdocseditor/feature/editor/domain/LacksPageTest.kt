package de.markusressel.mkdocseditor.feature.editor.domain

import android.app.Application
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.TestHttpServer
import de.markusressel.mkdocsrestclient.MkDocsRestClient
import de.markusressel.mkdocsrestclient.RequestManager
import de.markusressel.mkdocsrestclient.RequestTarget
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What counts as "the server deleted the page": only a 404 of the backend itself, which has an error code */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class LacksPageTest {

    private val server = TestHttpServer()
    private val client = MkDocsRestClient(RequestManager { RequestTarget("http://127.0.0.1:${server.port}/") })

    @After
    fun stopServer() = server.stop()

    private fun lacksPage(status: Int, body: String): Boolean {
        server.answer = { status to body }
        return runBlocking { client.lacksPage("page") }
    }

    @Test
    fun `a 404 with the error code of the backend counts`() {
        assertTrue(lacksPage(404, """{"code":"not-found","message":"no such document"}"""))
    }

    @Test
    fun `a 404 of a proxy, or any other error, does not`() {
        assertFalse(lacksPage(404, "<html>404 page not found</html>"))
        assertFalse(lacksPage(404, """{"message":"Not Found"}"""))
        assertFalse(lacksPage(410, """{"code":"not-found","message":"gone"}"""))
        assertFalse(lacksPage(500, """{"code":"internal","message":"broken"}"""))
    }
}
