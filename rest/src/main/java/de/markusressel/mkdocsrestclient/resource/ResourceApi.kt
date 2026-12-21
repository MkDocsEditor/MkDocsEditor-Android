/*
 * Copyright (c) 2018 Markus Ressel
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
 * documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons
 * to whom the Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial portions of the
 * Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT
 * NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
 * DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package de.markusressel.mkdocsrestclient.resource

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocsrestclient.CachedDownload
import de.markusressel.mkdocsrestclient.reference.ApiErrorModel

/**
 * Created by Markus on 03.06.2018.
 */
interface ResourceApi {

    /**
     * Get a resource description
     */
    suspend fun getResource(id: String): Result<ResourceModel, FuelError>

    /**
     * Download a resource. Cancelling the coroutine ends the download.
     *
     * @param onProgress the bytes received so far and the size of the file, on a network thread
     */
    suspend fun downloadResource(
        id: String,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<ByteArray, FuelError>

    /**
     * Downloads a resource into [target] as it arrives, for files of any size. Cancelling the coroutine ends the
     * download; [target] may then hold a part of the file.
     *
     * @param onProgress the bytes received so far and the size of the file, on a network thread
     */
    suspend fun downloadResourceTo(
        id: String,
        target: java.io.File,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<java.io.File, FuelError>

    /**
     * A PNG still of a resource the server can show: a 3D model (.stl, .scad), from servers with model previews.
     *
     * @param size the edge of the image in pixels
     * @param cached the still from before: the server only says whether it is still current
     * @param maxBytes a larger still fails with [de.markusressel.mkdocsrestclient.ResponseTooLargeException]
     */
    suspend fun getResourceThumbnail(id: String, size: Int, cached: CachedDownload? = null, maxBytes: Long = MAX_STILL_BYTES): Result<CachedDownload, FuelError>

    /**
     * A 3D model as binary STL: an .stl file itself, an OpenSCAD file rendered by the server. A failed render is a
     * 422 with the message of OpenSCAD as text, see [modelRenderError].
     *
     * @param cached the model from before: the server only says whether it is still current
     * @param maxBytes a larger model fails with [de.markusressel.mkdocsrestclient.ResponseTooLargeException], before
     * it fills the memory
     */
    suspend fun getResourceModel(id: String, maxBytes: Long, cached: CachedDownload? = null): Result<CachedDownload, FuelError>

    /**
     * Rename a resource
     */
    suspend fun renameResource(id: String, name: String): Result<ResourceModel, FuelError>

    /**
     * Delete an existing resource
     */
    suspend fun deleteResource(id: String): Result<String, FuelError>

    /**
     * Deletes a file only if it is still the version with [sha256] (`If-Match: "sha256:<hex>"`), see
     * docs/offline-resources.md section 14 of the backend
     *
     * @return how the server answered; only a request without an answer fails
     */
    suspend fun deleteResourceIf(id: String, sha256: String): Result<ConditionalDeleteAnswer, FuelError>

}
/**
 * The message of OpenSCAD when the server could not render a model, null for other errors. It is the `message` of the
 * error body of the backend, or the whole body if that is not JSON.
 */
fun FuelError.modelRenderError(): String? {
    if (response.statusCode != 422) return null
    val message = ApiErrorModel.parse(response.data)?.message ?: response.data.toString(Charsets.UTF_8)
    // a proxy may answer with a whole page
    val trimmed = message.trim()
    return if (trimmed.length > MAX_RENDER_ERROR_CHARS) trimmed.take(MAX_RENDER_ERROR_CHARS) + "…" else trimmed.ifEmpty { null }
}

/** the backend sends at most 2000 bytes of the output of OpenSCAD */
private const val MAX_RENDER_ERROR_CHARS = 4000

/** a PNG of 256 pixels is far smaller */
const val MAX_STILL_BYTES = 5L * 1024 * 1024

/** The answer to [ResourceApi.deleteResourceIf] */
sealed interface ConditionalDeleteAnswer {
    data object Deleted : ConditionalDeleteAnswer

    /** the file is another version now; [currentSha256] is its hash, null from a server that does not say */
    data class Changed(val currentSha256: String?) : ConditionalDeleteAnswer

    /** there is no such file (any more) */
    data object Gone : ConditionalDeleteAnswer

    /** any other answer of the server */
    data class Failed(val statusCode: Int) : ConditionalDeleteAnswer
}
