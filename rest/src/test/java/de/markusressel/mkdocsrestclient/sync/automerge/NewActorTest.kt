package de.markusressel.mkdocsrestclient.sync.automerge

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A stored copy can lack changes of its actor that the server has: the app was killed right after it sent them, or the copy
 * is from a backup. Automerge never merges two different changes with the same actor and number.
 */
class NewActorTest {

    @TempDir
    lateinit var directory: File

    private fun newServer() = FakeSyncServer("start\n").apply {
        onRefused = { session -> if (session.startOverWhenRefused()) connect(session) }
    }

    private var server = newServer()

    /** one phone, its copy survives the app */
    private inner class Phone(name: String) {
        val folder = File(directory, name)
        val store get() = FileDocumentStore(folder)

        /** the disk is full for the sessions opened from now on */
        var full = false
        val lineages = mutableListOf<CopyLineage>()
        val added = mutableListOf<CopyLineage>()
        var connection: FakeSyncServer.Connection? = null
        lateinit var session: DocumentSyncSession

        fun open() = apply {
            val files = store
            val disk = object : LocalDocumentStore by files {
                override fun update(documentId: String, change: (StoredDocument?) -> StoredDocument) {
                    if (full) throw IOException("No space left on device")
                    files.update(documentId, change)
                }
            }
            session = DocumentSyncSession(server.documentId, disk, object : DocumentSyncSession.Listener {
                override fun onLineageChanged(lineage: CopyLineage) { lineages += lineage }
                override fun onActorAdded(lineage: CopyLineage) { added += lineage }
            }, origin = "wiki:443")
        }

        fun connect() = apply { connection = server.connect(session) }

        /** @param until ends it before everything arrived */
        fun sync(until: () -> Boolean = { false }) {
            session.flushSync()
            // like the sync manager
            while (true) {
                try {
                    while (!until() && server.pumpOnce()) Unit
                    return
                } catch (_: UnmergeableException) {
                    server.disconnect(connection!!)
                    connect()
                }
            }
        }

        fun type(text: String) = assertTrue(session.onLocalTextChanged(session.text + text))

        /** the app ends without writing the copy */
        fun kill() {
            connection?.let(server::disconnect)
            connection = null
        }

        fun close() {
            session.persist()
            kill()
        }

        fun copy() = store.load(server.documentId)!!

        fun kept() = store.keptTexts(server.documentId).map { it.text }
    }

    private val phone by lazy { Phone("phone") }

    private fun synced() = phone.apply {
        open().connect().sync()
        close()
    }

    private fun actorsInDocument() = server.document.changesSince(emptyList()).mapTo(mutableSetOf()) { it.actorId }

    @Test
    fun `the app is killed after it sent an edit, and what is typed offline then arrives too`() {
        synced().open().connect()
        phone.type("sent, not saved\n")
        phone.sync()
        phone.kill()

        phone.open().type("typed offline\n")
        phone.close()
        phone.open().connect().sync()

        assertEquals(0, server.refused)
        assertEquals(emptyList(), phone.lineages, "merged, not rebased")
        assertEquals(server.document.text, phone.session.text)
        assertEquals(setOf("start", "sent, not saved", "typed offline", ""), server.document.text.lines().toSet())
        assertFalse(phone.session.hasUnsyncedChanges)
    }

    @Test
    fun `the app is killed after it sent an edit, and the user types before the first answer of the server`() {
        synced().open().connect()
        phone.type("sent, not saved\n")
        phone.sync()
        phone.kill()

        phone.open().connect().type("typed at once\n")
        phone.sync()

        assertEquals(0, server.refused)
        assertEquals(setOf("start", "sent, not saved", "typed at once", ""), server.document.text.lines().toSet())
    }

