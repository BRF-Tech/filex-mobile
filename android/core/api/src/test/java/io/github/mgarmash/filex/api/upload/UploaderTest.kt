package io.github.mgarmash.filex.api.upload

import io.github.mgarmash.filex.api.FilexApiException
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.api.PreconditionFailedException
import io.github.mgarmash.filex.model.RemotePath
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class UploaderTest {
    private lateinit var fake: FakeStagedServer

    @Before
    fun startServer() {
        fake = FakeStagedServer(chunkSize = 4)
        fake.start()
    }

    @After
    fun stopServer() {
        fake.shutdown()
    }

    @Test
    fun stagedHappyPathSendsThreeGridChunksAndDeletesBookmark() = runTest {
        val data = bytes(10)
        val store = InMemoryUploadBookmarkStore()

        val result = uploader().upload(dir(), "a.bin", ByteArrayUploadSource(data), "local-1", 1L, "10:20", store) {}

        assertEquals(99L, result.nodeId)
        assertEquals("Files://docs/a.bin", result.path.toString())
        assertEquals(listOf(0L to 3L, 4L to 7L, 8L to 9L), fake.putRanges())
        assertEquals(10L, fake.wireBytes())
        assertEquals(1, fake.beginCalls())
        assertEquals(1, fake.commitCalls())
        assertTrue(store.isEmpty())
        assertEquals("sha256:" + sha256Hex(data), fake.beginHashes().single())
        assertEquals("10:20", fake.commitExpects().single())
        assertEquals(listOf("4", "4", "2"), fake.putContentLengths())
    }

    @Test
    fun resumeAfterCancellationBetweenChunksSendsOnlyMissingBytes() = runTest {
        val data = bytes(10)
        lateinit var job: Job
        val cancellingStore = object : InMemoryUploadBookmarkStore() {
            override suspend fun save(bookmark: UploadBookmark) {
                super.save(bookmark)
                if (bookmark.offset == 4L) {
                    job.cancel(CancellationException("test cancellation"))
                }
            }
        }
        job = launch(start = CoroutineStart.LAZY) {
            uploader().upload(dir(), "a.bin", ByteArrayUploadSource(data), "local-1", 1L, null, cancellingStore) {}
        }
        job.start()
        job.join()

        val store = cancellingStore
        val bookmark = store.all().singleOrNull()
        assertNotNull(bookmark)
        assertEquals(4L, bookmark!!.offset)
        assertEquals(listOf(0L to 3L), fake.putRanges())
        val wireBefore = fake.wireBytes()

        uploader().upload(dir(), "a.bin", ByteArrayUploadSource(data), "local-1", 1L, null, store) {}

        assertEquals(1, fake.beginCalls())
        assertEquals(listOf(0L to 3L, 4L to 7L, 8L to 9L), fake.putRanges())
        assertEquals(6L, fake.wireBytes() - wireBefore)
        assertTrue(store.isEmpty())
    }

    @Test
    fun lostPutResponseIsNotResentWhenStatusShowsTheChunkLanded() = runTest {
        val data = bytes(10)
        val store = InMemoryUploadBookmarkStore()
        fake.dropNextPutResponse = true

        uploader().upload(dir(), "a.bin", ByteArrayUploadSource(data), "local-1", 1L, null, store) {}

        assertEquals(listOf(0L to 3L, 4L to 7L, 8L to 9L), fake.putRanges())
        assertEquals(10L, fake.wireBytes())
        assertTrue("the retry loop must ask the resume oracle", fake.statusCalls() > 0)
        assertTrue(store.isEmpty())
    }

    @Test
    fun shortChunk400IsRetried() = runTest {
        val data = bytes(5)
        val store = InMemoryUploadBookmarkStore()
        fake.shortChunkFailures = 1

        uploader().upload(dir(), "a.bin", ByteArrayUploadSource(data), "local-1", 1L, null, store) {}

        assertEquals(listOf(0L to 3L, 0L to 3L, 4L to 4L), fake.putRanges())
        assertEquals(9L, fake.wireBytes())
        assertTrue(store.isEmpty())
    }

    @Test
    fun put403IsFinalAndKeepsBookmark() = runTest {
        val store = InMemoryUploadBookmarkStore()
        fake.forbidPuts = true

        try {
            uploader().upload(dir(), "a.bin", ByteArrayUploadSource(bytes(5)), "local-1", 1L, null, store) {}
            fail("expected FilexApiException")
        } catch (error: FilexApiException) {
            assertEquals(403, error.status)
        }
        assertEquals(listOf(0L to 3L), fake.putRanges())
        assertEquals(1, store.all().size)
    }

    @Test
    fun begin501FallsBackToMultipart() = runTest {
        val data = bytes(10)
        val store = InMemoryUploadBookmarkStore()
        fake.beginStatus = 501

        val result = uploader().upload(dir(), "a.bin", ByteArrayUploadSource(data), "local-1", 1L, null, store) {}

        assertEquals(1, fake.beginCalls())
        assertEquals(0, fake.putRanges().size)
        assertTrue(fake.multipartBytes() >= data.size.toLong())
        assertTrue(store.isEmpty())
        assertEquals("Files://docs/a.bin", result.path.toString())
    }

    @Test
    fun commit412KeepsBookmark() = runTest {
        val store = InMemoryUploadBookmarkStore()
        fake.commitStatus = 412

        try {
            uploader().upload(dir(), "a.bin", ByteArrayUploadSource(bytes(5)), "local-1", 1L, "10:20", store) {}
            fail("expected PreconditionFailedException")
        } catch (error: PreconditionFailedException) {
            assertEquals(412, error.status)
        }
        val bookmark = store.all().single()
        assertEquals(5L, bookmark.offset)
    }

    @Test
    fun failedOpKeepsBookmark() = runTest {
        val store = InMemoryUploadBookmarkStore()
        fake.opStatus = "failed"
        fake.opError = "driver refused"

        try {
            uploader().upload(dir(), "a.bin", ByteArrayUploadSource(bytes(5)), "local-1", 1L, null, store) {}
            fail("expected StagedTransferException")
        } catch (error: StagedTransferException) {
            assertEquals("failed", error.opStatus)
            assertTrue(error.message.orEmpty().contains("driver refused"))
        }
        assertEquals(1, store.all().size)
    }

    @Test
    fun bookmarkSizeMismatchBeginsAnewWithoutAskingTheOldSession() = runTest {
        val data = bytes(5)
        val store = InMemoryUploadBookmarkStore()
        store.save(bookmark(storeKey("local-1"), "old", data.size + 1L, 1L))

        uploader().upload(dir(), "a.bin", ByteArrayUploadSource(data), "local-1", 1L, null, store) {}

        assertEquals(0, fake.statusCalls())
        assertEquals(1, fake.beginCalls())
        assertTrue(store.isEmpty())
    }

    @Test
    fun expiredStoredSessionBeginsAnew() = runTest {
        val data = bytes(5)
        val store = InMemoryUploadBookmarkStore()
        store.save(bookmark(storeKey("local-1"), "missing", data.size.toLong(), 1L))

        uploader().upload(dir(), "a.bin", ByteArrayUploadSource(data), "local-1", 1L, null, store) {}

        assertEquals(1, fake.statusCalls())
        assertEquals(1, fake.beginCalls())
        assertTrue(store.isEmpty())
    }

    private fun uploader(): Uploader = Uploader(
        api = client(),
        baseUrl = fake.url(),
        stagedThreshold = 4,
        sleeper = {},
    )

    private fun client(): FilexClient = FilexClient(
        FilexClient.Config(
            baseUrl = fake.url(),
            tokenProvider = { "api-token" },
            userAgent = "filex-android/test (Android test)",
            okHttp = OkHttpClient(),
        ),
    )

    private fun dir(): RemotePath = RemotePath.parse("Files://docs")

    private fun storeKey(localId: String): String {
        val input = fake.url().removeSuffix("/") + "|Files://docs/a.bin|" + localId
        return MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).toHex()
    }

    private fun bookmark(key: String, id: String, size: Long, mtime: Long): UploadBookmark =
        UploadBookmark(key, id, "Files://docs/a.bin", "local-1", size, mtime, 4, 0, "sha256:abc")

    private companion object {
        fun bytes(size: Int): ByteArray = ByteArray(size) { (it * 31 + 7).toByte() }
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
        fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}

