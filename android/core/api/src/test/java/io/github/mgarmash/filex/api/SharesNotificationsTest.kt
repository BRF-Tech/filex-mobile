package io.github.mgarmash.filex.api

import io.github.mgarmash.filex.model.RemotePath
import java.time.Instant
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class SharesNotificationsTest {
    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    @Test
    fun createShareSendsWireShapeAndMapsAnswer() = runTest {
        enqueue(200, """{"share":{"id":12,"token":"tok","url":"https://x/s/tok","kind":"file","has_pin":true,"password_pin":"1234","expires_at":"2026-12-08T10:15:30Z","max_downloads":3},"expiry_clamped":true}""")

        val share = client().createShare(
            RemotePath.parse("Files://docs/report.pdf"),
            pin = true,
            expiresAt = Instant.parse("2026-12-08T10:15:30Z"),
            maxDownloads = 3,
        )

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/files/share", request.path)
        assertEquals(
            """{"path":"Files://docs/report.pdf","password":true,"expires_at":"2026-12-08T10:15:30Z","max_downloads":3}""",
            request.body.readUtf8(),
        )
        assertEquals(12L, share.id)
        assertEquals("tok", share.token)
        assertEquals("https://x/s/tok", share.url)
        assertEquals("file", share.kind)
        assertTrue(share.hasPin)
        assertEquals("1234", share.passwordPin)
        assertEquals(Instant.parse("2026-12-08T10:15:30Z"), share.expiresAt)
        assertEquals(3, share.maxDownloads)
        assertTrue(share.expiryClamped)
    }

    @Test
    fun mySharesAndRevokeUseDocumentedRequestsAndMapRows() = runTest {
        enqueue(200, """{"items":[{"share":{"id":9,"token":"tok","has_pin":false,"expires_at":null,"max_downloads":null,"download_count":2,"state":"active","kind":"dir","created_at":"2026-12-01T01:02:03Z"},"node_path":"Files://docs","storage_name":"Files","url":"https://x/s/tok"}],"total":7}""")
        val page = client().myShares(activeOnly = true, limit = 50, offset = 100)

        var request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/shares?limit=50&offset=100&active=true", request.path)
        assertEquals(7L, page.total)
        val item = page.items.single()
        assertEquals(9L, item.id)
        assertEquals("tok", item.token)
        assertEquals("dir", item.kind)
        assertEquals("Files://docs", item.nodePath)
        assertEquals("Files", item.storageName)
        assertEquals(2, item.downloadCount)
        assertEquals("active", item.state)
        assertEquals(Instant.parse("2026-12-01T01:02:03Z"), item.createdAt)
        assertNull(item.expiresAt)

        enqueue(200, """{"ok":true}""")
        client().revokeShare(9)
        request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/api/files/share/9", request.path)
    }

    @Test
    fun notificationsMapTargetsMetaAndUseReadEndpoints() = runTest {
        enqueue(200, """{"items":[{"id":5,"event":"share.created","severity":"info","title":"Shared","body":"body","meta":{"path":"Files://docs"},"target":{"kind":"file","storage":"Files","path":"docs/a.txt"},"opens":true,"created_at":"2026-12-01T01:02:03Z","read_at":null},{"id":6,"event":"x","severity":"warn","title":"t","body":"","target":{"kind":"future"},"created_at":"bad-date"}],"total":2}""")
        val page = client().notifications(unreadOnly = true, limit = 50, offset = 0)

        val request = server.takeRequest()
        assertEquals("/api/notifications?unread=true&limit=50&offset=0", request.path)
        assertEquals(2L, page.total)
        val first = page.items[0]
        assertEquals(5L, first.id)
        assertEquals("share.created", first.event)
        assertEquals("info", first.severity)
        assertEquals("Files://docs", first.meta!!.jsonObject["path"]!!.jsonPrimitive.content)
        assertEquals(NotificationTargetKind.FILE, first.target.kind)
        assertEquals("Files", first.target.storage)
        assertEquals("docs/a.txt", first.target.path)
        assertTrue(first.opens)
        assertEquals(Instant.parse("2026-12-01T01:02:03Z"), first.createdAt)
        assertNull(first.readAt)
        assertEquals(NotificationTargetKind.NONE, page.items[1].target.kind)
        assertNull(page.items[1].createdAt)

        enqueue(200, """{"count":4}""")
        assertEquals(4, client().unreadCount())
        assertEquals("/api/notifications/unread-count", server.takeRequest().path)
        enqueue(200, """{"ok":true}""")
        client().markRead(5)
        var read = server.takeRequest()
        assertEquals("POST", read.method)
        assertEquals("/api/notifications/5/read", read.path)
        enqueue(200, """{"ok":true}""")
        client().markAllRead()
        read = server.takeRequest()
        assertEquals("/api/notifications/read-all", read.path)
    }

    @Test
    fun pushStatusUsesSessionBearerTokenAndMapsDevices() = runTest {
        enqueue(200, """{"available":true,"public_key":"vapid","devices":[{"id":3,"endpoint_hash":"hash","label":"Pixel","service":"fcm","created_at":"2026-12-01T01:02:03Z","last_ok_at":"2026-12-02T01:02:03Z"}]}""")

        val status = client().pushStatus("session-token")

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/notifications/push", request.path)
        assertEquals("Bearer session-token", request.getHeader("Authorization"))
        assertTrue(status.available)
        assertEquals("vapid", status.publicKey)
        val device = status.devices.single()
        assertEquals(3L, device.id)
        assertEquals("hash", device.endpointHash)
        assertEquals("Pixel", device.label)
        assertEquals("fcm", device.service)
        assertEquals(Instant.parse("2026-12-02T01:02:03Z"), device.lastOkAt)
    }

    @Test
    fun pushSubscribeUsesSessionAndWireShape() = runTest {
        enqueue(201, """{"id":31,"endpoint_hash":"hash","label":"Pixel"}""")

        val id = client().pushSubscribe(
            session = "session-token",
            endpoint = "https://push.example/sub",
            p256dh = "p256dh-secret",
            auth = "auth-secret",
            label = "Pixel",
        )

        val request = server.takeRequest()
        assertEquals(31L, id)
        assertEquals("POST", request.method)
        assertEquals("/api/notifications/push/subscriptions", request.path)
        assertEquals("Bearer session-token", request.getHeader("Authorization"))
        assertEquals(
            """{"endpoint":"https://push.example/sub","keys":{"p256dh":"p256dh-secret","auth":"auth-secret"},"label":"Pixel"}""",
            request.body.readUtf8(),
        )
    }

    @Test
    fun pushErrorsMapToTypedExceptions() = runTest {
        enqueue(400, """{"error":"push_endpoint_refused","message":"endpoint host is not accepted"}""")
        assertThrows(PushEndpointRefusedException::class.java) { client().pushSubscribe("s", "https://evil.example", "p", "a", "l") }
        server.takeRequest()

        enqueue(400, """{"error":"push_keys_invalid","message":"bad keys"}""")
        assertThrows(PushKeysInvalidException::class.java) { client().pushSubscribe("s", "https://push.example", "p", "a", "l") }
        server.takeRequest()

        enqueue(409, """{"error":"push_unavailable","reason":"disabled"}""")
        val error = assertThrows(PushUnavailableException::class.java) { client().pushSubscribe("s", "https://push.example", "p", "a", "l") }
        assertEquals("disabled", error.reason)
        server.takeRequest()
    }

    private fun <T : FilexApiException> assertThrows(type: Class<T>, block: suspend () -> Unit): T {
        try {
            kotlinx.coroutines.runBlocking { block() }
            fail("expected ${type.simpleName}")
        } catch (error: Throwable) {
            if (type.isInstance(error)) return type.cast(error)
            throw error
        }
        error("unreachable")
    }

    private fun client(): FilexClient = FilexClient(
        FilexClient.Config(
            baseUrl = server.url("/").toString(),
            tokenProvider = { "api-token" },
            userAgent = "filex-android/test (Android test)",
            okHttp = OkHttpClient(),
        ),
    )

    private fun enqueue(code: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body))
    }
}