    @Test
    fun `only a session with edits adds an actor to the page`() {
        synced()
        val before = actorsInDocument()
        repeat(5) {
            phone.open().connect().sync()
            phone.close()
        }
        assertEquals(before, actorsInDocument())
        assertEquals(1, server.boundActors.size)
        assertTrue(phone.added.isEmpty())
        assertEquals(emptyList(), phone.copy().formerActors)

        phone.open().connect()
        val actor = phone.session.lineage!!.actorId
        phone.type("one\n")
        phone.type("two\n")
        phone.sync()
        assertEquals(before + actor, actorsInDocument())
        assertEquals(CopyLineage(actor, "epoch-1", keepsHistory = true), phone.added.single())
        assertEquals("user", server.boundActors[actor])
    }

    @Test
    fun `edits that wait keep their actor, and the copy knows all of them`() {
        val first = synced().copy().actorId
        phone.open().type("one\n")
        phone.close()
        val second = phone.copy().actorId
        phone.open().type("two\n")
        phone.close()

        assertEquals(listOf(first, second), phone.copy().formerActors)
        assertEquals(3, (phone.copy().formerActors + phone.copy().actorId).toSet().size)
        phone.open().connect().sync()
        assertEquals("start\none\ntwo\n", server.document.text)
        assertTrue(actorsInDocument().containsAll(listOf(second, phone.copy().actorId)))
    }

    @Test
    fun `the number of former actors has a limit, the newest stay`() {
        val all = (1..200).map { "a$it" }
        val former = all.fold(emptyList<String>()) { list, actor -> list.withFormer(actor) }
        assertEquals(all.takeLast(99), former)
        assertEquals(listOf("b", "a"), listOf("a", "b").withFormer("a"))
    }

    @Test
    fun `a page the server does not have keeps its actor`() {
        phone.store.create(server.documentId, "new\n", "wiki:443")
        val actor = phone.copy().actorId
        phone.open().type("more\n")
        phone.close()
        assertEquals(actor, phone.copy().actorId)
        assertEquals(setOf(actor), AutomergeTextDocument.load(phone.copy().documentState).changesSince(emptyList()).map { it.actorId }.toSet())
    }

    private fun StoredDocument.typed(text: String, lastEditAt: Long? = null): StoredDocument {
        val document = AutomergeTextDocument.load(documentState, actorId.hexToBytes())
        document.applyLocalText(text)
        return StoredDocument(document.save(), actorId, epoch, serverHeads, document.headsHex, origin, lastEditAt = lastEditAt)
    }

    /** a copy as the app made it before: the unsent edits have the numbers of changes that the server has */
    private fun stuck(copy: StoredDocument, sent: String, unsent: String) {
        Phone("other").apply {
            store.save(server.documentId, copy.typed(sent))
            open().connect().sync()
            kill()
        }
        assertEquals(sent, server.document.text)
        phone.store.save(server.documentId, copy.typed(unsent, lastEditAt = 5_000))
    }

    @Test
    fun `a stuck page comes out by itself`() {
        stuck(synced().copy(), sent = "start\nsent, not saved\n", unsent = "start\ntyped offline\n")

        phone.open().connect().sync()

        assertEquals("start\ntyped offline\nsent, not saved\n", server.document.text)
        assertEquals(server.document.text, phone.session.text)
        assertFalse(phone.session.hasUnsyncedChanges)
        val lineage = phone.lineages.last()
        assertEquals(phone.session.lineage!!.actorId, lineage.actorId)
        assertEquals(5_000, lineage.lastEditAt)
        assertTrue(lineage.keepsHistory)
        assertEquals(emptyList(), phone.kept())
        phone.type("more\n")
        phone.close()
        phone.open().connect().sync()
        assertEquals("start\ntyped offline\nsent, not saved\nmore\n", server.document.text)
    }

    @Test
    fun `a stuck page comes out when the server notices it first`() {
        stuck(synced().copy(), sent = "start\nsent, not saved\n", unsent = "start\ntyped offline\n")

        server.refusesNext = true
        phone.open().connect().sync()

        assertEquals(1, server.refused)
        assertEquals("start\ntyped offline\nsent, not saved\n", server.document.text)
        assertNull(server.receivedHellos.last().epoch)
    }

