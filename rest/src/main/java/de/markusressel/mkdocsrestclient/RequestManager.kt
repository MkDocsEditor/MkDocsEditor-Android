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

package de.markusressel.mkdocsrestclient

import com.github.kittinunf.fuel.core.Deserializable
import com.github.kittinunf.fuel.core.FoldableRequestInterceptor
import com.github.kittinunf.fuel.core.FoldableResponseInterceptor
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.FuelManager
import com.github.kittinunf.fuel.core.Method
import com.github.kittinunf.fuel.core.Parameters
import com.github.kittinunf.fuel.core.Request
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.fuel.core.awaitResponseResult
import com.github.kittinunf.fuel.core.deserializers.ByteArrayDeserializer
import com.github.kittinunf.fuel.core.response
import com.github.kittinunf.fuel.coroutines.awaitStringResult
import com.github.kittinunf.result.Result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * A request was made while no backend is configured
 */
class BackendNotConfiguredException : IOException("No backend is configured")

/**
 * The account a request belongs to signed out on this device, so the request was not sent
 */
class SignedOutException : IOException("The account of this request is signed out")

/**
 * Where one request goes. It is read once per request, so its URL, its session and what a 401 means for that session
 * always belong to the same server and account, also when the user selects another one meanwhile.
 *
 * @param baseUrl the base URL of the backend (with a trailing slash)
 * @param authorization the value of the Authorization header, null to send none
 * @param onUnauthorized called (on a network thread) when the server answers this request with 401
 */
class RequestTarget(
    val baseUrl: String,
    val authorization: String? = null,
    val onUnauthorized: () -> Unit = {},
)

/**
 * Created by Markus on 08.02.2018.
 *
 * @param target where the next request goes. It is asked for every request, because Android can restore any screen after
 * process death: nothing has to run before a request can go to the right host, and there is no default host a request
 * could go to instead. When it throws an [IOException], the request fails with it and is never sent.
 */
