package de.markusressel.mkdocsrestclient

import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.fuel.core.requests.DefaultBody
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InterruptedIOException
import java.net.URL
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FileDeserializerTest {

    private val target: File = Files.createTempFile("download", null).toFile()

    @AfterTest
    fun cleanUp() {
        Thread.interrupted()
        target.delete()
    }

    private fun response(bytes: ByteArray, contentLength: Long) = Response(
        url = URL("http://localhost/resource/a/"),
        statusCode = 200,
        contentLength = contentLength,
        body = DefaultBody.from({ ByteArrayInputStream(bytes) }, null),
    )

    @Test
    fun `the whole file is written`() {
        FileDeserializer(target).deserialize(response(ByteArray(100) { it.toByte() }, contentLength = 100))

        assertContentEquals(ByteArray(100) { it.toByte() }, target.readBytes())
    }

    @Test
    fun `a file of unknown length is written as it is`() {
        FileDeserializer(target).deserialize(response(ByteArray(7), contentLength = -1))

        assertEquals(7, target.length())
    }

    @Test
    fun `a download that ends early fails`() {
        val error = assertFailsWith<IncompleteDownloadException> {
            FileDeserializer(target).deserialize(response(ByteArray(60), contentLength = 100))
        }
        assertEquals(60, error.receivedBytes)
        assertEquals(100, error.expectedBytes)
    }

    @Test
    fun `a cancelled download stops`() {
        Thread.currentThread().interrupt()

        assertFailsWith<InterruptedIOException> {
            FileDeserializer(target).deserialize(response(ByteArray(100), contentLength = 100))
        }
    }
}
