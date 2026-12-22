package de.markusressel.mkdocsrestclient.reservation

import de.markusressel.mkdocsrestclient.RequestManager
import de.markusressel.mkdocsrestclient.RequestTarget
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import de.markusressel.mkdocsrestclient.moshi
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReservationApiTest {

    private val server = MockWebServer()
    private val api = ReservationApiImpl(RequestManager { RequestTarget(server.url("/").toString()) })
    private val requests = mutableListOf<RecordedRequest>()
    private var answer: MockResponse = MockResponse.Builder().code(204).build()

    private lateinit var file: File
    private val content = ByteArray(10_000) { (it % 251).toByte() }

    @BeforeTest
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(requests) { requests += request }
                return answer
            }
        }
        server.start()
        file = Files.createTempFile("staged", ".bin").toFile().apply { writeBytes(content) }
    }

    @AfterTest
    fun stop() {
        server.close()
        file.delete()
    }

    private fun answer(code: Int, body: String? = null, header: Pair<String, String>? = null) {
        answer = MockResponse.Builder().code(code).apply {
            body?.let { body(it) }
            header?.let { addHeader(it.first, it.second) }
        }.build()
    }

    @Test
    fun `a registration sends the items as the backend expects them, without empty fields`() = runTest {
        answer(200, """{"results": [{"reservationId": "5b0c", "state": "registered", "path": "garten/bild-3fa2.jpg", "id": "4471", "renamed": false, "received": 0}]}""")

        val result = api.registerReservations(
            ReservationRequestModel(
                device = "Pixel 8",
                items = listOf(
                    ReservationItemModel(
                        reservationId = "5b0c", type = "resource", path = "garten/bild-3fa2.jpg", sha256 = "9f86",
                        size = 1834201, mimeType = "image/jpeg", mode = "create",
                        documents = listOf(ReservationDocumentModel(id = "1893", epoch = "k2", actorId = "a1f3", path = "garten/beete.md", destination = "bild-3fa2.jpg")),
                    )
                ),
            )
        ).get()

        val request = requests.single()
        assertEquals("POST", request.method)
        assertEquals("/reservations/", request.url.encodedPath)
        val json = assertNotNull(moshi.adapter(Map::class.java).fromJson(request.body!!.utf8()))
        assertEquals("Pixel 8", json["device"])
        val item = (json["items"] as List<*>).single() as Map<*, *>
        assertEquals(1834201.0, item["size"])
        assertEquals("create", item["mode"])
        val page = (item["documents"] as List<*>).single() as Map<*, *>
        assertEquals("a1f3", page["actorId"])
        assertEquals("1893", page["id"])
        // the server takes the uuid when there is one, so none is sent instead of null
        assertTrue("uuid" !in page)

        val registered = result.results.single()
        assertEquals(ReservationState.REGISTERED, registered.state)
        assertEquals("4471", registered.id)
        assertEquals(0L, registered.received)
    }

    @Test
    fun `a chunk names its range and sends only its bytes`() = runTest {
        answer(204, header = "Reservation-Received" to "6000")

        val result = api.sendReservationContent("5b0c", file, offset = 2000, length = 4000, totalSize = content.size.toLong()).get()

        assertEquals(ReservationContentAnswer.Received(6000), result)
        val request = requests.single()
        assertEquals("PUT", request.method)
        assertEquals("/reservations/5b0c/content/", request.url.encodedPath)
        assertEquals("bytes 2000-5999/10000", request.headers["Content-Range"])
        assertContentEquals(content.copyOfRange(2000, 6000), request.body!!.toByteArray())
    }

    @Test
    fun `the last chunk is answered with the file`() = runTest {
        answer(201, """{"type": "resource", "id": "4471", "name": "bild-3fa2.jpg", "filesize": 10000, "modtime": "2026-12-21T10:00:00Z"}""")

        val result = api.sendReservationContent("5b0c", file, 0, content.size.toLong(), content.size.toLong()).get()

        assertEquals("4471", assertIs<ReservationContentAnswer.Done>(result).resource?.id)
    }

    @Test
    fun `a file that left the tree meanwhile is answered with the result of its reservation`() = runTest {
        answer(200, """{"reservationId": "5b0c", "state": "done", "path": "garten/bild-3fa2.jpg", "id": "4471", "renamed": false}""")

        val result = assertIs<ReservationContentAnswer.Done>(api.sendReservationContent("5b0c", file, 0, 100, 10_000).get())

        assertNull(result.resource)
        assertEquals("garten/bild-3fa2.jpg", result.result?.path)
        assertEquals("4471", result.result?.id)
    }

    @Test
    fun `a conflict without a reason is no offset`() = runTest {
        answer(409, """{"code": "conflict", "message": "?", "details": {"received": 4096}}""")

        val result = assertIs<ReservationContentAnswer.Refused>(api.sendReservationContent("5b0c", file, 0, 100, 10_000).get())

        assertNull(result.reason)
    }

    @Test
    fun `a chunk at the wrong offset says where the server is`() = runTest {
        answer(409, """{"code": "conflict", "message": "wrong offset", "details": {"reason": "offset", "received": 4096}}""")

        val result = api.sendReservationContent("5b0c", file, 0, 100, content.size.toLong()).get()

        assertEquals(ReservationContentAnswer.WrongOffset(4096), result)
    }

    @Test
    fun `another conflict is no offset, though it says what the server has`() = runTest {
        answer(409, """{"code": "conflict", "message": "expired", "details": {"reason": "state", "received": 0}}""")

        val result = assertIs<ReservationContentAnswer.Refused>(api.sendReservationContent("5b0c", file, 0, 100, 10_000).get())

        assertEquals(409, result.statusCode)
        assertEquals("state", result.reason)
    }

    @Test
    fun `a wrong sha256 is a hash mismatch`() = runTest {
        answer(422, """{"code": "unprocessable", "message": "hash", "details": {"reason": "hash-mismatch"}}""")

        assertEquals(ReservationContentAnswer.HashMismatch, api.sendReservationContent("5b0c", file, 0, 100, 10_000).get())
    }

    @Test
    fun `an unknown reservation is refused, a server error fails`() = runTest {
        answer(404, """{"code": "not-found", "message": "no such reservation"}""")
        val refused = assertIs<ReservationContentAnswer.Refused>(api.sendReservationContent("5b0c", file, 0, 100, 10_000).get())
        assertEquals(404, refused.statusCode)
        assertEquals("not-found", refused.code)

        answer(503)
        val failed = api.sendReservationContent("5b0c", file, 0, 100, 10_000)
        assertNull(failed.component1())
        assertEquals(503, assertNotNull(failed.component2()).response.statusCode)
    }

    @Test
    fun `the list is read as an array and as an object`() {
        val array = parseReservationList("""[{"reservationId": "a", "state": "registered", "path": "x.png", "uploader": {"displayName": "Anna"}, "device": "Pixel 8"}]""")
        assertEquals("Anna", array.single().uploader?.displayName)

        val wrapped = parseReservationList("""{"reservations": [{"reservationId": "b", "state": "rejected", "reason": "too-large"}]}""")
        assertEquals("too-large", wrapped.single().reason)
    }

    @Test
    fun `cancelling a reservation that is gone is fine`() = runTest {
        answer(404)
        assertEquals(Unit, api.cancelReservation("5b0c").get())
        assertEquals("DELETE", requests.single().method)
        assertEquals(null, requests.single().url.queryParameter("sha256"), "an own reservation needs no hash")
    }

    @Test
    fun `the registration of another account is cancelled with the hash of the file`() = runTest {
        answer(204)
        assertEquals(Unit, api.cancelReservation("5b0c", sha256 = "9f86d08").get())
        assertEquals("/reservations/5b0c/", requests.single().url.encodedPath)
        assertEquals("9f86d08", requests.single().url.queryParameter("sha256"))
    }

    @Test
    fun `a refused cancel is an error`() = runTest {
        answer(403, """{"code": "forbidden", "message": "no", "details": {"reason": "foreign-reservation"}}""")
        assertTrue(api.cancelReservation("5b0c", sha256 = "0000").component2() != null)
    }
}
