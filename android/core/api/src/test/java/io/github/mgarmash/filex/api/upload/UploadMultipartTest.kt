package io.github.mgarmash.filex.api.upload

import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.api.PreconditionFailedException
import io.github.mgarmash.filex.model.RemotePath
import java.io.InputStream
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class UploadMultipartTest {
    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    @Test
    fun multipartFieldsUseWireNamesAndOrderAndExpectIsSent() = runTest {
        enqueueListing()
        val source = BytesSource(byteArrayOf(1, 2, 3))

        val result = client().uploadMultipart(dir(), "hello.bin", source, "10:20") {}

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertTrue(request.path.orEmpty().startsWith("/api/files/manager?action=upload"))
        val body = request.body.readUtf8()
        val pathIndex = body.indexOf("name=\"path\"")
        val expectIndex = body.indexOf("name=\"expect\"")
        val fileIndex = body.indexOf("name=\"file[]\"; filename=\"hello.bin\"")
        assertTrue(pathIndex >= 0)
        assertTrue(expectIndex > pathIndex)
        assertTrue(fileIndex > expectIndex)
        assertTrue(body.contains("\r\nFiles://docs\r\n"))
        assertTrue(body.contains("\r\n10:20\r\n"))
        assertEquals(88L, result.nodeId)
    }

    @Test
    fun multipart412IsPreconditionFailed() = runTest {
        server.enqueue(json(412, """{"error":"the file changed on the server since it was listed"}"""))
        try {
            client().uploadMultipart(dir(), "hello.bin", BytesSource(byteArrayOf(1)), "10:20") {}
            fail("expected PreconditionFailedException")
        } catch (error: PreconditionFailedException) {
            assertEquals(412, error.status)
        }
    }

    @Test
    fun fiftyMegabyteSourceIsReadIncrementally() = runTest {
        enqueueListing()
        val size = 50L * 1024L * 1024L
        val source = GeneratedSource(size)
        var finalProgress = 0L

        client().uploadMultipart(dir(), "large.bin", source, null) { finalProgress = it }

        val request = server.takeRequest()
        assertNotNull(request.getHeader("Content-Length"))
        assertEquals(size, finalProgress)
        assertTrue("expected many input reads, got ${source.readCalls}", source.readCalls > size / (64 * 1024))
        assertTrue("largest requested read was ${source.largestRequestedRead}", source.largestRequestedRead <= 64 * 1024)
    }

    private fun client(): FilexClient = FilexClient(
        FilexClient.Config(
            baseUrl = server.url("/").toString(),
            tokenProvider = { "api-token" },
            userAgent = "filex-android/test (Android test)",
            okHttp = OkHttpClient(),
        ),
    )

    private fun enqueueListing() {
        server.enqueue(json(200, """{"files":[{"path":"Files://docs/hello.bin","basename":"hello.bin","type":"file","size":3,"last_modified":20,"id":88}]}"""))
    }

    private fun json(code: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun dir(): RemotePath = RemotePath.parse("Files://docs")

    private class BytesSource(private val bytes: ByteArray) : UploadSource {
        override val size: Long get() = bytes.size.toLong()
        override fun openAt(offset: Long): InputStream {
            val input = bytes.inputStream()
            input.skip(offset)
            return input
        }
    }

    private class GeneratedSource(override val size: Long) : UploadSource {
        var readCalls = 0
        var largestRequestedRead = 0
        override fun openAt(offset: Long): InputStream = object : InputStream() {
            private var position = offset
            override fun read(): Int = if (position < size) {
                position++
                0
            } else {
                -1
            }
            override fun read(buffer: ByteArray, offsetInBuffer: Int, length: Int): Int {
                if (position >= size) return -1
                readCalls++
                largestRequestedRead = maxOf(largestRequestedRead, length)
                val count = minOf(length, 8193, (size - position).toInt())
                for (index in 0 until count) {
                    buffer[offsetInBuffer + index] = ((position + index) % 251).toByte()
                }
                position += count
                return count
            }
        }
    }
}
