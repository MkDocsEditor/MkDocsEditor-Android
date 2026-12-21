package de.markusressel.mkdocseditor.feature.model

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.res
import de.markusressel.mkdocseditor.feature.model.data.ModelCache
import de.markusressel.mkdocseditor.feature.model.domain.MODEL_STILL_RETRY_MS
import de.markusressel.mkdocseditor.feature.model.domain.ModelStills
import de.markusressel.mkdocsrestclient.CachedDownload
import de.markusressel.mkdocsrestclient.DummyMkDocsRestClient
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.net.URL
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ModelStillsTest {

    private val png = byteArrayOf(1, 2, 3)
    private val newerPng = byteArrayOf(4, 5, 6)

    private var answer: Result<ByteArray, FuelError> = Result.success(png)
    private var etag: String? = "\"v1\""
    private val sentEtags = mutableListOf<String?>()

    /** while set, the server answers only when it completes */
    private var gate: CompletableDeferred<Unit>? = null

    private var now = 0L
    private val cache = ModelCache()

    private val client = object : IMkDocsRestClient by DummyMkDocsRestClient() {
        override suspend fun getResourceThumbnail(id: String, size: Int, cached: CachedDownload?, maxBytes: Long): Result<CachedDownload, FuelError> {
            sentEtags += cached?.etag
            gate?.await()
            if (cached != null && cached.etag == etag) return Result.success(cached)
            return answer.fold({ Result.success(CachedDownload(it, etag)) }, { Result.error(it) })
        }
    }

    /** the stills kept on the device, by resource id and modification time, as in the store */
    private val kept = mutableMapOf<String, ByteArray>()

    private fun keyOf(resource: ResourceData) = "${resource.id}@${resource.modtime.time}"

    private var wiki: ModelStills.Source = ModelStills.Source(
        wiki = "1/anna",
        client = client,
        readKept = { kept[keyOf(it)] },
        keep = { resource, bytes -> kept[keyOf(resource)] = bytes },
    )

    private fun TestScope.stills(cache: ModelCache = this@ModelStillsTest.cache) =
        ModelStills({ wiki }, cache, backgroundScope, now = { now })

    private val scad = res("r-scad", "halter.scad")
    private val stl = res("r-stl", "halter.stl")

    private fun httpError(status: Int) = Result.error(
        FuelError.wrap(RuntimeException("HTTP $status"), Response(url = URL("http://localhost/"), statusCode = status))
    )

    @Test
    fun `the still of an STL loads once, and again for a new version`() = runTest {
        val stills = stills()
        assertContentEquals(png, stills.get(stl))
        assertContentEquals(png, stills().get(stl))
        assertEquals(1, sentEtags.size)

        answer = Result.success(newerPng)
        assertContentEquals(newerPng, stills.get(stl.copy(modtime = Date(1000))))
    }

    @Test
    fun `a loaded still is kept on the device, and a kept still of an STL needs no server`() = runTest {
        assertContentEquals(png, stills().get(stl))
        assertContentEquals(png, kept[keyOf(stl)])

        // the next app session: nothing in memory
        cache.stills.remove("1/anna/r-stl@${stl.modtime.time}")
        answer = httpError(500)
        val sent = sentEtags.size
        assertContentEquals(png, stills(ModelCache()).get(stl))
        assertEquals(sent, sentEtags.size)
    }

    @Test
    fun `the kept still of an OpenSCAD file is used only offline`() = runTest {
        kept[keyOf(scad)] = png
        answer = Result.success(newerPng)
        assertContentEquals(newerPng, stills().get(scad), "the files it includes may have changed")

        kept[keyOf(scad)] = png
        answer = httpError(-1)
        assertContentEquals(png, stills(ModelCache()).get(scad))
    }

    @Test
    fun `the still of an OpenSCAD file is checked with the server once per screen`() = runTest {
        val first = stills()
        assertContentEquals(png, first.get(scad))
        assertContentEquals(png, first.get(scad))
        assertEquals(listOf<String?>(null), sentEtags)

        // an included file changed: the ETag of the server changes, the file itself does not
        etag = "\"v2\""
        answer = Result.success(newerPng)
        assertContentEquals(newerPng, stills().get(scad))
        assertEquals(listOf(null, "\"v1\""), sentEtags)
    }

    @Test
    fun `with a revision of the server a still loads again only when the revision changes`() = runTest {
        val revised = scad.copy(modelRevision = "a")
        assertContentEquals(png, stills().get(revised))
        assertContentEquals(png, stills().get(revised))
        assertEquals(1, sentEtags.size)

        etag = "\"v2\""
        answer = Result.success(newerPng)
        assertContentEquals(newerPng, stills().get(revised.copy(modelRevision = "b")))
        assertEquals(2, sentEtags.size)
    }

    @Test
    fun `a new version of an OpenSCAD file loads its still again on the same screen`() = runTest {
        val stills = stills()
        assertContentEquals(png, stills.get(scad))
        etag = "\"v2\""
        answer = Result.success(newerPng)
        assertContentEquals(newerPng, stills.get(scad.copy(modtime = Date(1000))))
    }

    @Test
    fun `a failed still is asked for again only after a while`() = runTest {
        answer = httpError(404)
        val stills = stills()
        assertNull(stills.get(scad))
        assertNull(stills.get(scad))
        assertEquals(1, sentEtags.size)

        now += MODEL_STILL_RETRY_MS
        answer = Result.success(png)
        assertContentEquals(png, stills.get(scad))
    }

    @Test
    fun `a still is asked for again at once after signing in`() = runTest {
        answer = httpError(401)
        val stills = stills()
        assertNull(stills.get(scad))
        answer = Result.success(png)
        assertContentEquals(png, stills.get(scad))
    }

    @Test
    fun `offline the last still shows, a failed render removes it`() = runTest {
        assertContentEquals(png, stills().get(scad))
        etag = "\"v2\""
        answer = Result.error(FuelError.wrap(IOException("offline")))
        assertContentEquals(png, stills().get(scad))

        answer = httpError(422)
        assertNull(stills().get(scad))
        assertNull(stills().get(scad))
    }

    @Test
    fun `the same model twice on a page loads once, and a slow still shows with the next render`() = runTest {
        val stills = stills()
        gate = CompletableDeferred()
        val first = async { stills.get(scad, timeoutMs = 1_000) }
        val second = async { stills.get(scad, timeoutMs = 1_000) }
        runCurrent()
        assertEquals(1, sentEtags.size)
        // the preview shows the tile instead
        assertNull(first.await())
        assertNull(second.await())

        gate!!.complete(Unit)
        runCurrent()
        assertContentEquals(png, stills.get(scad))
        assertEquals(1, sentEtags.size)
    }

    @Test
    fun `a still that loads while another wiki is selected is kept in its own`() = runTest {
        val other = mutableMapOf<String, ByteArray>()
        val stills = stills()
        gate = CompletableDeferred()
        val first = async { stills.get(stl) }
        runCurrent()

        wiki = ModelStills.Source("2/anna", client, readKept = { other[keyOf(it)] }, keep = { resource, bytes -> other[keyOf(resource)] = bytes })
        gate!!.complete(Unit)
        assertContentEquals(png, first.await())

        assertContentEquals(png, kept[keyOf(stl)])
        assertEquals(emptyMap(), other)
        // the file with the same id and time there is another one
        answer = Result.success(newerPng)
        assertContentEquals(newerPng, stills.get(stl))
    }
}
