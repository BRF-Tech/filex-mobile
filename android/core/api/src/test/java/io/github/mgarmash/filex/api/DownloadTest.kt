package io.github.mgarmash.filex.api

import io.github.mgarmash.filex.model.RemotePath
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class DownloadTest {
    private lateinit var server: MockWebServer

    @Before
    fun startServer() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stopServer() {
        server.shutdown()
    }

    @Test
    fun downloadsWholeFileFrom200WhenOffsetIsZero() = runTest {
        val bytes = byteArrayOf(1, 2, 3, 4)
        server.enqueue(binary(200, bytes))
        val output = ByteArrayOutputStream()

        val result = client().download(path(), expectedSize = 4, offset = 0) { it.copyTo(output) }

        assertEquals(4L, result.bytesWritten)
        assertArrayEquals(bytes, output.toByteArray())
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/files/manager?action=download&path=Files%3A%2F%2Ffile.bin", request.path)
        assertEquals("bytes=0-", request.getHeader("Range"))
        assertEquals("Bearer api-token", request.getHeader("Authorization"))
        assertEquals("filex-android/test (Android test)", request.getHeader("User-Agent"))
    }

    @Test
    fun rejects200ForResumedDownloadBeforeSink() = runTest {
        server.enqueue(binary(200, byteArrayOf(1, 2)))
        var sinkCalled = false

        try {
            client().download(path(), expectedSize = 2, offset = 1) { sinkCalled = true }
            fail("expected IOException")
        } catch (error: java.io.IOException) {
            assertTrue(error.message.orEmpty().contains("instead of 206"))
        }
        assertFalse(sinkCalled)
    }

    @Test
    fun accepts206ForWholeFile() = runTest {
        server.enqueue(binary(206, byteArrayOf(1, 2, 3)).setHeader("Content-Range", "bytes 0-2/3"))
        val output = ByteArrayOutputStream()

        val result = client().download(path(), expectedSize = 3, offset = 0) { it.copyTo(output) }

        assertEquals(3L, result.bytesWritten)
        assertArrayEquals(byteArrayOf(1, 2, 3), output.toByteArray())
    }

    @Test
    fun accepts206ResumeWindow() = runTest {
        server.enqueue(binary(206, byteArrayOf(4, 5)).setHeader("Content-Range", "bytes 3-4/5"))
        val output = ByteArrayOutputStream()

        val result = client().download(path(), expectedSize = 5, offset = 3) { it.copyTo(output) }

        assertEquals(2L, result.bytesWritten)
        assertArrayEquals(byteArrayOf(4, 5), output.toByteArray())
        assertEquals("bytes=3-", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun rejectsWrong206WindowBeforeSink() = runTest {
        server.enqueue(binary(206, byteArrayOf(1)).setHeader("Content-Range", "bytes 0-0/5"))
        var sinkCalled = false

        try {
            client().download(path(), expectedSize = 5, offset = 3) { sinkCalled = true }
            fail("expected IOException")
        } catch (error: java.io.IOException) {
            assertTrue(error.message.orEmpty().contains("requested file window"))
        }
        assertFalse(sinkCalled)
    }

    @Test
    fun preparing202IsAnErrorBeforeSink() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(202)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"state":"preparing"}"""),
        )
        var sinkCalled = false

        try {
            client().download(path(), expectedSize = 100, offset = 0) { sinkCalled = true }
            fail("expected FilexApiException")
        } catch (error: FilexApiException) {
            assertTrue(error.message.orEmpty().contains("still preparing"))
        }
        assertFalse(sinkCalled)
    }

    @Test
    fun declaredTotalMismatchIsAnErrorBeforeSink() = runTest {
        server.enqueue(binary(206, byteArrayOf(1, 2, 3)).setHeader("Content-Range", "bytes 0-2/3"))
        var sinkCalled = false

        try {
            client().download(path(), expectedSize = 4, offset = 0) { sinkCalled = true }
            fail("expected SizeMismatchException")
        } catch (error: SizeMismatchException) {
            assertEquals(4L, error.expectedSize)
            assertEquals(3L, error.actualSize)
        }
        assertFalse(sinkCalled)
    }

    @Test
    fun shortBodyIsASizeMismatch() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setChunkedBody("abc", 3))

        try {
            client().download(path(), expectedSize = 4, offset = 0) { it.copyTo(ByteArrayOutputStream()) }
            fail("expected SizeMismatchException")
        } catch (error: SizeMismatchException) {
            assertEquals(4L, error.expectedSize)
            assertEquals(3L, error.actualSize)
        }
    }

    @Test
    fun longBodyIsASizeMismatch() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setChunkedBody("abcde", 5))

        try {
            client().download(path(), expectedSize = 4, offset = 0) { it.copyTo(ByteArrayOutputStream()) }
            fail("expected SizeMismatchException")
        } catch (error: SizeMismatchException) {
            assertEquals(4L, error.expectedSize)
            assertEquals(5L, error.actualSize)
        }
    }

    @Test
    fun unsatisfiableRangeOfEmptyFileProducesEmptyFile() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(416)
                .setHeader("Content-Range", "bytes */0")
                .setBody(""),
        )
        var sinkCalled = false
        val output = ByteArrayOutputStream()

        val result = client().download(path(), expectedSize = 0, offset = 0) {
            sinkCalled = true
            it.copyTo(output)
        }

        assertTrue(sinkCalled)
        assertEquals(0L, result.bytesWritten)
        assertEquals(0, output.size())
    }

    @Test
    fun downloadInputReadsAtMost64KiBPerCall() {
        val input = CountingChunkedInputStream(ByteArrayInputStream(ByteArray(130_000) { 7 }))
        val buffer = ByteArray(128 * 1024)
        var largestRead = 0
        var total = 0

        while (true) {
            val read = input.read(buffer, 0, buffer.size)
            if (read < 0) break
            largestRead = maxOf(largestRead, read)
            total += read
        }

        assertEquals(64 * 1024, largestRead)
        assertEquals(130_000, total)
        assertEquals(130_000L, input.count)
    }

    private fun binary(code: Int, bytes: ByteArray): MockResponse = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/octet-stream")
        .setBody(okio.Buffer().write(bytes))

    private fun client(): FilexClient = FilexClient(
        FilexClient.Config(
            baseUrl = server.url("/").toString(),
            tokenProvider = { "api-token" },
            userAgent = "filex-android/test (Android test)",
            okHttp = OkHttpClient(),
        ),
    )

    private fun path(): RemotePath = RemotePath.parse("Files://file.bin")
}