class RequestManager(
    private val target: () -> RequestTarget = { throw BackendNotConfiguredException() },
) {

    private val fuelManager = FuelManager()

    private val loggingInterceptor: FoldableResponseInterceptor =
        { next: (Request, Response) -> Response ->
            { req: Request, res: Response ->
                Timber.v(req.toString())
                Timber.v(res.toString())
                next(req, res)
            }
        }


    private class Refusal(val reason: IOException)

    private val refusalInterceptor: FoldableRequestInterceptor =
        { next: (Request) -> Request ->
            { req: Request ->
                req.getTag(Refusal::class)?.let { throw FuelError.wrap(it.reason) }
                next(req)
            }
        }

    init {
        fuelManager.addRequestInterceptor(refusalInterceptor)
    }

    /**
     * Adds loggers to Fuel requests
     */
    fun addLogger() {
        fuelManager.addResponseInterceptor(loggingInterceptor)
    }

    /**
     * Removes loggers from Fuel requests
     */
    fun removeLogger() {
        fuelManager.removeResponseInterceptor(loggingInterceptor)
    }

    /**
     * Creates an (authenticated) request
     *
     * @param url the url
     * @param urlParameters query parameters
     * @param method the request type (f.ex. GET)
     * @param kind how long the request may wait for the server
     */
    fun createRequest(
        url: String,
        urlParameters: Parameters = emptyList(),
        method: Method,
        kind: RequestKind = RequestKind.Quick,
    ): Request {
        val target = try {
            target()
        } catch (e: IOException) {
            return refusedRequest(e, url, urlParameters, method)
        }
        val request = fuelManager.request(method, target.baseUrl + url.removePrefix("/"), urlParameters)
        // API client: no WWW-Authenticate challenges, passes the CSRF check of the backend
        request.header(HEADER_REQUESTED_WITH)
        target.authorization?.let { request.header("Authorization" to it) }
        val transformResponse = request.executionOptions.responseTransformer
        request.executionOptions.responseTransformer = { req, res ->
            if (res.statusCode == 401) target.onUnauthorized()
            transformResponse(req, res)
        }
        return request.withTimeouts(kind)
    }

    /**
     * A request that fails with [reason] before it is sent. Fuel can not build a request without a host, so it has a
     * reserved name (RFC 6761).
     */
    private fun refusedRequest(reason: IOException, url: String, urlParameters: Parameters, method: Method): Request =
        fuelManager.request(method, "https://$REFUSED_HOST/" + url.removePrefix("/"), urlParameters).apply {
            tag(Refusal(reason))
        }

    /**
     * Do a simple status code request
     *
     * @param url the URL
     * @param method the request type (f.ex. GET)
     */
    suspend fun doStatusRequest(url: String, method: Method): Result<String, FuelError> {
        return withContext(Dispatchers.IO) {
            createRequest(url = url, method = method).awaitStringResult()
        }
    }

    /**
     * Do a simple request that expects a json response body
     *
     * @param url the URL
     * @param method the request type (f.ex. GET)
     * @param kind how long the request may wait for the server
     */
    suspend inline fun <reified T : Any> doRequest(
        url: String,
        method: Method,
        kind: RequestKind = RequestKind.Quick,
    ): Result<T, FuelError> = doRequest(url = url, urlParameters = emptyList(), method = method, kind = kind)

    /**
     * Do a request with query parameters that expects a json response body
     *
     * @param url the URL
     * @param urlParameters url query parameters
     * @param method the request type (f.ex. GET)
     * @param kind how long the request may wait for the server
     */
    suspend inline fun <reified T : Any> doRequest(
        url: String,
        urlParameters: Parameters,
        method: Method,
        kind: RequestKind = RequestKind.Quick,
    ): Result<T, FuelError> {
        return withContext(Dispatchers.IO) {
            val deserializer: Deserializable<T> = deserializer()
            val request = createRequest(url = url, urlParameters = urlParameters, method = method, kind = kind)
            @Suppress("UNCHECKED_CAST")
            when (T::class) {
                String::class -> request.awaitStringResult() as Result<T, FuelError>
                else -> request.awaitResponseResult(deserializer).third
            }
        }
    }

    /**
     * Do a request with a json body that expects a json response body
     *
     * @param url the URL
     * @param method the request type (f.ex. GET)
     * @param jsonData an Object that will be serialized to json
     * @param kind how long the request may wait for the server; a request with a body usually changes the wiki
     */
    suspend inline fun <reified K : Any, reified T : Any> doJsonRequest(
        url: String,
        method: Method,
        jsonData: K,
        kind: RequestKind = RequestKind.LongAction,
    ): Result<T, FuelError> {
        return withContext(Dispatchers.IO) {
            val json = jsonData.toJson()
            val deserializer: Deserializable<T> = deserializer()
            val request =
                createRequest(url = url, method = method, kind = kind)
                    .body(json)
                    .header(HEADER_CONTENT_TYPE_JSON)
            @Suppress("UNCHECKED_CAST")
            when (T::class) {
                String::class -> request.awaitStringResult() as Result<T, FuelError>
                else -> request.awaitResponseResult(deserializer).third
            }
        }
    }

    /**
     * Sends a part of a file as the body of a PUT, read from the file while it goes out, so a large file never has to
     * fit into memory. Cancelling the coroutine ends the transfer.
     *
     * @param offset the first byte of [file] to send
     * @param length how many bytes to send from there
     * @param headers more request headers, like `Content-Range`
     * @param onProgress the bytes of this part sent so far and its length, on a network thread
     * @return the answer, also when it is an HTTP error; only a request that got no answer fails
     */
    suspend fun putFileRange(
        url: String,
        file: File,
        offset: Long,
        length: Long,
        headers: Map<String, String> = emptyMap(),
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<Response, FuelError> {
        val request = createRequest(url = url, method = Method.PUT, kind = RequestKind.Transfer)
            .header("Content-Type" to "application/octet-stream")
            // not repeatable: Fuel would buffer a repeatable body in memory, this one streams from the file
            .body({ FileRangeInputStream(file, offset, length) }, { length }, repeatable = false)
        headers.forEach { (name, value) -> request.header(name to value) }
        request.requestProgress(onProgress)
        return awaitInterruptible { answerOf(request.response()) }
    }

    /**
     * A request whose answer is read by its status code and headers
     *
     * @return the answer, also when it is an HTTP error; only a request that got no answer fails
     */
    suspend fun answer(
        url: String,
        method: Method,
        kind: RequestKind = RequestKind.Quick,
        headers: Map<String, String> = emptyMap(),
    ): Result<Response, FuelError> {
        val request = createRequest(url = url, method = method, kind = kind)
        headers.forEach { (name, value) -> request.header(name to value) }
        return awaitInterruptible { answerOf(request.response()) }
    }

    private fun answerOf(triple: Triple<Request, Response, Result<ByteArray, FuelError>>): Result<Response, FuelError> {
        val (_, response, result) = triple
        // Fuel reports an HTTP error as a failure that holds the answer, a request without one has no status code
        return result.fold(
            { Result.success(response) },
            { error -> if (error.response.statusCode > 0) Result.success(error.response) else Result.error(error) },
        )
    }

    /**
     * Downloads a file. Cancelling the coroutine ends the download.
     *
     * @param onProgress the bytes received so far and the size of the file (the bytes so far when the server does not
     * say), on a network thread
     */
    suspend fun download(
        url: String,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        urlParameters: Parameters = emptyList(),
    ): Result<ByteArray, FuelError> {
        val request = createRequest(url = url, urlParameters = urlParameters, method = Method.GET, kind = RequestKind.Transfer)
        request.responseProgress(onProgress)
        return awaitInterruptible { request.response(ByteArrayDeserializer()).third }
    }

    /**
     * Downloads a file into [target] as it arrives. Cancelling the coroutine ends the download; [target] may then hold a
     * part of the file.
     *
     * @param onProgress the bytes received so far and the size of the file, on a network thread
     */
    suspend fun downloadTo(
        url: String,
        target: File,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<File, FuelError> {
        val request = createRequest(url = url, method = Method.GET, kind = RequestKind.Transfer)
        request.responseProgress(onProgress)
        return awaitInterruptible { request.response(FileDeserializer(target)).third }
    }

    /**
     * Downloads a file, or only asks whether it changed when [cached] has an ETag: on 304 it returns [cached]. A file
     * larger than [maxBytes] fails with [ResponseTooLargeException].
     */
    suspend fun downloadRevalidated(
        url: String,
        cached: CachedDownload?,
        maxBytes: Long,
        urlParameters: Parameters = emptyList(),
    ): Result<CachedDownload, FuelError> {
        val request = createRequest(url = url, urlParameters = urlParameters, method = Method.GET, kind = RequestKind.Transfer)
        cached?.etag?.let { request.header("If-None-Match" to it) }
        return awaitInterruptible {
            val (_, response, result) = request.response(LimitedByteArrayDeserializer(maxBytes))
            if (cached != null && response.statusCode == 304) Result.success(cached)
            else result.fold(
                { Result.success(CachedDownload(it, response.header("ETag").firstOrNull())) },
                { Result.error(it) },
            )
        }
    }

    /**
     * Fuel's coroutine calls can't be cancelled: they block until the server answers or a timeout ends them. A
     * transfer runs on a thread that cancelling interrupts instead, and Fuel checks for that whenever data moved.
     */
    private suspend fun <T : Any> awaitInterruptible(block: () -> Result<T, FuelError>): Result<T, FuelError> =
        runInterruptible(Dispatchers.IO) { block() }

    companion object {
        val HEADER_CONTENT_TYPE_JSON = "Content-Type" to "application/json"
        val HEADER_REQUESTED_WITH = "X-Requested-With" to "MkDocsEditor-Android"
        private const val REFUSED_HOST = "not-sent.invalid"
    }

}

/**
 * How long a request waits for the server. Every kind fails at once on what is a real error: an HTTP error, a refused
 * or reset connection, no network. A server that can't be reached at all fails after [CONNECT_TIMEOUT_MS]. The kinds
 * only differ in how long a server that took the request may take to answer it (the read timeout, which counts while
 * no data arrives).
 */
enum class RequestKind(val readTimeoutMs: Int) {
    /**
     * Reads the screens show or run in the background: the tree, a page, the dashboard, pins, the feed, lookups. A
     * server that is this slow counts as unreachable: the stored copy stays on screen, and a later try asks again.
     */
    Quick(readTimeoutMs = 10_000),

    /**
     * A lookup that a screen waits for before it shows anything: the move lookup when a page without a local copy
     * opens. A coroutine timeout can not end the blocking request, so the request has to end soon by itself.
     */
    Blocking(readTimeoutMs = 3_000),

    /**
     * Anything that changes the wiki, and the dry run of a move. The server may work on it for minutes (a move rewrites
     * every page that links to the item), and giving up early would report a failure for a change that still happens.
     */
    LongAction(readTimeoutMs = 10 * 60_000),

    /** Uploads and downloads: a large file never times out while its data moves, only a transfer that stalls does */
    Transfer(readTimeoutMs = 60_000),
}

/** how long any request waits for the connection to the server */
const val CONNECT_TIMEOUT_MS = 3_000

private fun Request.withTimeouts(kind: RequestKind): Request =
    timeout(timeout = CONNECT_TIMEOUT_MS).timeoutRead(timeout = kind.readTimeoutMs)

/** [length] bytes of [file] from [offset] on, read as they are sent */
internal class FileRangeInputStream(file: File, offset: Long, length: Long) : InputStream() {
    private val access = RandomAccessFile(file, "r").apply { seek(offset) }
    private var remaining = length

    override fun read(): Int {
        if (remaining <= 0) return -1
        val value = access.read()
        if (value >= 0) remaining--
        return value
    }

    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0) return -1
        val read = access.read(buffer, off, minOf(len.toLong(), remaining).toInt())
        if (read > 0) remaining -= read
        return read
    }

    override fun available(): Int = minOf(remaining, Int.MAX_VALUE.toLong()).toInt()

    override fun close() = access.close()
}

/** `force=true` deletes an item also while clients are connected to it */
internal fun forceParameter(force: Boolean): List<Pair<String, Any?>> = if (force) listOf("force" to "true") else emptyList()