private open class ByteArrayUploadSource(
    private val bytes: ByteArray,
) : UploadSource {
    override val size: Long
        get() = bytes.size.toLong()

    override fun openAt(offset: Long): InputStream {
        val input = ByteArrayInputStream(bytes)
        var remaining = offset
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped <= 0) break
            remaining -= skipped
        }
        return input
    }
}

private open class InMemoryUploadBookmarkStore : UploadBookmarkStore {
    private val bookmarks = mutableMapOf<String, UploadBookmark>()
    override suspend fun find(key: String): UploadBookmark? = bookmarks[key]
    override suspend fun save(bookmark: UploadBookmark) {
        bookmarks[bookmark.key] = bookmark
    }
    override suspend fun delete(key: String) {
        bookmarks.remove(key)
    }
    fun all(): List<UploadBookmark> = bookmarks.values.toList()
    fun isEmpty(): Boolean = bookmarks.isEmpty()
}

private class FakeStagedServer(
    private val chunkSize: Long,
) {
    private val server = MockWebServer()
    private val lock = Any()
    private data class Session(
        val id: String,
        val path: String,
        val name: String,
        val total: Long,
        val hash: String,
        val parts: MutableMap<Int, ByteArray> = mutableMapOf(),
    ) {
        fun offset(): Long {
            var offset = 0L
            var part = 1
            while (true) {
                val bytes = parts[part] ?: return offset
                offset += bytes.size
                part++
            }
        }
        fun complete(chunk: Long): Boolean {
            val expected = ((total + chunk - 1) / chunk).toInt()
            return parts.size == expected && offset() == total
        }
    }

    private val sessions = mutableMapOf<String, Session>()
    private var nextId = 0
    private val ranges = mutableListOf<Pair<Long, Long>>()
    private val contentLengths = mutableListOf<String?>()
    private val beginHashes = mutableListOf<String>()
    private val commitExpects = mutableListOf<String?>()
    private var wire = 0L
    private var multipart = 0L
    private var begins = 0
    private var commits = 0
    private var statuses = 0

    var beginStatus: Int? = null
    var commitStatus: Int? = null
    var shortChunkFailures = 0
    var forbidPuts = false
    var dropNextPutResponse = false
    var opStatus = "ok"
    var opError: String? = null

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handle(request)
        }
    }

    fun start() = server.start()
    fun shutdown() = server.shutdown()
    fun url(): String = server.url("/").toString()
    fun putRanges(): List<Pair<Long, Long>> = synchronized(lock) { ranges.toList() }
    fun putContentLengths(): List<String> = synchronized(lock) { contentLengths.mapNotNull { it } }
    fun beginHashes(): List<String> = synchronized(lock) { beginHashes.toList() }
    fun commitExpects(): List<String?> = synchronized(lock) { commitExpects.toList() }
    fun wireBytes(): Long = synchronized(lock) { wire }
    fun multipartBytes(): Long = synchronized(lock) { multipart }
    fun beginCalls(): Int = synchronized(lock) { begins }
    fun commitCalls(): Int = synchronized(lock) { commits }
    fun statusCalls(): Int = synchronized(lock) { statuses }

    private fun handle(request: RecordedRequest): MockResponse {
        val rawPath = request.path.orEmpty()
        val path = rawPath.substringBefore('?')
        return when {
            path == "/api/files/upload/begin" && request.method == "POST" -> begin(request)
            path.startsWith("/api/files/upload/") && path.endsWith("/commit") -> commit(request, path)
            path.startsWith("/api/files/upload/") -> session(request, path)
            path.startsWith("/api/files/ops/") -> json(200, """{"id":7,"kind":"upload","status":"$opStatus","error":${opError.jsonString()}}""")
            path == "/api/files/manager" -> multipart(request)
            else -> json(404, """{"error":"no route"}""")
        }
    }

    private fun begin(request: RecordedRequest): MockResponse {
        synchronized(lock) { begins++ }
        beginStatus?.let { return json(it, """{"error":"staged uploads unavailable"}""") }
        val text = request.body.readUtf8()
        val size = Regex("\\\"size\\\":(\\d+)").find(text)?.groupValues?.get(1)?.toLong() ?: 0L
        val hash = Regex("\\\"hash\\\":\\\"([^\\\"]+)").find(text)?.groupValues?.get(1).orEmpty()
        val path = Regex("\\\"path\\\":\\\"([^\\\"]+)").find(text)?.groupValues?.get(1).orEmpty()
        val name = Regex("\\\"name\\\":\\\"([^\\\"]+)").find(text)?.groupValues?.get(1).orEmpty()
        val id = synchronized(lock) {
            nextId++
            beginHashes += hash
            val sessionId = "upload-$nextId"
            sessions[sessionId] = Session(sessionId, path, name, size, hash)
            sessionId
        }
        return json(200, """{"id":"$id","chunk_size":$chunkSize,"offset":0,"total_size":$size,"state":"staging"}""")
    }

    private fun session(request: RecordedRequest, path: String): MockResponse {
        val id = path.removePrefix("/api/files/upload/")
        if (request.method == "GET") synchronized(lock) { statuses++ }
        val session = synchronized(lock) { sessions[id] } ?: return json(404, """{"error":"upload not found"}""")
        return when (request.method) {
            "GET" -> statusJson(session)
            "DELETE" -> {
                synchronized(lock) { sessions.remove(id) }
                json(200, """{"ok":true}""")
            }
            "PUT" -> put(request, session)
            else -> json(405, """{"error":"method"}""")
        }
    }

    private fun put(request: RecordedRequest, session: Session): MockResponse {
        val range = request.getHeader("Content-Range").orEmpty()
        val match = Regex("bytes (\\d+)-(\\d+)/(\\d+)").find(range)
            ?: return json(400, """{"error":"bad Content-Range"}""")
        val start = match.groupValues[1].toLong()
        val end = match.groupValues[2].toLong()
        val total = match.groupValues[3].toLong()
        val bytes = request.body.readByteArray()
        synchronized(lock) {
            ranges += start to end
            contentLengths += request.getHeader("Content-Length")
            wire += bytes.size
        }
        if (forbidPuts) return json(403, """{"error":"forbidden"}""")
        if (total != session.total || start % chunkSize != 0L || end - start + 1 != bytes.size.toLong()) {
            return json(400, """{"error":"bad chunk"}""")
        }
        if (shortChunkFailures > 0) {
            shortChunkFailures--
            return json(400, """{"error":"SHORT_CHUNK","code":"SHORT_CHUNK"}""")
        }
        synchronized(lock) {
            session.parts[(start / chunkSize).toInt() + 1] = bytes
        }
        if (dropNextPutResponse) {
            dropNextPutResponse = false
            return json(200, """{"error":"cut"}""")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        }
        return statusJson(session)
    }

    private fun commit(request: RecordedRequest, path: String): MockResponse {
        val id = path.removePrefix("/api/files/upload/").removeSuffix("/commit")
        val session = synchronized(lock) { sessions[id] } ?: return json(404, """{"error":"upload not found"}""")
        synchronized(lock) {
            commits++
            commitExpects += request.requestUrl?.queryParameter("expect")
        }
        commitStatus?.let { return json(it, """{"code":"PRECONDITION_FAILED","error":"the file changed on the server since it was listed"}""") }
        if (!session.complete(chunkSize)) return json(409, """{"error":"upload incomplete"}""")
        return json(202, """{"op_id":7,"node_id":99,"path":"${session.path}/${session.name}","transfer_state":"staged"}""")
    }

    private fun multipart(request: RecordedRequest): MockResponse {
        val bytes = request.body.readByteArray()
        synchronized(lock) { multipart += bytes.size }
        return json(200, """{"files":[{"path":"Files://docs/a.bin","basename":"a.bin","type":"file","size":10,"last_modified":20,"id":88}]}""")
    }

    private fun statusJson(session: Session): MockResponse {
        val offset = session.offset()
        return json(200, """{"id":"${session.id}","offset":$offset,"received":$offset,"total_size":${session.total},"chunk_size":$chunkSize,"state":"staging","complete":${session.complete(chunkSize)}}""")
    }

    private fun json(code: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun String?.jsonString(): String = if (this == null) "null" else "\"$this\""
}
