package io.github.mgarmash.filex.api

import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.model.RemotePath
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class FilexClientTest {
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
    fun healthRequestsHealthzAndMapsOk() = runTest {
        server.enqueue(json("""{"status":"ok"}"""))
        val client = client()

        assertTrue(client.health())

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/healthz", request.path)
        assertStandardHeaders(request)
    }

    @Test
    fun capabilitiesMapsServerFields() = runTest {
        server.enqueue(
            json(
                """{"release":"v0.62.1","version":"0.62.1","commit":"33da","chunk_size":8388608,""" +
                    """"max_upload_size":123456,"share_max_ttl_days":7,"search_enabled":true,"unknown":{"x":1}}""",
            ),
        )

        val info = client().capabilities()

        assertEquals("v0.62.1", info.release)
        assertEquals("0.62.1", info.version)
        assertEquals(8_388_608L, info.chunkSize)
        assertEquals(123_456L, info.maxUploadSize)
        assertEquals(7, info.shareMaxTtlDays)
        assertTrue(info.searchEnabled)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/capabilities", request.path)
        assertStandardHeaders(request)
    }

    @Test
    fun capabilitiesMissingOptionalFieldsUseDefaults() = runTest {
        server.enqueue(json("""{"future_field":true}"""))

        val info = client().capabilities()

        assertEquals("", info.release)
        assertEquals("", info.version)
        assertEquals(8_388_608L, info.chunkSize)
        assertEquals(0L, info.maxUploadSize)
        assertNull(info.shareMaxTtlDays)
        assertFalse(info.searchEnabled)
    }

    @Test
    fun meMapsUserAndIgnoresUnknownFields() = runTest {
        server.enqueue(json("""{"user":{"id":42,"email":"u@example.org","username":"user","locale":"ru","extra":1},"permissions":[]}"""))

        val account = client().me()

        assertEquals(42L, account.userId)
        assertEquals("u@example.org", account.email)
        assertEquals("user", account.username)
        assertEquals("ru", account.locale)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/auth/me", request.path)
        assertStandardHeaders(request)
    }

    @Test
    fun desktopExchangePostsJsonWithoutAuthorization() = runTest {
        server.enqueue(json("""{"token":"desktop-token","email":"u@example.org"}"""))

        val token = client().exchangeDesktopCode("state-1", "code-1", "verifier-1")

        assertEquals("desktop-token", token)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/auth/desktop/exchange", request.path)
        assertStandardHeaders(request, expectAuthorization = false)
        assertEquals("""{"state":"state-1","code":"code-1","verifier":"verifier-1"}""", request.body.readUtf8())
    }

    @Test
    fun passwordLoginPostsEmailPasswordAndTotp() = runTest {
        server.enqueue(json("""{"token":"session-token"}"""))

        val token = client().passwordLogin("u@example.org", "secret", "123456")

        assertEquals("session-token", token)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/auth/login", request.path)
        assertStandardHeaders(request, expectAuthorization = false)
        assertEquals("""{"email":"u@example.org","password":"secret","totp":"123456"}""", request.body.readUtf8())
    }

    @Test
    fun passwordLoginOmitsNullTotp() = runTest {
        server.enqueue(json("""{"token":"session-token"}"""))

        client().passwordLogin("user", "secret", null)

        assertEquals("""{"email":"user","password":"secret"}""", server.takeRequest().body.readUtf8())
    }

    @Test
    fun passwordLoginHandoffIsUnsupported() = runTest {
        server.enqueue(json("""{"handoff":{"origin":"tenant","code":"abc"}}"""))

        try {
            client().passwordLogin("user", "secret", null)
            fail("expected FilexApiException")
        } catch (error: FilexApiException) {
            assertEquals("handoff_unsupported", error.code)
            assertTrue(error.message.orEmpty().contains("browser sign-in"))
        }
    }

    @Test
    fun storagesUsesIndexWithoutPath() = runTest {
        server.enqueue(json("""{"adapter":"Files","storages":["Files","Archive"],"files":[]}"""))

        assertEquals(listOf("Files", "Archive"), client().storages())

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/files/manager?action=index", request.path)
        assertStandardHeaders(request)
    }

    @Test
    fun listMapsEntriesAndReadOnly() = runTest {
        server.enqueue(
            json(
                """{"adapter":"Files","dirname":"Files://docs","read_only":true,"files":[""" +
                    """{"path":"Files://docs/report.pdf","basename":"report.pdf","type":"file","size":123,""" +
                    """"last_modified":1700000000000,"id":77,"mime_type":"application/pdf","thumb_url":"/api/files/thumb/77?sig=x","extra":true},""" +
                    """{"path":"Files://docs/sub","basename":"sub","type":"dir"}]}""",
            ),
        )

        val listing = client().list(RemotePath.parse("Files://docs"))

        assertTrue(listing.readOnly)
        assertEquals(2, listing.entries.size)
        val file = listing.entries[0]
        assertEquals("Files://docs/report.pdf", file.path.toString())
        assertEquals(EntryType.FILE, file.type)
        assertEquals(123L, file.size)
        assertEquals(1_700_000_000_000L, file.lastModified)
        assertEquals(77L, file.nodeId)
        assertEquals("application/pdf", file.mimeType)
        assertEquals("/api/files/thumb/77?sig=x", file.thumbUrl)
        val dir = listing.entries[1]
        assertEquals(EntryType.DIR, dir.type)
        assertEquals(0L, dir.size)
        assertEquals(0L, dir.lastModified)
        assertEquals(0L, dir.nodeId)
        assertNull(dir.mimeType)
        assertNull(dir.thumbUrl)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/files/manager?action=index&path=Files%3A%2F%2Fdocs", request.path)
        assertStandardHeaders(request)
    }

    @Test
    fun changesMapsChangedUnchangedAndUnsupported() = runTest {
        server.enqueue(json("""{"changed":true,"cursor":"c1"}"""))
        server.enqueue(json("""{"changed":false,"cursor":"c2"}"""))
        server.enqueue(json("""{"error":"unsupported"}""").setResponseCode(501))
        server.enqueue(json("""{"changed":true,"cursor":""}"""))
        val client = client()
        val dir = RemotePath.parse("Files://docs")

        assertEquals(ChangesResult.Changed("c1"), client.changes(dir, "since-1"))
        assertEquals(ChangesResult.Unchanged("c2"), client.changes(dir, null))
        assertEquals(ChangesResult.Unsupported, client.changes(dir, null))
        assertEquals(ChangesResult.Unsupported, client.changes(dir, null))

        val changedRequest = server.takeRequest()
        assertEquals("GET", changedRequest.method)
        assertEquals(
            "/api/files/manager?action=changes&path=Files%3A%2F%2Fdocs&since=since-1",
            changedRequest.path,
        )
        assertStandardHeaders(changedRequest)
        val unchangedRequest = server.takeRequest()
        assertEquals("GET", unchangedRequest.method)
        assertEquals("/api/files/manager?action=changes&path=Files%3A%2F%2Fdocs", unchangedRequest.path)
        assertStandardHeaders(unchangedRequest)
        server.takeRequest()
        server.takeRequest()
    }

    @Test
    fun mkdirPostsParentAndName() = runTest {
        server.enqueue(json("""{"files":[]}"""))

        client().mkdir(RemotePath.parse("Files://docs/new folder"))

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/files/manager?action=newfolder", request.path)
        assertStandardHeaders(request)
        assertEquals("""{"path":"Files://docs","name":"new folder"}""", request.body.readUtf8())
    }

    @Test
    fun deletePostsParentAndItem() = runTest {
        server.enqueue(json("""{"ok":true}"""))

        client().delete(RemotePath.parse("Files://docs/old.txt"))

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/files/manager?action=delete", request.path)
        assertStandardHeaders(request)
        assertEquals("""{"path":"Files://docs","items":[{"path":"Files://docs/old.txt"}]}""", request.body.readUtf8())
    }

    @Test
    fun errorStatusesMapToTypedExceptions() = runTest {
        server.enqueue(json("""{"error":"unauthorized"}""").setResponseCode(401))
        server.enqueue(json("""{"error":"not found"}""").setResponseCode(404))
        server.enqueue(json("""{"code":"PRECONDITION_FAILED","error":"changed"}""").setResponseCode(412))
        val client = client()

        assertThrows<UnauthorizedException> { client.me() }
        assertThrows<NotFoundException> { client.me() }
        assertThrows<PreconditionFailedException> { client.me() }
    }

    @Test
    fun serverErrorMessagePrefersMessageField() = runTest {
        server.enqueue(json("""{"error":"x","message":"y"}""").setResponseCode(500))

        try {
            client().me()
            fail("expected FilexApiException")
        } catch (error: FilexApiException) {
            assertEquals(500, error.status)
            assertEquals("x", error.code)
            assertEquals("y", error.message)
        }
    }

    @Test
    fun totpAndCaptchaBodiesMapToTypedExceptions() = runTest {
        server.enqueue(json("""{"error":"unauthorized","totp_required":true}""").setResponseCode(401))
        server.enqueue(json("""{"error":"captcha","captcha":{"kind":"turnstile"}}""").setResponseCode(403))
        val client = client()

        assertThrows<TotpRequiredException> { client.passwordLogin("u", "p", null) }
        assertThrows<CaptchaRequiredException> { client.passwordLogin("u", "p", null) }
    }

    @Test
    fun baseUrlNormalizationAddsSchemeAndDropsTrailingSlash() {
        assertEquals("https://f.mgr.sh", FilexClient.normalizeBaseUrl("f.mgr.sh"))
        assertEquals("https://h/filex", FilexClient.normalizeBaseUrl("https://h/filex/"))
        assertEquals("https://h", FilexClient.normalizeBaseUrl("https://h/"))
    }

    @Test
    fun baseUrlPathPrefixIsKeptForApiCalls() = runTest {
        server.enqueue(json("""{"status":"ok"}"""))
        val client = client(baseUrl = server.url("/filex/").toString())

        client.health()

        assertEquals("/filex/healthz", server.takeRequest().path)
    }

    @Test
    fun debugLoggingRedactsHeadersAndSensitiveJsonFields() = runTest {
        val lines = mutableListOf<String>()
        server.enqueue(json("""{"token":"response-token"}"""))
        server.enqueue(json("""{"status":"ok"}"""))
        val client = client(debugLogging = true, logger = lines::add)

        client.passwordLogin("user", "secret-password", "123456")
        client.health()

        val all = lines.joinToString("\n")
        assertFalse(all.contains("secret-password"))
        assertFalse(all.contains("response-token"))
        assertFalse(all.contains("api-token"))
        assertFalse(all.contains("123456"))
        assertTrue(all.contains("Authorization: ██"))
        assertTrue(all.contains(""""password":"██""""))
        assertTrue(all.contains(""""token":"██""""))
    }



    @Test
    fun stagedAbortDeletesTheSession() = runTest {
        server.enqueue(json("""{"ok":true}"""))

        client().stagedAbort("upload-1")

        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/api/files/upload/upload-1", request.path)
    }

    @Test
    fun operationStatusMapsTheWholeAnswer() = runTest {
        server.enqueue(json("""{"id":7,"kind":"upload","status":"running","total":10,"done":4,"failed":0,"error":"warning"}"""))

        val op = client().op(7)

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/files/ops/7", request.path)
        assertEquals(7L, op.id)
        assertEquals("upload", op.kind)
        assertEquals("running", op.status)
        assertEquals(10L, op.total)
        assertEquals(4L, op.done)
        assertEquals(0L, op.failed)
        assertEquals("warning", op.error)
    }

    @Test
    fun debugLoggingOmitsDownloadFileContent() = runTest {
        val lines = mutableListOf<String>()
        val secret = "secret-file-content"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/plain")
                .setBody(secret),
        )
        val client = client(debugLogging = true, logger = lines::add)

        client.download(RemotePath.parse("Files://docs/secret.txt"), secret.length.toLong(), 0) { input ->
            assertEquals(secret, input.readBytes().toString(Charsets.UTF_8))
        }

        val all = lines.joinToString("\n")
        assertFalse(all.contains(secret))
        assertTrue(all.contains("(body omitted)"))
        assertTrue(all.contains("--> GET"))
        assertTrue(all.contains("<-- 200"))
    }

    @Test
    fun debugLoggingRedactsWsTicketAndPushSecrets() {
        val lines = mutableListOf<String>()
        server.enqueue(json("""{"ticket":"ws-secret","endpoint":"https://push.example/subscription-secret","keys":{"p256dh":"push-key","auth":"push-auth"},"secret":"push-secret","share":{"password_pin":"share-pin"}}"""))
        val http = OkHttpClient.Builder()
            .addInterceptor(RedactingLoggingInterceptor(lines::add))
            .build()

        http.newCall(
            Request.Builder()
                .url(server.url("/api/files/ws-ticket?ticket=query-secret"))
                .build(),
        ).execute().use { it.body.string() }

        val all = lines.joinToString("\n")
        assertFalse(all.contains("ws-secret"))
        assertFalse(all.contains("query-secret"))
        assertFalse(all.contains("subscription-secret"))
        assertFalse(all.contains("push-key"))
        assertFalse(all.contains("push-auth"))
        assertFalse(all.contains("push-secret"))
        assertFalse(all.contains("share-pin"))
        assertTrue(all.contains(""""ticket":"██""""))
        assertTrue(all.contains(""""endpoint":"██""""))
        assertTrue(all.contains(""""password_pin":"██""""))
        assertTrue(all.contains("ticket=██"))
    }

    private fun assertStandardHeaders(request: RecordedRequest, expectAuthorization: Boolean = true) {
        if (expectAuthorization) {
            assertEquals("Bearer api-token", request.getHeader("Authorization"))
        } else {
            assertNull(request.getHeader("Authorization"))
        }
        assertEquals(USER_AGENT, request.getHeader("User-Agent"))
    }

    private fun client(
        baseUrl: String = server.url("/").toString(),
        debugLogging: Boolean = false,
        logger: (String) -> Unit = {},
    ): FilexClient = FilexClient(
        FilexClient.Config(
            baseUrl = baseUrl,
            tokenProvider = { "api-token" },
            userAgent = USER_AGENT,
            okHttp = OkHttpClient(),
            debugLogging = debugLogging,
            logger = logger,
        ),
    )

    private fun json(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private inline fun <reified T : Throwable> assertThrows(block: () -> Unit) {
        try {
            block()
            fail("expected ${T::class.simpleName}")
        } catch (error: Throwable) {
            if (error !is T) throw error
        }
    }

    private companion object {
        const val USER_AGENT = "filex-android/0.0.0-dev (Android 15)"
    }
}
