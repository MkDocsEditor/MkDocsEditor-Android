package de.markusressel.mkdocseditor.service

import java.io.IOException
import de.markusressel.mkdocsrestclient.sync.automerge.UnreadableCopyException
import de.markusressel.mkdocseditor.service.UploadUnsyncedChanges.Outcome
import de.markusressel.mkdocseditor.service.UploadUnsyncedChanges.Result
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class UploadUnsyncedChangesTest {

    private val pending = linkedSetOf<String>()
    private val origins = mutableMapOf<String, String?>()
    private val uploaded = mutableListOf<String>()
    private var scans = 0
    private var outcome: (String) -> Outcome = { Outcome.Done }
    private val tooLarge = mutableListOf<String>()

    private fun documents(vararg ids: String) {
        ids.forEach {
            pending += it
            origins[it] = "server"
        }
    }

    private var selected = true
    private val deleted = mutableListOf<String>()

    private val wiki = object : UploadUnsyncedChanges.Source {
        override val origin = "server"
        override val isSelected get() = selected
        override fun pending() = pending.toSet()
        override suspend fun scan() {
            scans++
        }

        override fun originOf(documentId: String) = origins[documentId]
        override suspend fun upload(documentId: String): Outcome {
            uploaded += documentId
            return outcome(documentId)
        }

        override fun onTooLarge(documentId: String) {
            tooLarge += documentId
        }

        override suspend fun onDeleted(documentId: String) {
            deleted += documentId
        }
    }
    private var source: UploadUnsyncedChanges.Source? = wiki
    private val upload = UploadUnsyncedChanges(source = { source })

    @Test
    fun `all documents are uploaded, after looking for them again`() = runTest {
        documents("a", "b")
        assertEquals(Result.Finished, upload())
        assertEquals(listOf("a", "b"), uploaded)
        assertEquals(1, scans)
    }

    @Test
    fun `a copy of another server, or of an unknown one, stays`() = runTest {
        documents("mine", "other", "old")
        origins["other"] = "another server"
        origins["old"] = null
        assertEquals(Result.Finished, upload())
        assertEquals(listOf("mine"), uploaded)
    }

    @Test
    fun `an unreachable server ends the run, for a later try`() = runTest {
        documents("a", "b")
        outcome = { Outcome.Unreachable }
        assertEquals(Result.TryAgainLater, upload())
        assertEquals(listOf("a"), uploaded)
    }

    @Test
    fun `without a session the run ends, signing in starts it again`() = runTest {
        documents("a", "b")
        outcome = { Outcome.SignedOut }
        assertEquals(Result.Finished, upload())
        assertEquals(listOf("a"), uploaded)
    }

    @Test
    fun `changes refused as too large are remembered, and the other documents still go`() = runTest {
        documents("big", "small")
        outcome = { id -> if (id == "big") Outcome.TooLarge else Outcome.Done }
        assertEquals(Result.Finished, upload())
        assertEquals(listOf("big", "small"), uploaded)
        assertEquals(listOf("big"), tooLarge)
    }

    @Test
    fun `a page the server deleted is remembered, and the other documents still go`() = runTest {
        documents("gone", "small")
        outcome = { id -> if (id == "gone") Outcome.Deleted else Outcome.Done }
        assertEquals(Result.Finished, upload())
        assertEquals(listOf("gone", "small"), uploaded)
        assertEquals(listOf("gone"), deleted)
    }

    @Test
    fun `a refused copy does not loop, and changes made meanwhile are taken along`() = runTest {
        documents("refused")
        outcome = { id ->
            if (id == "refused") documents("new")
            Outcome.Done
        }
        assertEquals(Result.Finished, upload())
        assertEquals(listOf("refused", "new"), uploaded)
    }

    @Test
    fun `without a backend nothing happens`() = runTest {
        documents("a")
        source = null
        assertEquals(Result.Finished, upload())
        assertEquals(emptyList(), uploaded)
    }

    @Test
    fun `after another wiki was selected, the run ends with the page it uploads`() = runTest {
        documents("a", "b")
        outcome = {
            selected = false
            Outcome.Done
        }
        assertEquals(Result.Finished, upload())
        assertEquals(listOf("a"), uploaded)
    }

    @Test
    fun `a copy that can't be read does not keep the others from the server`() = runTest {
        documents("damaged", "fine")
        outcome = { if (it == "damaged") throw UnreadableCopyException(it, damaged = true, IOException("no JSON")) else Outcome.Done }
        assertEquals(Result.Finished, upload())
        assertEquals(listOf("damaged", "fine"), uploaded)
    }
}
