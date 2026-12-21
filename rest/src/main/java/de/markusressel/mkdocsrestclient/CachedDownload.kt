package de.markusressel.mkdocsrestclient

import com.github.kittinunf.fuel.core.Deserializable
import com.github.kittinunf.fuel.core.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException

/**
 * A downloaded file and its ETag. Passed to the next download of the same file, the server answers 304 when it did not
 * change, and the download returns this copy again.
 */
class CachedDownload(val bytes: ByteArray, val etag: String?)

/** the server sent more than the download allows; the rest was not read */
class ResponseTooLargeException(val maxBytes: Long) : IOException("The response is larger than $maxBytes bytes")

/** the download ended before the whole file arrived */
class IncompleteDownloadException(val receivedBytes: Long, val expectedBytes: Long) :
    IOException("Received $receivedBytes of $expectedBytes bytes")

/**
 * Writes the body into [target] as it arrives, so a file of any size never has to fit into memory. Stops when the
 * thread is interrupted (a cancelled download), and fails when fewer or more bytes arrive than the server announced.
 */
internal class FileDeserializer(private val target: java.io.File) : Deserializable<java.io.File> {
    override fun deserialize(response: Response): java.io.File {
        var written = 0L
        response.body().toStream().use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (Thread.interrupted()) throw InterruptedIOException("The download was cancelled")
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    written += read
                }
            }
        }
        // -1 when unknown, also for a compressed body
        val expected = response.contentLength
        if (expected >= 0 && written != expected) throw IncompleteDownloadException(written, expected)
        return target
    }
}

/** reads the body up to [maxBytes], so a huge answer fails before it fills the memory */
internal class LimitedByteArrayDeserializer(private val maxBytes: Long) : Deserializable<ByteArray> {
    override fun deserialize(response: Response): ByteArray {
        if (response.contentLength > maxBytes) throw ResponseTooLargeException(maxBytes)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        response.body().toStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > maxBytes) throw ResponseTooLargeException(maxBytes)
            }
        }
        return out.toByteArray()
    }
}
