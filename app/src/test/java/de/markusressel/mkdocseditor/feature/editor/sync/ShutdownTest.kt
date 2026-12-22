package de.markusressel.mkdocseditor.feature.editor.sync

import android.app.Application
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.textOrNull
import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Closing a page ends its document, after its last edits are stored */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class ShutdownTest {

    private val store = InMemoryDocumentStore().apply { create("doc-1", "text", origin = null) }

    private val manager = AutomergeDocumentSyncManager(
        websocketBaseUrl = "ws://localhost/",
        origin = "localhost:80",
        authorizationProvider = AuthorizationProvider.NONE,
        documentId = "doc-1",
        store = store,
        listener = object : AutomergeDocumentSyncManager.Listener {},
    )

    @Test
    fun `the last edit is stored, then the document goes`() {
        manager.applyLocalEdit(manager.version!!, "text", listOf(TextSplice(4, 0, " and more")))

        manager.shutdown()

        assertEquals("text and more", store.textOrNull("doc-1"))
        // a listener can shut down from within a call of the session, which goes on with the document
        assertEquals("text and more", manager.text)

        shadowOf(Looper.getMainLooper()).idle()
        assertNull(manager.text)
        assertEquals(true, manager.persistNow(), "nothing is left to write")
        assertEquals("text and more", store.textOrNull("doc-1"))
    }

    @Test
    fun `an edit between the shutdown and the end of the document is stored`() {
        manager.shutdown()
        manager.applyLocalEdit(manager.version!!, "text", listOf(TextSplice(4, 0, " typed late")))

        shadowOf(Looper.getMainLooper()).idle()

        assertNull(manager.text)
        assertEquals("text typed late", store.textOrNull("doc-1"))
    }
}
