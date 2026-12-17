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
import com.github.kittinunf.fuel.core.Method
import com.github.kittinunf.result.Result
import de.markusressel.mkdocsrestclient.CachedDownload
import de.markusressel.mkdocsrestclient.RequestKind
import de.markusressel.mkdocsrestclient.RequestManager

/**
 * Created by Markus on 03.06.2018.
 */
class ResourceApiImpl(
    private val requestManager: RequestManager
) : ResourceApi {

    override suspend fun getResource(id: String): Result<ResourceModel, FuelError> {
        return requestManager.doRequest(
            url = "/resource/$id/",
            method = Method.GET
        )
    }

    override suspend fun uploadResource(
        parentId: String,
        name: String,
        content: ByteArray,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ): Result<String, FuelError> {
        return requestManager.upload("/resource/$parentId/$name/", content, fileName = name, onProgress = onProgress)
    }

    override suspend fun downloadResource(
        id: String,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ): Result<ByteArray, FuelError> {
        return requestManager.download("/resource/$id/content/", onProgress)
    }

    override suspend fun getResourceThumbnail(id: String, size: Int, cached: CachedDownload?, maxBytes: Long): Result<CachedDownload, FuelError> =
        requestManager.downloadRevalidated("/resource/$id/thumbnail/", cached, maxBytes, urlParameters = listOf("size" to size))

    override suspend fun getResourceModel(id: String, maxBytes: Long, cached: CachedDownload?): Result<CachedDownload, FuelError> =
        requestManager.downloadRevalidated("/resource/$id/model/", cached, maxBytes)

    override suspend fun renameResource(
        id: String,
        name: String
    ): Result<ResourceModel, FuelError> {
        return requestManager.doJsonRequest(
            url = "/resource/$id/",
            method = Method.PUT,
            jsonData = mapOf("name" to name)
        )
    }

    override suspend fun deleteResource(id: String): Result<String, FuelError> {
        return requestManager.doRequest(url = "/resource/$id/", method = Method.DELETE, kind = RequestKind.LongAction)
    }

}