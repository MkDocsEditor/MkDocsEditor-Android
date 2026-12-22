package de.markusressel.mkdocseditor.feature.resource

import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.res
import de.markusressel.mkdocseditor.feature.model.domain.ServerModel
import de.markusressel.mkdocseditor.feature.model.domain.StlMesh
import de.markusressel.mkdocseditor.feature.resource.domain.PreviewKind
import de.markusressel.mkdocseditor.feature.resource.ui.ResourcePreviews
import de.markusressel.mkdocseditor.feature.resource.ui.UPDATE_RETRY_MS
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.Preview
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.UiState
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ResourcePreviewsTest {

    private val state = MutableStateFlow(UiState())
    private val shown = mutableListOf<Preview>()

    /** what reading each downloaded version gives, by its modification time */
    private val versions = mutableMapOf<Long, () -> Preview>()
    private val downloads = mutableListOf<Long>()
    private val storedFallbacks = mutableListOf<Boolean>()

    /** while false, a download fails; with `orStored` it returns the file of version 0 then, as offline */
    private var online = true
    private var serverModel: () -> ServerModel = { ServerModel.Failed }
    private var serverLoads = 0
    private val kept = mutableListOf<String>()
    private val kinds = mutableListOf<PreviewKind>()

    private fun TestScope.previews() = ResourcePreviews(
        state = state,
        downloadFile = { resource, orStored, _ ->
            downloads += resource.modtime.time
            storedFallbacks += orStored
            when {
                online -> Path.of("${resource.modtime.time}")
                orStored -> Path.of("0")
                else -> throw IOException("offline")
            }
        },
        loadServerModel = { serverLoads++; serverModel() },
        onDownloaded = { resource, _ -> kept += resource.id },
        read = { kind, path -> kinds += kind; versions.getValue(path.fileName.toString().toLong())() },
        ioDispatcher = StandardTestDispatcher(testScheduler),
    )

    private fun mesh() = StlMesh(floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f))

    private val stl = res("r1", "halter.stl")

    private fun TestScope.follow(file: MutableStateFlow<de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData>) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { state.collect { shown += it.preview } }
        val previews = previews()
        backgroundScope.launch { previews.follow(file) }
        runCurrent()
    }

    @Test
    fun `a new version of a model replaces it without a loading step, a tree change that leaves it alone does not`() = runTest {
        val first = mesh()
        val second = mesh()
        versions[0] = { Preview.Model(first) }
        versions[1000] = { Preview.Model(second) }
        val file = MutableStateFlow(stl)
        follow(file)
        assertSame(first, (state.value.preview as Preview.Model).mesh)

        // renamed: the same version
        file.value = stl.copy(name = "Halter.stl", isOfflineAvailable = true)
        runCurrent()
        assertEquals(listOf(0L), downloads)

        shown.clear()
        file.value = stl.copy(modtime = Date(1000))
        runCurrent()
        assertSame(second, (state.value.preview as Preview.Model).mesh)
        assertTrue(shown.none { it == Preview.Loading }, shown.toString())
    }

    @Test
    fun `a rename to another type shows the file as that type`() = runTest {
        versions[0] = { Preview.Model(mesh()) }
        val file = MutableStateFlow(res("r1", "notes.txt"))
        follow(file)

        file.value = res("r1", "notes.stl")
        runCurrent()

        assertEquals(listOf(PreviewKind.Text, PreviewKind.Model), kinds.toList())
    }

    @Test
    fun `a new version that fails keeps the model and says why, the next good one replaces it`() = runTest {
        val first = mesh()
        val third = mesh()
        versions[0] = { Preview.Model(first) }
        versions[1000] = { throw IllegalStateException("not an STL") }
        versions[2000] = { Preview.Model(third) }
        val file = MutableStateFlow(stl)
        follow(file)

        file.value = stl.copy(modtime = Date(1000))
        runCurrent()
        assertSame(first, (state.value.preview as Preview.Model).mesh)
        assertEquals(Preview.Failed, state.value.failedUpdate)

        file.value = stl.copy(modtime = Date(2000), filesize = Long.MAX_VALUE)
        runCurrent()
        assertSame(first, (state.value.preview as Preview.Model).mesh)
        assertEquals(Preview.TooLarge, state.value.failedUpdate)

        file.value = stl.copy(modtime = Date(2000))
        runCurrent()
        assertSame(third, (state.value.preview as Preview.Model).mesh)
        assertNull(state.value.failedUpdate)
    }

    @Test
    fun `offline the file of the old version does not pass for the new one, which loads when the network is back`() = runTest {
        val first = mesh()
        val second = mesh()
        versions[0] = { Preview.Model(first) }
        versions[1000] = { Preview.Model(second) }
        val file = MutableStateFlow(stl)
        follow(file)

        online = false
        file.value = stl.copy(modtime = Date(1000))
        runCurrent()
        assertEquals(listOf(true, false), storedFallbacks)
        assertSame(first, (state.value.preview as Preview.Model).mesh)
        assertEquals(Preview.Failed, state.value.failedUpdate)

        // tried again, still offline: later the next time
        advanceTimeBy(UPDATE_RETRY_MS + 1)
        assertEquals(3, downloads.size)
        online = true
        advanceTimeBy(2 * UPDATE_RETRY_MS + 1)
        assertSame(second, (state.value.preview as Preview.Model).mesh)
        assertNull(state.value.failedUpdate)
    }

    @Test
    fun `an OpenSCAD model loads again for a new revision, also when the file itself did not change`() = runTest {
        val first = mesh()
        serverModel = { ServerModel.Loaded(first) }
        val scad = res("r2", "halter.scad").copy(modelRevision = "a")
        val file = MutableStateFlow(scad)
        follow(file)
        assertSame(first, (state.value.preview as Preview.Model).mesh)

        // an included file changed
        serverModel = { ServerModel.RenderFailed("ERROR: Parser error") }
        file.value = scad.copy(modelRevision = "b")
        runCurrent()
        assertEquals(2, serverLoads)
        assertSame(first, (state.value.preview as Preview.Model).mesh)
        assertEquals(Preview.RenderFailed("ERROR: Parser error"), state.value.failedUpdate)

        file.value = scad.copy(modelRevision = "b", name = "Halter.scad")
        runCurrent()
        assertEquals(2, serverLoads)
    }

    @Test
    fun `a model that failed at first loads with the loading step as before`() = runTest {
        serverModel = { ServerModel.RenderFailed("ERROR") }
        val scad = res("r2", "halter.scad").copy(modelRevision = "a")
        val file = MutableStateFlow(scad)
        follow(file)
        assertEquals(Preview.RenderFailed("ERROR"), state.value.preview)

        val mesh = mesh()
        serverModel = { ServerModel.Loaded(mesh) }
        file.value = scad.copy(modelRevision = "b")
        runCurrent()
        assertSame(mesh, (state.value.preview as Preview.Model).mesh)
        assertNull(state.value.failedUpdate)
    }

    private fun staged(id: String, bytes: String) = PendingFile(
        reservationId = id, path = "x", own = true, state = PendingState.Waiting, size = 1, received = 0, mimeType = null, file = File(bytes),
    )

    @Test
    fun `a new version that waits on this device shows from its bytes, then the file of the server again`() = runTest {
        val old = mesh()
        val mine = mesh()
        versions[0] = { Preview.Model(old) }
        versions[7] = { Preview.Model(mine) }
        val file = MutableStateFlow(stl)
        follow(file)

        file.value = stl.copy(pending = staged("a", "staged/7"))
        runCurrent()
        assertSame(mine, (state.value.preview as Preview.Model).mesh)
        assertEquals(listOf(0L), downloads)
        assertEquals(listOf("r1"), kept, "the staged bytes go, no other app may keep their path")

        file.value = stl
        runCurrent()
        assertSame(old, (state.value.preview as Preview.Model).mesh)
    }

    @Test
    fun `a new version of an OpenSCAD file shows its source, the server renders only what it has`() = runTest {
        versions[7] = { Preview.None }
        follow(MutableStateFlow(res("r2", "halter.scad").copy(pending = staged("a", "staged/7"))))

        assertEquals(0, serverLoads)
        assertEquals(listOf(PreviewKind.Text), kinds)
    }
}
