package de.markusressel.mkdocsrestclient.sync.automerge

import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import de.markusressel.mkdocsrestclient.sync.text.applySplices
import de.markusressel.mkdocsrestclient.sync.websocket.WebsocketConnectionHandler
import de.markusressel.mkdocsrestclient.sync.websocket.WebsocketConnectionListener
import de.markusressel.mkdocsrestclient.reference.MoveResultModel
import de.markusressel.mkdocsrestclient.reservation.ReservationResponseModel
import de.markusressel.mkdocsrestclient.reservation.ReservationResultModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.toEntity
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end test against a running MkDocsEditor backend. Skipped unless these
 * Gradle properties are set:
 *
 * - `-Pmkdocs.backend.url=http://127.0.0.1:7413`
 * - `-Pmkdocs.backend.users=alice:password,bob:password` (two editors, without TOTP or passkeys)
 *
 * It edits the first document of the root section and creates and moves test documents, so
 * use a test wiki. The move test needs a backend with `POST /move/` (MkDocsEditor-Backend #49).
 * Each user signs in with a bearer session and signs out after each test, so the backend
 * should run with `server.auth.rateLimits.disabled: true`.
 */
class LiveBackendSyncTest {

    private val baseUrl = System.getProperty("mkdocs.backend.url")
    private val users = System.getProperty("mkdocs.backend.users")?.split(",")?.map {
        val (user, password) = it.split(":", limit = 2)
        TestUser(user, password)
    }

    private val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()

    /**
     * A user of the test backend. Signs in with a bearer session at first use, as the app does
     * (`POST /auth/login/` in docs/auth.md of the backend).
     */
    private inner class TestUser(val username: String, private val password: String) {
        private var token: String? = null

        val authorization: String
            get() = "Bearer " + (token ?: login().also { token = it })

        private fun login(): String {
            val body = """{"username":${jsonString(username)},"password":${jsonString(password)},""" +
                """"sessionType":"bearer","deviceName":"LiveBackendSyncTest"}"""
            val response = post("/auth/login/", body, authorization = null)
            return requireNotNull(Regex("\"token\":\\s*\"([^\"]+)\"").find(response)) {
                "no session for $username, an account with a second factor can't be used: $response"
            }.groupValues[1]
        }

        fun logout() {
            if (token == null) return
            post("/auth/logout/", "{}", authorization)
            token = null
        }
    }

    private fun jsonString(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    @AfterTest
    fun signOut() {
        users?.forEach { it.logout() }
    }

    /**
     * A session connected over a real websocket. All session calls run on one thread.
     */
    private inner class LiveClient(
        val auth: TestUser,
        documentId: String,
        store: LocalDocumentStore,
    ) : DocumentSyncSession.Listener {
        private val executor = Executors.newSingleThreadExecutor()
        var editorText: String? = null
        var peers: List<RemotePeer> = emptyList()
        var connected = false
        var closeCode: Int? = null
        var unmergeable = false

        val session = run(executor) { DocumentSyncSession(documentId, store, this) }
        private val connection = WebsocketConnectionHandler({ auth.authorization }, http)

        init {
            editorText = session.text
            connection.setListener(object : WebsocketConnectionListener {
                override fun onOpen() = executor.execute {
                    connected = true
                    session.onConnected(send = { connection.send(it) })
                }

                override fun onMessage(text: String) = executor.execute {
                    try {
                        session.onMessage(text)
                    } catch (_: UnmergeableException) {
                        unmergeable = true
                    }
                }

                override fun onClosed(code: Int?, httpStatus: Int?, throwable: Throwable?) = executor.execute {
                    connected = false
                    closeCode = code ?: httpStatus
                    session.onDisconnected()
                }
            })
        }

        private fun wsUrl(documentId: String) =
            baseUrl!!.replaceFirst("http", "ws").trimEnd('/') + "/document/$documentId/ws/"

        fun connect() {
            connection.connect(wsUrl(session.documentId))
            waitFor("${auth.username} syncing") { session.isSyncing }
        }

        fun disconnect() {
            connection.disconnect(1000, "test")
            run(executor) { session.onDisconnected() }
        }

        fun type(newText: String) = type { newText }

        /**
         * @param edit gets the current text. It runs in one step with the edit: a text that was read before could miss
         * an edit of another user that arrived since, and typing it would delete that edit.
         */
        fun type(edit: (String) -> String) = run(executor) {
            val newText = edit(session.text!!)
            assertTrue(session.onLocalTextChanged(newText))
            editorText = newText
            session.flushSync()
        }

        fun select(anchor: Int, head: Int) = run(executor) { session.updateLocalSelection(anchor, head) }

        fun <T> read(block: DocumentSyncSession.() -> T): T = run(executor) { session.block() }

        fun waitFor(what: String, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 10_000
            while (!run(executor, condition)) {
                check(System.currentTimeMillis() < deadline) { "timeout waiting for $what (close code $closeCode)" }
                Thread.sleep(20)
            }
        }

        fun close() {
            connection.disconnect(1000, "test done")
            executor.shutdown()
        }

        override fun onTextReplaced(text: String) {
            editorText = text
        }

        override fun onRemoteChange(text: String, splices: List<TextSplice>, author: String?, reveals: List<AgentReveal>) {
            assertEquals(text, editorText!!.applySplices(splices))
            editorText = text
        }

        override fun onPeersChanged(peers: List<RemotePeer>) {
            this.peers = peers
        }
    }

    private fun <T> run(executor: java.util.concurrent.ExecutorService, block: () -> T): T =
        executor.submit<T> { block() }.get(10, TimeUnit.SECONDS)

    private fun get(path: String, auth: TestUser): String {
        val request = Request.Builder()
            .url(baseUrl!!.trimEnd('/') + path)
            .header("Authorization", auth.authorization)
            .build()
        return http.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "GET $path: ${response.code}" }
            response.body.string()
        }
    }

    private fun send(method: String, path: String, auth: TestUser, json: String): String =
        send(method, path, json, auth.authorization)

    private fun post(path: String, json: String, authorization: String?): String =
        send("POST", path, json, authorization)

    private fun send(method: String, path: String, json: String, authorization: String?): String {
        val request = Request.Builder()
            .url(baseUrl!!.trimEnd('/') + path)
            .apply { if (authorization != null) header("Authorization", authorization) }
            .header("X-Requested-With", "MkDocsEditor-Android")
            .method(method, json.toRequestBody("application/json".toMediaType()))
            .build()
        return http.newCall(request).execute().use { response ->
            val body = response.body.string()
            check(response.isSuccessful) { "$method $path: ${response.code} $body" }
            body
        }
    }

    private fun idOf(json: String): String = Regex("\"id\":\\s*\"([^\"]+)\"").find(json)!!.groupValues[1]

    private fun firstDocumentId(auth: TestUser): String {
        val tree = get("/section/", auth)
        return requireNotNull(Regex("\"type\":\\s*\"document\",\\s*\"id\":\\s*\"([^\"]+)\"").find(tree)) {
            "no document in the root section"
        }.groupValues[1]
    }

    @Test
    fun `edits, presence and offline edits against a live backend`() {
        if (baseUrl == null || users == null) return
        val (aliceAuth, bobAuth) = users
        val documentId = firstDocumentId(aliceAuth)
        val dir: File = createTempDirectory("live-sync").toFile()

        try {
            val alice = LiveClient(aliceAuth, documentId, FileDocumentStore(File(dir, "alice")))
            val bob = LiveClient(bobAuth, documentId, FileDocumentStore(File(dir, "bob")))
            alice.connect()
            bob.connect()
            val start = alice.read { text!! }
            bob.waitFor("bob has the text") { bob.session.text == start }

            // concurrent edits from both users, including non-BMP characters
            alice.type("A 😀 " + start)
            bob.type { it + "B ä\n" }
            val merged = "A 😀 " + start + "B ä\n"
            alice.waitFor("alice merged") { alice.session.text == merged }
            bob.waitFor("bob merged") { bob.session.text == merged }
            assertEquals(merged, alice.editorText)
            assertEquals(merged, bob.editorText)

            // presence: bob's caret before "B"
            val caret = merged.indexOf("B ä")
            bob.select(caret, caret)
            alice.waitFor("alice sees bob") { alice.peers.any { it.username == bobAuth.username && it.selections.isNotEmpty() } }
            assertEquals(caret, alice.peers.first { it.username == bobAuth.username }.selections.first().head)

            // alice goes offline, edits, persists, and her app process "dies"
            alice.disconnect()
            alice.type { it + "offline by alice\n" }
            alice.read { persist() }
            alice.close()

            // bob edits meanwhile
            bob.type { "bob was here\n" + it }

            // alice restarts with a new store instance on the same files and reconnects
            val alice2 = LiveClient(aliceAuth, documentId, FileDocumentStore(File(dir, "alice")))
            assertEquals(merged + "offline by alice\n", alice2.editorText)
            alice2.connect()

            val expected = "bob was here\n" + merged + "offline by alice\n"
            alice2.waitFor("alice2 merged") { alice2.session.text == expected }
            bob.waitFor("bob got the offline edit") { bob.session.text == expected }
            assertEquals(expected, alice2.editorText)

            // the server's live text has both edits too
            assertEquals(expected, get("/document/$documentId/content/", aliceAuth))

            alice2.close()
            bob.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * Edits made on an older state of the document, as an editor does that has not shown a
     * remote change yet: their Automerge changes are concurrent to changes the client already has.
     */
    @Test
    fun `edits on an older state merge on a live backend`() {
        if (baseUrl == null || users == null) return
        val (alice, bob) = users
        val name = "concurrent-${System.currentTimeMillis().toString(36)}"
        val documentId = idOf(send("POST", "/document/", alice, """{"parent":"root","name":"$name"}"""))
        val a = LiveClient(alice, documentId, InMemoryDocumentStore())
        val b = LiveClient(bob, documentId, InMemoryDocumentStore())
        try {
            a.connect()
            b.connect()
            a.type("start\n")
            b.waitFor("b got the text") { b.session.text == "start\n" }

            var version = a.read { version!! }
            var baseText = a.read { text!! }
            b.type("remote start\n")
            a.waitFor("a got the remote change") { a.session.text == "remote start\n" }

            // a is still on the old state and types there, also several times in a row
            "abc".forEach { c ->
                val edit = TextSplice(baseText.length, 0, c.toString())
                version = a.read { applyLocalEdit(version, baseText, listOf(edit))!! }
                baseText = edit.applyTo(baseText)
                a.read { flushSync() }
            }

            val expected = "remote start\nabc"
            a.waitFor("a merged") { a.session.text == expected }
            b.waitFor("b merged") { b.session.text == expected }
            a.waitFor("the server has it") { get("/document/$documentId/content/", alice) == expected }
        } finally {
            a.close()
            b.close()
        }
    }

    /**
     * The document moves on the server while alice holds it offline with unsynced edits. It keeps its id, and her edits
     * merge with the link the move rewrote. A session that is connected during a move stays connected.
     */
    @Test
    fun `offline edits survive a move on the server`() {
        if (baseUrl == null || users == null) return
        val (aliceAuth, bobAuth) = users
        val dir: File = createTempDirectory("live-move").toFile()
        val suffix = System.currentTimeMillis().toString(36)

        try {
            val section = idOf(send("POST", "/section/", bobAuth, """{"parent":"root","name":"move-$suffix"}"""))
            val documentId = idOf(send("POST", "/document/", bobAuth, """{"parent":"$section","name":"page"}"""))
            val start = "# Page\n\n[home](../index.md)\n"

            // alice writes the start, goes offline and keeps editing
            val alice = LiveClient(aliceAuth, documentId, FileDocumentStore(File(dir, "alice")))
            alice.connect()
            alice.type(start)
            alice.waitFor("server has the start") { get("/document/$documentId/content/", aliceAuth) == start }
            alice.disconnect()
            alice.type(start + "offline by alice\n")
            alice.read { persist() }
            alice.close()

            // bob moves the page to the top level, which rewrites its link
            val moved = send(
                "POST", "/move/", bobAuth,
                """{"type":"document","id":"$documentId","parent":"root","name":"moved-$suffix","dryRun":false}""",
            ).toEntity<MoveResultModel>()
            assertEquals("moved-$suffix.md", moved.newPath)
            assertEquals(documentId, moved.id)
            assertEquals("[home](index.md)", moved.documents.single().edits.single().after)

            // alice comes back
            val store = FileDocumentStore(File(dir, "alice"))
            val alice2 = LiveClient(aliceAuth, documentId, store)
            assertEquals(start + "offline by alice\n", alice2.editorText)
            alice2.connect()
            val expected = "# Page\n\n[home](index.md)\noffline by alice\n"
            alice2.waitFor("alice2 merged") { alice2.session.text == expected }
            assertEquals(expected, alice2.editorText)
            alice2.waitFor("server has the offline edit") { get("/document/$documentId/content/", aliceAuth) == expected }

            // bob moves it back while alice is connected: her connection goes on, with the link rewritten
            val back = send(
                "POST", "/move/", bobAuth,
                """{"type":"document","id":"$documentId","parent":"$section","name":"page","dryRun":false}""",
            ).toEntity<MoveResultModel>()
            assertEquals(documentId, back.id)
            val expected2 = "# Page\n\n[home](../index.md)\noffline by alice\n"
            alice2.waitFor("alice2 has the rewritten link") { alice2.session.text == expected2 }
            assertTrue(alice2.connected)
            alice2.type(expected2 + "after the move\n")
            alice2.waitFor("server has the edit after the move") {
                get("/document/$documentId/content/", aliceAuth) == expected2 + "after the move\n"
            }
            assertEquals(listOf(documentId), store.ids())
            alice2.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun registerPage(id: String, path: String, copy: StoredDocument, auth: TestUser): ReservationResultModel {
        val state = Base64.getEncoder().encodeToString(copy.documentState)
        val item = """{"reservationId":"$id","type":"document","path":"$path","documentState":"$state"}"""
        return send("POST", "/reservations/", auth, """{"device":"test","items":[$item]}""").toEntity<ReservationResponseModel>().results.single()
    }

    /**
     * Alice creates a page offline and types on after the server took it, before she knows. The first answer gets lost, so
     * she registers the page once more. Nothing is lost and nothing is there twice.
     */
    @Test
    fun `a page created on the device goes on with its text`() {
        if (baseUrl == null || users == null) return
        val (aliceAuth, bobAuth) = users
        val dir: File = createTempDirectory("live-create").toFile()
        val suffix = System.currentTimeMillis().toString(36)
        val id = UUID.randomUUID().toString()

        try {
            val store = FileDocumentStore(File(dir, "alice"))
            store.create(id, "created\n", origin = null)
            val alice = LiveClient(aliceAuth, id, store)
            assertTrue(alice.read { isUnregistered })
            assertEquals(ReservationState.DONE, registerPage(id, "new-$suffix.md", store.load(id)!!, aliceAuth).state)

            alice.type("created\ntyped later\n")
            alice.read { persist() }
            val result = registerPage(id, "new-$suffix.md", store.load(id)!!, aliceAuth)
            assertEquals(ReservationState.DONE, result.state)
            assertEquals(id, result.id)
            alice.read { adopt(PageAdoption(result.epoch!!, result.heads.orEmpty())) }
            assertTrue(alice.read { hasUnsyncedChanges })

            val bob = LiveClient(bobAuth, id, FileDocumentStore(File(dir, "bob")))
            bob.connect()
            alice.connect()
            bob.waitFor("bob has all of it") { bob.session.text == "created\ntyped later\n" }
            alice.waitFor("the server confirmed it") { !alice.session.hasUnsyncedChanges }
            bob.type("bob\ncreated\ntyped later\n")
            alice.waitFor("alice has the edit of bob") { alice.editorText == "bob\ncreated\ntyped later\n" }
            assertEquals(emptyList(), alice.read { store.keptTexts(id) })
            alice.close()
            bob.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * An older version of the app was killed after it sent an edit and before it saved it, and used the number of that edit
     * again. The page was stuck then: neither side could take the changes of the other.
     */
    @Test
    fun `a page that is stuck starts over with the document of the server`() {
        if (baseUrl == null || users == null) return
        val auth = users.first()
        val dir: File = createTempDirectory("live-stuck").toFile()
        val id = UUID.randomUUID().toString()
        val clients = mutableListOf<LiveClient>()
        fun client(name: String) = LiveClient(auth, id, FileDocumentStore(File(dir, name))).also { clients += it }

        try {
            registerPage(id, "stuck-${System.currentTimeMillis().toString(36)}.md", newStoredPage(id, "start\n", null), auth)
            client("before").run {
                connect()
                waitFor("the page") { session.text == "start\n" && !session.hasUnsyncedChanges }
                read { persist() }
                close()
            }
            val copy = FileDocumentStore(File(dir, "before")).load(id)!!
            fun store(name: String, text: String) {
                val document = AutomergeTextDocument.load(copy.documentState, copy.actorId.hexToBytes())
                document.applyLocalText(text)
                FileDocumentStore(File(dir, name)).save(
                    id, StoredDocument(document.save(), copy.actorId, copy.epoch, copy.serverHeads, document.headsHex, copy.origin),
                )
            }
            store("sent", "start\nsent, not saved\n")
            store("stuck", "start\ntyped offline\n")
            client("sent").run {
                connect()
                waitFor("the server confirmed it") { !session.hasUnsyncedChanges }
            }

            val stuck = client("stuck")
            stuck.connect()
            // like the sync manager
            stuck.waitFor("one side to refuse the changes") { stuck.unmergeable || (!stuck.connected && stuck.session.startOverWhenRefused()) }
            stuck.disconnect()
            stuck.connect()

            stuck.waitFor("the edits on the server") { !stuck.session.hasUnsyncedChanges }
            assertEquals("start\ntyped offline\nsent, not saved\n", stuck.read { text })
            clients[1].waitFor("the edits on the other device") { clients[1].editorText == "start\ntyped offline\nsent, not saved\n" }
            val author = stuck.read { actorMap[lineage!!.actorId]?.username }
            assertEquals(auth.username, author)
            // the next session has another actor, whose author the others learn with its first change
            stuck.read { persist() }
            stuck.close()
            val next = client("stuck")
            next.connect()
            next.type { it + "typed later\n" }
            next.waitFor("the server confirmed it") { !next.session.hasUnsyncedChanges }
            clients[1].waitFor("the author of the edit") {
                clients[1].session.actorMap[next.session.lineage!!.actorId]?.username == auth.username
            }
        } finally {
            clients.forEach { it.close() }
            dir.deleteRecursively()
        }
    }

    /**
     * Alice created a page whose name was taken, and links to it from another page by the name she asked for. After a
     * rebase the link is of an actor the server does not know, until she registers the page again, without its text.
     */
    @Test
    fun `a page registered again without its text gets the links of a new actor rewritten`() {
        if (baseUrl == null || users == null) return
        val aliceAuth = users.first()
        val dir: File = createTempDirectory("live-rename").toFile()
        val suffix = System.currentTimeMillis().toString(36)

        fun create(path: String): Pair<String, ReservationResultModel> {
            val id = UUID.randomUUID().toString()
            return id to registerPage(id, path, newStoredPage(id, "text\n", null), aliceAuth)
        }

        try {
            create("taken-$suffix.md")
            val (id, result) = create("taken-$suffix.md")
            assertTrue(result.renamed)
            val (linking, _) = create("linking-$suffix.md")

            val store = FileDocumentStore(File(dir, "alice"))
            val alice = LiveClient(aliceAuth, linking, store)
            alice.connect()
            alice.waitFor("the page") { alice.session.text == "text\n" }
            // after the text: a character of the page that the diff keeps in the link is not hers
            alice.type("text\n[mint](taken-$suffix.md)\n")
            alice.waitFor("the server confirmed it") { !alice.session.hasUnsyncedChanges }
            alice.read { persist() }
            val link = """{"id":"$linking","actorId":"${store.load(linking)!!.actorId}","path":"linking-$suffix.md","destination":"taken-$suffix.md"}"""
            val item = """{"reservationId":"$id","type":"document","path":"taken-$suffix.md","documents":[$link]}"""
            val again = send("POST", "/reservations/", aliceAuth, """{"device":"test","items":[$item]}""").toEntity<ReservationResponseModel>().results.single()

            assertEquals(ReservationState.DONE, again.state)
            assertEquals(result.path, again.path)
            alice.waitFor("the link leads to the page") { alice.editorText == "text\n[mint](${result.path})\n" }
            alice.close()
        } finally {
            dir.deleteRecursively()
        }
    }
}
