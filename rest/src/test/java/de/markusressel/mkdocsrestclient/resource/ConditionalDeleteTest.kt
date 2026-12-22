package de.markusressel.mkdocsrestclient.resource

import de.markusressel.mkdocsrestclient.RequestManager
import de.markusressel.mkdocsrestclient.RequestTarget
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ConditionalDeleteTest {

    private val server = MockWebServer()
    private val api = ResourceApiImpl(RequestManager { RequestTarget(server.url("/").toString()) })
    private val requests = mutableListOf<RecordedRequest>()
    private var answer: MockResponse = MockResponse.Builder().code(200).build()

    @BeforeTest
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(requests) { requests += request }
                return answer
            }
        }
        server.start()
    }

    @AfterTest
    fun stop() = server.close()

    private fun answer(code: Int, body: String? = null) {
        answer = MockResponse.Builder().code(code).apply { body?.let { body(it) } }.build()
    }

    private val hash = "a".repeat(64)

    @Test
    fun `the delete carries the hash of the version the user saw`() = runTest {
        assertEquals(ConditionalDeleteAnswer.Deleted, api.deleteResourceIf("r1", hash).get())

        val request = requests.single()
        assertEquals("DELETE", request.method)
        assertEquals("/resource/r1/", request.url.encodedPath)
        assertEquals("\"sha256:$hash\"", request.headers["If-Match"])
    }

    @Test
    fun `a changed file answers with the hash it has now`() = runTest {
        val now = "b".repeat(64)
        answer(412, """{"code":"precondition-failed","message":"changed","details":{"sha256":"$now"}}""")

        assertEquals(ConditionalDeleteAnswer.Changed(now), api.deleteResourceIf("r1", hash).get())
    }

    @Test
    fun `a 412 without a hash, a file that is gone, and other errors`() = runTest {
        answer(412, """{"code":"precondition-failed","message":"changed"}""")
        assertEquals(ConditionalDeleteAnswer.Changed(null), api.deleteResourceIf("r1", hash).get())

        answer(404)
        assertEquals(ConditionalDeleteAnswer.Gone, api.deleteResourceIf("r1", hash).get())

        answer(500)
        assertEquals(ConditionalDeleteAnswer.Failed(500), api.deleteResourceIf("r1", hash).get())
    }
}