    @Test
    fun `an edit that the server got but did not confirm is not there twice`() {
        // sent and saved, but the app ended before the answer: the server has more than the copy knows
        synced().open().connect().type("sent and saved\n")
        phone.session.persist()
        phone.sync()
        phone.kill()
        stuck(
            phone.copy(), sent = "start\nsent and saved\nfrom the backup\n", unsent = "start\nsent and saved\ntyped offline\n",
        )

        phone.open().connect().sync()

        assertEquals("start\nsent and saved\ntyped offline\nfrom the backup\n", server.document.text)
    }

    @Test
    fun `the app is killed right after a stuck page sent its edits, and they are there once`() {
        stuck(synced().copy(), sent = "start\nsent, not saved\n", unsent = "start\ntyped offline\n")
        phone.open().connect().sync(until = { "typed offline" in server.document.text })
        phone.kill()

        phone.open().connect().sync()

        assertEquals("start\ntyped offline\nsent, not saved\n", server.document.text)
        assertEquals(server.document.text, phone.session.text)
    }

    @Test
    fun `the rebased copy is on the disk before the first message with its edits goes out`() {
        stuck(synced().copy(), sent = "start\nsent, not saved\n", unsent = "start\ntyped offline\n")
        val stored = mutableListOf<Boolean>()
        server.onSent = { message ->
            if (phone.lineages.isNotEmpty() && "sync" in message) stored += phone.copy().actorId == phone.lineages.last().actorId
        }

        phone.open().connect().sync()

        assertTrue(stored.isNotEmpty())
        assertTrue(stored.all { it }, "$stored")
    }

    @Test
    fun `the writers of a part are found behind characters of two units`() {
        val (other, linking, last) = List(3) { randomActorId() }
        var state = AutomergeTextDocument.create("", randomActorId().hexToBytes()).use { it.save() }
        listOf(other to "\uD83C\uDF31\uD83C\uDF31 ", linking to "\uD83C\uDF31\uD83C\uDF31 [\uD83C\uDF31](a.md)", last to "\uD83C\uDF31\uD83C\uDF31 [\uD83C\uDF31](a.md) end").forEach { (actor, text) ->
            state = AutomergeTextDocument.load(state, actor.hexToBytes()).use {
                it.applyLocalText(text)
                it.save()
            }
        }

        AutomergeTextDocument.load(state).use {
            assertEquals(setOf(linking), it.writersOf("[\uD83C\uDF31](a.md)"))
            assertEquals(emptySet(), it.writersOf("b.md"))
        }
    }

    @Test
    fun `the app is killed right after it sent its edits to a new history, and they are there once`() {
        synced().open().type("typed offline\n")
        phone.close()
        server.restartWithLostState("start\nof the server\n")
        phone.open().connect().sync(until = { "typed offline" in server.document.text })
        phone.kill()
        val sent = server.document.text

        phone.open().connect().sync()

        assertEquals(sent, server.document.text)
        assertEquals(listOf("", "of the server", "start", "typed offline"), sent.lines().sorted())
    }

    @Test
    fun `without space for the rebased copy its edits are sent, and it is written later`() {
        stuck(synced().copy(), sent = "start\nsent, not saved\n", unsent = "start\ntyped offline\n")
        phone.full = true

        phone.open().connect().sync()

        assertEquals("start\ntyped offline\nsent, not saved\n", server.document.text)
        assertTrue(phone.copy().hasUnsyncedChanges, "the old copy")
        phone.full = false
        phone.session.persist()
        assertEquals(phone.session.lineage!!.actorId, phone.copy().actorId)
        assertFalse(phone.copy().hasUnsyncedChanges)
    }

