package de.markusressel.mkdocseditor.ui.activity

import android.app.Application
import android.os.Bundle
import android.os.Parcel
import androidx.test.ext.junit.runners.AndroidJUnit4
import cafe.adriel.voyager.core.screen.Screen
import de.markusressel.mkdocseditor.feature.editor.ui.compose.CodeEditorScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ObjectStreamClass
import java.nio.ByteBuffer

/** The navigation state Android kept while the app was updated */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class SavedStateTest {

    private val classLoader = javaClass.classLoader!!

    /** like Compose stores the stack of a navigator: a list of screens in bundles in the state of the activity */
    private fun stateWith(screen: Screen) = Bundle().apply {
        putBundle("registry", Bundle().apply { putSerializable("stack", arrayListOf(screen)) })
    }

    /** what the app gets back after its process ended, [change] is done to the bytes */
    private fun restored(state: Bundle, change: (ByteArray) -> ByteArray = { it }): Bundle {
        val bytes = Parcel.obtain().run { writeBundle(state); marshall().also { recycle() } }
        val changed = change(bytes)
        return Parcel.obtain().run {
            unmarshall(changed, 0, changed.size)
            setDataPosition(0)
            readBundle(classLoader)!!
        }
    }

    /** as if an earlier version of the app with another [CodeEditorScreen] had written the bytes */
    private fun ofEarlierVersion(bytes: ByteArray): ByteArray {
        val uid = ByteBuffer.allocate(8).putLong(ObjectStreamClass.lookup(CodeEditorScreen::class.java).serialVersionUID).array()
        val at = (0..bytes.size - 8).filter { start -> uid.indices.all { bytes[start + it] == uid[it] } }
        assertEquals(1, at.size)
        return bytes.copyOf().also { it[at.single()] = (it[at.single()] + 1).toByte() }
    }

    @Suppress("DEPRECATION")
    private fun stackOf(state: Bundle) = state.getBundle("registry")!!.getSerializable("stack") as List<*>

    @Test
    fun `the state of the same version is kept`() {
        val state = restored(stateWith(CodeEditorScreen("page")))

        assertSame(state, state.takeIfReadable(classLoader))

        assertEquals("page", (stackOf(state).single() as CodeEditorScreen).documentId)
    }

    @Test
    fun `a screen that changed with an update can not be restored`() {
        val state = restored(stateWith(CodeEditorScreen("page")), ::ofEarlierVersion)

        assertThrows(RuntimeException::class.java) { stackOf(state) }
    }

    @Test
    fun `with a screen that changed the app starts without its state`() {
        val state = restored(stateWith(CodeEditorScreen("page")), ::ofEarlierVersion)

        assertNull(state.takeIfReadable(classLoader))

        // Android hands the same bundle to onRestoreInstanceState
        assertTrue(state.isEmpty)
    }

    @Test
    fun `a screen in a bundle in a map is read too`() {
        val nested = Bundle().apply { putSerializable("states", hashMapOf("tab" to arrayListOf(CodeEditorScreen("page")))) }
        val state = restored(nested)
        assertSame(state, state.takeIfReadable(classLoader))

        // a map in a Bundle is parcelled value by value, so the bundle in it is only read when someone asks for it
        val inner = Bundle().apply { putSerializable("stack", arrayListOf(CodeEditorScreen("page"))) }
        @Suppress("UNCHECKED_CAST")
        val outer = Bundle().apply { putSerializable("states", hashMapOf("tab" to inner) as java.io.Serializable) }
        assertNull(restored(outer, ::ofEarlierVersion).takeIfReadable(classLoader))
    }
}
