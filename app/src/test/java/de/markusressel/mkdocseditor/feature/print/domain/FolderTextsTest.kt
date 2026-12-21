package de.markusressel.mkdocseditor.feature.print.domain

import de.markusressel.mkdocseditor.feature.filebrowser.data.DocumentData
import kotlinx.coroutines.test.runTest
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals

class FolderTextsTest {

    private fun doc(id: String) = DocumentData(0, id, id, 0, Date(MODTIME), "$id/", null, false)

    private val local = mutableMapOf<String, LocalText>()
    private val stored = mutableMapOf<String, StoredText>()
    private val answers = mutableMapOf<String, ServerText>()
    private val asked = mutableListOf<String>()

    private suspend fun texts(vararg ids: String, progress: (Int) -> Unit = {}) = folderTexts(
        documents = ids.map(::doc),
        local = { local[it.id] },
        server = { asked += it.id; answers[it.id] ?: ServerText.Text("server ${it.id}") },
        stored = { stored[it.id] },
        progress = progress,
    )

    @Test
    fun `a page with unsynced edits prints its local text, the others the server's`() = runTest {
        local["a"] = LocalText("local a", unsynced = true)
        local["b"] = LocalText("old local b", unsynced = false)

        val result = texts("a", "b")

        assertEquals(mapOf("a" to "local a", "b" to "server b"), result.texts)
        assertEquals(listOf("b"), asked)
    }

    @Test
    fun `once the server is out of reach the other pages come from the device alone`() = runTest {
        answers["a"] = ServerText.Unavailable(UnavailableReason.OFFLINE)
        stored["a"] = StoredText("stored a", modtime = 0)
        local["b"] = LocalText("local b", unsynced = false)

        val result = texts("a", "b", "c")

        assertEquals(listOf("a"), asked)
        assertEquals(mapOf("a" to "stored a", "b" to "local b"), result.texts)
        assertEquals(listOf("c" to UnavailableReason.OFFLINE), result.unavailable.map { it.first.id to it.second })
    }

    @Test
    fun `a refusing server is not asked again either`() = runTest {
        answers["a"] = ServerText.Unavailable(UnavailableReason.REFUSED)

        val result = texts("a", "b")

        assertEquals(listOf("a"), asked)
        assertEquals(listOf(UnavailableReason.REFUSED, UnavailableReason.REFUSED), result.unavailable.map { it.second })
    }

    @Test
    fun `a page gone from the server says so, and the next page is still asked for`() = runTest {
        answers["a"] = ServerText.Unavailable(UnavailableReason.GONE)

        val result = texts("a", "b")

        assertEquals(listOf("a", "b"), asked)
        assertEquals(listOf("a" to UnavailableReason.GONE), result.unavailable.map { it.first.id to it.second })
        assertEquals(mapOf("b" to "server b"), result.texts)
    }

    @Test
    fun `a stored text fetched at the modtime the tree has is taken without asking the server`() = runTest {
        stored["a"] = StoredText("stored a", modtime = MODTIME)
        stored["b"] = StoredText("old b", modtime = MODTIME - 1)

        val result = texts("a", "b")

        assertEquals(listOf("b"), asked)
        assertEquals(mapOf("a" to "stored a", "b" to "server b"), result.texts)
    }

    @Test
    fun `unsynced edits win over a current stored text`() = runTest {
        stored["a"] = StoredText("stored a", modtime = MODTIME)
        local["a"] = LocalText("local a", unsynced = true)

        assertEquals(mapOf("a" to "local a"), texts("a").texts)
    }

    @Test
    fun `the progress counts every page`() = runTest {
        val progress = mutableListOf<Int>()

        texts("a", "b", "c") { progress += it }

        assertEquals(listOf(1, 2, 3), progress)
    }

    private companion object {
        const val MODTIME = 1_700_000_000_000L
    }
}