    @Test
    fun `starting over is tried once until the server has the edits`() {
        stuck(synced().copy(), sent = "start\nsent, not saved\n", unsent = "start\ntyped offline\n")
        phone.open().connect()
        fun refuse(message: String) = phone.session.run {
            onMessage("""{"type":"error","code":"bad-request","message":"$message"}""")
            startOverWhenRefused()
        }
        assertFalse(refuse("invalid sync message"))
        assertTrue(refuse("unable to apply the sync message"))
        server.disconnect(phone.connection!!)
        phone.connect()
        assertFalse(phone.session.startOverWhenRefused(), "that was the connection before")
        // the document of the server, and nothing else
        server.pumpOnce()
        assertEquals("start\ntyped offline\nsent, not saved\n", phone.session.text)
        assertFalse(refuse("unable to apply the sync message"))

        phone.sync()
        assertTrue(refuse("unable to apply the sync message"), "the server got the edits since")
    }

    @Test
    fun `two phones with the same backup have the unsent text once, and both can go on`() {
        synced().open().type("unsent\n")
        phone.close()
        phone.folder.copyRecursively(File(directory, "new"))
        val new = Phone("new")

        phone.open().connect().sync()
        phone.type("old phone\n")
        phone.sync()
        new.open().type("new phone\n")
        new.connect().sync()
        phone.sync()

        assertEquals(0, server.refused)
        assertEquals(phone.session.text, new.session.text)
        assertEquals(listOf("", "new phone", "old phone", "start", "unsent"), server.document.text.lines().sorted())
    }

    @Test
    fun `a new history has none of the former actors`() {
        synced().open().type("unsent\n")
        phone.close()
        server.restartWithLostState("start\n")
        phone.open().connect().sync()
        phone.close()
        assertEquals("start\nunsent\n", server.document.text)
        assertEquals(emptyList(), phone.copy().formerActors)
        assertFalse(phone.lineages.last().keepsHistory)
    }

    @Test
    fun `the hashes of changes are read from their bytes, also of compressed ones`() {
        val document = AutomergeTextDocument.create("start\n", "ab".repeat(16).hexToBytes())
        repeat(3) { document.applyLocalText(document.text + "a long line $it ".repeat(100) + "\n") }
        val headers = document.changesSince(emptyList())
        assertEquals(4, headers.size)
        assertEquals(document.headsHex, listOf(headers.last().hash))
        assertEquals(headers.dropLast(1).map { it.hash }, headers.drop(1).map { it.dependencies.single() })
        assertEquals(headers.takeLast(2).map { it.hash }, document.changesSince(listOf(headers[1].hash)).map { it.hash })
    }

    @Test
    fun `random - two phones type, send, save, are killed and restored from a backup`() {
        repeat(300) { round ->
            val random = Random(round)
            server = newServer()
            val phones = listOf(Phone("round-$round/a"), Phone("round-$round/b"))
            phones[0].apply { open().connect().sync(); close() }
            phones[0].folder.copyRecursively(phones[1].folder)
            phones.forEach { it.open() }
            // what was saved or arrived must stay
            val safe = mutableSetOf<String>()
            val typed = phones.associateWith { mutableListOf<String>() }
            var next = 0
            repeat(25) {
                val phone = phones.random(random)
                val lines = typed.getValue(phone)
                when (random.nextInt(8)) {
                    0, 1, 2 -> "line-${next++}".let { phone.type("$it\n"); lines += it }
                    3 -> { phone.session.persist(); safe += lines }
                    4 -> { if (phone.connection == null) phone.connect(); phone.sync(); safe += lines }
                    5 -> { phone.kill(); phone.open(); lines.clear() }
                    6 -> { phone.close(); safe += lines; phone.open() }
                    7 -> phone.kill()
                }
            }
            phones.forEach { it.kill(); it.connect(); it.sync() }
            phones.forEach { it.sync() }
            val lines = server.document.text.lines()
            safe.forEach { line -> assertEquals(1, lines.count { it == line }, "round $round: $line in $lines") }
            phones.forEach { assertEquals(server.document.text, it.session.text, "round $round") }
            assertEquals(0, server.refused)
            phones.forEach { it.close() }
        }
    }
}
