package de.markusressel.mkdocsrestclient

import com.github.kittinunf.fuel.core.Deserializable
import com.github.kittinunf.fuel.core.Response
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * A downloaded file and its ETag. Passed to the next download of the same file, the server answers 304 when it did not
 * change, and the download returns this copy again.
 */
class CachedDownload(val bytes: ByteArray, val etag: String?)

/** the server sent more than the download allows; the rest was not read */
class ResponseTooLargeException(val maxBytes: Long) : IOException("The response is larger than $maxBytes bytes")

/** reads the body up to [maxBytes], so a huge answer fails before it fills the memory */
/** writes the body into [target] as it arrives, so a file of any size never has to fit into memory */
internal class FileDeserializer(private val target: java.io.File) : Deserializable<java.io.File> {
    override fun deserialize(response: Response): java.io.File {
        response.body().toStream().use { input -> target.outputStream().use { input.copyTo(it, 64 * 1024) } }
        return target
    }
}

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
