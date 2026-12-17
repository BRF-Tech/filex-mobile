package io.github.mgarmash.filex.api.integration

import io.github.mgarmash.filex.api.FilexApiException
import io.github.mgarmash.filex.api.NotFoundException
import io.github.mgarmash.filex.api.PreconditionFailedException
import io.github.mgarmash.filex.api.UnauthorizedException
import io.github.mgarmash.filex.api.auth.PkceAttempt
import io.github.mgarmash.filex.api.upload.FileUploadSource
import io.github.mgarmash.filex.api.upload.UploadSource
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.model.RemotePath
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FilexApiContractIntegrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var server: IntegrationServer
    private lateinit var api: io.github.mgarmash.filex.api.FilexApi
    private lateinit var root: RemotePath

    @Before
    fun setUp() {
        server = IntegrationServer.require()
        api = server.client()
        root = RemotePath.parse("Files://it-" + UUID.randomUUID().toString().replace("-", ""))
        runBlocking { api.mkdir(root) }
    }

    @After
    fun tearDown() {
        if (::api.isInitialized && ::root.isInitialized) {
            runBlocking { runCatching { api.delete(root) } }
        }
    }

    @Test
    fun serverAuthAndDesktopHandoffWork(): Unit = runBlocking {
        assertTrue(api.health())
        val capabilities = api.capabilities()
        assertEquals("v0.62.1", capabilities.release)
        assertEquals(8L * 1024 * 1024, capabilities.chunkSize)
        assertTrue(api.storages().contains("Files"))
        assertEquals("admin@local", api.me().email)

        val session = api.passwordLogin("admin@local", server.adminPassword, null)
        assertTrue(session.isNotBlank())

        val attempt = PkceAttempt.generate()
        val complete = server.request(
            "POST",
            "/api/auth/desktop/complete",
            json = "{\"state\":\"${attempt.state}\",\"challenge\":\"${attempt.challenge}\",\"label\":\"filex-android integration\"}",
            bearer = session,
        )
        assertEquals(200, complete.first)
        val code = json.decodeFromString(DesktopCompleteResponse.serializer(), complete.second).code
        assertTrue(code.isNotBlank())
        val desktopToken = api.exchangeDesktopCode(attempt.state, code, attempt.verifier)
        assertTrue(desktopToken.isNotBlank())
        assertEquals("admin@local", server.client(desktopToken).me().email)

        val unauthorized = expectApiError(401) { server.client("not-a-real-token").me() }
        assertTrue(unauthorized is UnauthorizedException)
    }

    @Test
    fun browsingChangesDownloadsRangesAnd404MatchTheContract(): Unit = runBlocking {
        val sub = root.child("sub")
        api.mkdir(sub)
        val rootListing = api.list(root)
        assertTrue(rootListing.entries.any { it.path.name == "sub" && it.type == EntryType.DIR })
        assertFalse(rootListing.readOnly)

        val initialChanges = api.changes(root, null)
        assertTrue(initialChanges is io.github.mgarmash.filex.api.ChangesResult.Changed)
        val cursor = (initialChanges as io.github.mgarmash.filex.api.ChangesResult.Changed).cursor
        assertTrue(api.changes(root, cursor) is io.github.mgarmash.filex.api.ChangesResult.Unchanged)

        val bytes = ByteArray(1_537) { index -> (index * 31 % 251).toByte() }
        val progress = mutableListOf<Long>()
        val uploaded = api.uploadMultipart(sub, "small.bin", BytesUploadSource(bytes), null, progress::add)
        assertEquals(bytes.size.toLong(), progress.last())
        assertNotNull(uploaded.entry)
        val entry = api.list(sub).entries.single { it.path.name == "small.bin" }
        assertEquals(bytes.size.toLong(), entry.size)

        val whole = downloadBytes(api, entry.path, entry.size, 0)
        assertTrue(bytes.contentEquals(whole))
        val tail = downloadBytes(api, entry.path, entry.size, 100)
        assertTrue(bytes.copyOfRange(100, bytes.size).contentEquals(tail))

        val afterUpload = api.changes(root, cursor)
        assertTrue(afterUpload is io.github.mgarmash.filex.api.ChangesResult.Changed)
        assertFalse((afterUpload as io.github.mgarmash.filex.api.ChangesResult.Changed).cursor == cursor)

        expectApiError(404) { api.list(root.child("missing")) }
        expectApiError(404) {
            api.download(root.child("missing.bin"), 1, 0) { input -> input.readBytes() }
        }
    }

    @Test
    fun multipartConditionalWritesAndDeleteMatchTheContract(): Unit = runBlocking {
        val name = "expect.txt"
        val first = api.uploadMultipart(root, name, BytesUploadSource("one".toByteArray()), "none") {}
        assertNotNull(first.entry)
        val firstEntry = requireNotNull(first.entry)

        val precondition = expectApiError(412) {
            api.uploadMultipart(root, name, BytesUploadSource("two".toByteArray()), "0:0") {}
        }
        assertTrue(precondition is PreconditionFailedException)

        val overwrite = api.uploadMultipart(
            root,
            name,
            BytesUploadSource("two".toByteArray()),
            "${firstEntry.size}:${firstEntry.lastModified}",
        ) {}
        assertNotNull(overwrite.entry)
        val overwritten = api.list(root).entries.single { it.path.name == name }
        assertEquals("two", String(downloadBytes(api, overwritten.path, overwritten.size, 0)))

        val doomed = root.child("doomed")
        api.mkdir(doomed)
        api.delete(doomed)
        val missing = expectApiError(404) { api.list(doomed) }
        assertTrue(missing is NotFoundException)
    }

    @Test
    fun stagedUploadResumesBetweenChunksCommitsAndAbortRemovesASession(): Unit = runBlocking {
        val size = 9L * 1024 * 1024
        val local = temp.newFile("large.bin")
        local.outputStream().use { output ->
            val block = ByteArray(64 * 1024) { index -> (index % 251).toByte() }
            var remaining = size
            while (remaining > 0) {
                val count = minOf(block.size.toLong(), remaining).toInt()
                output.write(block, 0, count)
                remaining -= count
            }
        }
        val source = FileUploadSource(local)
        val sha256 = sha256Hex(source)
        val session = api.stagedBegin(root, "large.bin", size, sha256)
        assertTrue(session.id.isNotBlank())
        assertTrue(session.chunkSize in 1 until size)

        val firstLength = session.chunkSize
        val first = api.stagedPut(session.id, source, 0, firstLength, size) {}
        assertEquals(firstLength, first.offset)

        // A client that stopped here left no local state; the server status is the resume oracle.
        val resume = api.stagedStatus(session.id)
        assertEquals(firstLength, resume.offset)
        assertFalse(resume.complete)
        val rest = api.stagedPut(session.id, source, resume.offset, size - resume.offset, size) {}
        assertEquals(size, rest.offset)

        val commit = api.stagedCommit(session.id, "none")
        assertTrue(commit.path.endsWith("large.bin"))
        assertTrue(commit.opId > 0)
        var op = api.op(commit.opId)
        repeat(50) {
            if (op.status == "ok" || op.status == "failed" || op.status == "partial") return@repeat
            Thread.sleep(100)
            op = api.op(commit.opId)
        }
        assertEquals("ok", op.status)
        val entry = api.list(root).entries.single { it.path.name == "large.bin" }
        assertEquals(size, entry.size)
        assertEquals(sha256, sha256Hex(downloadBytes(api, entry.path, entry.size, 0)))

        val abandoned = api.stagedBegin(root, "abandoned.bin", size, sha256)
        api.stagedAbort(abandoned.id)
        expectApiError(404) { api.stagedStatus(abandoned.id) }
    }

    @Test
    fun shareCreateListRevokeAndPublic410MatchTheContract(): Unit = runBlocking {
        val bytes = "share me".toByteArray()
        api.uploadMultipart(root, "share.txt", BytesUploadSource(bytes), "none") {}
        val path = root.child("share.txt")
        val created = api.createShare(
            path,
            pin = true,
            expiresAt = Instant.now().plus(1, ChronoUnit.DAYS),
            maxDownloads = 10,
        )
        assertTrue(created.id > 0)
        assertTrue(created.token.isNotBlank())
        assertTrue(created.hasPin)
        assertNotNull(created.passwordPin)
        assertTrue(created.maxDownloads == 10)

        val mine = api.myShares(activeOnly = true, limit = 100, offset = 0)
        assertTrue(mine.items.any { it.id == created.id && it.token == created.token })

        val publicBefore = server.request("GET", "/api/public/s/${created.token}")
        assertEquals(200, publicBefore.first)
        api.revokeShare(created.id)
        val publicAfter = server.request("GET", "/api/public/s/${created.token}")
        assertEquals(410, publicAfter.first)
    }

    @Test
    fun bellNotificationsAndPushSubscriptionsMatchTheContract(): Unit = runBlocking {
        api.uploadMultipart(root, "notify.txt", BytesUploadSource("notify".toByteArray()), "none") {}
        val wantedSuffix = root.rel + "/notify.txt"
        var notification = api.notifications(unreadOnly = false, limit = 50, offset = 0)
            .items.firstOrNull { it.target.path == wantedSuffix }
        repeat(20) {
            if (notification != null) return@repeat
            Thread.sleep(100)
            notification = api.notifications(unreadOnly = false, limit = 50, offset = 0)
                .items.firstOrNull { it.target.path == wantedSuffix }
        }
        assertNotNull(notification)
        val row = requireNotNull(notification)
        assertEquals("file.uploaded", row.event)
        assertEquals(io.github.mgarmash.filex.api.NotificationTargetKind.FILE, row.target.kind)
        assertTrue(row.opens)

        api.markRead(row.id)
        val reread = api.notifications(unreadOnly = false, limit = 50, offset = 0).items.first { it.id == row.id }
        assertNotNull(reread.readAt)
        api.markAllRead()
        assertEquals(0, api.unreadCount())

        val session = api.passwordLogin("admin@local", server.adminPassword, null)
        val before = api.pushStatus(session)
        assertTrue(before.available)
        assertTrue(!before.publicKey.isNullOrBlank())

        val keys = PushKeys.generate()
        val endpoint = "https://updates.push.services.mozilla.com/wpush/v2/filex-android-it-" + UUID.randomUUID()
        var deviceId = 0L
        try {
            deviceId = api.pushSubscribe(session, endpoint, keys.p256dh, keys.auth, "filex-android integration")
            assertTrue(deviceId > 0)
            val after = api.pushStatus(session)
            assertTrue(after.devices.any { it.id == deviceId && it.label == "filex-android integration" })
        } finally {
            if (deviceId > 0) {
                server.request("DELETE", "/api/notifications/push/subscriptions/$deviceId", bearer = session)
            }
        }
    }

    private suspend fun expectApiError(status: Int, block: suspend () -> Unit): FilexApiException {
        val error = runCatching { block() }.exceptionOrNull()
            ?: throw AssertionError("expected HTTP $status but the call succeeded")
        if (error !is FilexApiException) throw AssertionError("expected FilexApiException, got ${error.javaClass.name}", error)
        assertEquals(status, error.status)
        return error
    }

    private class BytesUploadSource(
        private val bytes: ByteArray,
    ) : UploadSource {
        override val size: Long
            get() = bytes.size.toLong()

        override fun openAt(offset: Long): InputStream {
            require(offset in 0..bytes.size.toLong())
            return ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
        }
    }

    private data class PushKeys(val p256dh: String, val auth: String) {
        companion object {
            fun generate(random: SecureRandom = SecureRandom()): PushKeys {
                val generator = KeyPairGenerator.getInstance("EC")
                generator.initialize(256, random)
                val public = generator.generateKeyPair().public as ECPublicKey
                val x = public.w.affineX.toByteArray().unsigned32()
                val y = public.w.affineY.toByteArray().unsigned32()
                val point = ByteArray(65)
                point[0] = 4
                System.arraycopy(x, 0, point, 1, 32)
                System.arraycopy(y, 0, point, 33, 32)
                val auth = ByteArray(16)
                random.nextBytes(auth)
                val encoder = Base64.getUrlEncoder().withoutPadding()
                return PushKeys(
                    p256dh = encoder.encodeToString(point),
                    auth = encoder.encodeToString(auth),
                )
            }

            private fun ByteArray.unsigned32(): ByteArray {
                val out = ByteArray(32)
                if (size <= 32) {
                    System.arraycopy(this, 0, out, 32 - size, size)
                } else {
                    System.arraycopy(this, size - 32, out, 0, 32)
                }
                return out
            }
        }
    }

    @Serializable
    private data class DesktopCompleteResponse(val code: String = "")
}

private suspend fun downloadBytes(
    api: io.github.mgarmash.filex.api.FilexApi,
    path: RemotePath,
    expectedSize: Long,
    offset: Long,
): ByteArray {
    val output = ByteArrayOutputStream()
    val result = api.download(path, expectedSize, offset) { input ->
        input.copyTo(output)
    }
    assertEquals(output.size().toLong(), result.bytesWritten)
    return output.toByteArray()
}

private fun sha256Hex(source: UploadSource): String {
    val digest = MessageDigest.getInstance("SHA-256")
    source.openAt(0).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
