package de.markusressel.mkdocsrestclient

import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

class DownloadRevalidatedTest {

    private var etag: String? = "\"v1\""
    private var body = "first"
    private val ifNoneMatch = mutableListOf<String?>()

    private val server = MockWebServer()

    private val requestManager = RequestManager { RequestTarget(server.url("/").toString()) }

    @BeforeTest
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val asked = request.headers["If-None-Match"].also { ifNoneMatch += it }
                val response = MockResponse.Builder()
                etag?.let { response.addHeader("ETag", it) }
                return if (asked != null && asked == etag) response.code(304).build() else response.code(200).body(body).build()
            }
        }
        server.start()
    }

    @AfterTest
    fun stop() = server.close()

    private suspend fun download(cached: CachedDownload?, maxBytes: Long = 1024) =
        requestManager.downloadRevalidated("/model/", cached, maxBytes)

    @Test
    fun `a file that did not change is not downloaded again, a changed one is`() = runTest {
        val first = download(cached = null).get()
        assertContentEquals("first".toByteArray(), first.bytes)
        assertEquals("\"v1\"", first.etag)

        assertSame(first, download(cached = first).get())

        etag = "\"v2\""
        body = "second"
        val second = download(cached = first).get()
        assertContentEquals("second".toByteArray(), second.bytes)
        assertEquals("\"v2\"", second.etag)

        assertEquals(listOf(null, "\"v1\"", "\"v1\""), ifNoneMatch)
    }

    @Test
    fun `without an ETag the file is downloaded every time`() = runTest {
        etag = null
        val fresh = download(CachedDownload("old".toByteArray(), etag = null)).get()
        assertContentEquals("first".toByteArray(), fresh.bytes)
        assertNull(ifNoneMatch.single())
    }

    @Test
    fun `a file larger than allowed fails instead of filling the memory`() = runTest {
        body = "x".repeat(2000)
        val (_, error) = download(cached = null, maxBytes = 1000)
        assertIs<ResponseTooLargeException>(error?.exception)
        assertContentEquals(body.toByteArray(), download(cached = null, maxBytes = 2000).get().bytes)
    }
}
