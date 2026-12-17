package io.github.mgarmash.filex.data.repo

import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.ShareCacheRow
import io.github.mgarmash.filex.data.db.ShareCacheState
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.data.db.testAccountRow
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ShareRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var database: FilexDatabase
    private lateinit var repository: ShareRepository
    private var now = Instant.parse("2026-12-08T00:00:00Z").toEpochMilli()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        database = newTestDatabase(RuntimeEnvironment.getApplication())
        repository = ShareRepository(
            shareDaoProvider = { database.shareDao() },
            apiProvider = { client() },
            nowMillis = { now },
        )
    }

    @After
    fun tearDown() {
        database.close()
        server.shutdown()
    }

    @Test
    fun createMapsPinAndClampedExpiry() = runTest {
        enqueue(200, """{"share":{"id":12,"token":"tok","url":"http://test/s/tok","kind":"download","has_pin":true,"password_pin":"12345678","expires_at":"2026-12-15T00:00:00Z","max_downloads":7},"expiry_clamped":true}""")

        val result = repository.create(
            LEGACY_ACCOUNT_ID,
            RemotePath.parse("Files://docs/report.pdf"),
            ShareLinkOptions(
                pin = true,
                expiresAt = Instant.parse("2026-12-31T00:00:00Z"),
                maxDownloads = 7,
            ),
        )

        val create = server.takeRequest()
        assertEquals("POST", create.method)
        assertEquals("/api/files/share", create.path)
        assertEquals(
            """{"path":"Files://docs/report.pdf","password":true,"expires_at":"2026-12-31T00:00:00Z","max_downloads":7}""",
            create.body.readUtf8(),
        )
        val success = result as ShareCreateResult.Success
        assertEquals(12L, success.share.id)
        assertTrue(success.share.hasPin)
        assertEquals("12345678", success.share.passwordPin)
        assertEquals(Instant.parse("2026-12-15T00:00:00Z"), success.share.expiresAt)
        assertEquals(7, success.share.maxDownloads)
        assertTrue(success.share.expiryClamped)
    }

    @Test
    fun createForbiddenIsTyped() = runTest {
        enqueue(403, """{"error":"forbidden"}""")

        val result = repository.create(LEGACY_ACCOUNT_ID, RemotePath.parse("Files://a.txt"), ShareLinkOptions())

        assertEquals(ShareCreateResult.Failure(ShareError.FORBIDDEN), result)
    }

    @Test
    fun refreshMineReadsPagesOfFiftyIntoTheCache() = runTest {
        enqueue(200, sharePage(start = 1, count = 50, total = 51))
        enqueue(200, sharePage(start = 51, count = 1, total = 51))

        val result = repository.refreshMine(LEGACY_ACCOUNT_ID)

        assertEquals(ShareOperationResult.Success, result)
        assertEquals("/api/shares?limit=50&offset=0", server.takeRequest().path)
        assertEquals("/api/shares?limit=50&offset=50", server.takeRequest().path)
        val shares = repository.observeMine(LEGACY_ACCOUNT_ID).first { it.size == 51 }
        assertEquals(51, shares.size)
        assertEquals("Files://docs/file-1.txt", shares.first { it.id == 1L }.remotePath)
        assertEquals(ShareCacheState.ACTIVE, shares.first { it.id == 1L }.state)
        assertEquals(ShareCacheState.EXPIRED, shares.first { it.id == 2L }.state)
        assertEquals(2, shares.first { it.id == 3L }.maxDownloads)
    }

    @Test
    fun revokeDeletesTheRowFromTheCache() = runTest {
        database.shareDao().upsertAll(
            listOf(
                ShareCacheRow(
                    accountId = LEGACY_ACCOUNT_ID,
                    id = 9L,
                    token = "tok",
                    url = "http://test/s/tok",
                    remotePath = "Files://a.txt",
                    hasPin = false,
                    expiresAt = null,
                    maxDownloads = null,
                    downloadCount = 0,
                    state = ShareCacheState.ACTIVE,
                    createdAt = 1L,
                ),
            ),
        )
        enqueue(200, """{"ok":true}""")

        val result = repository.revoke(LEGACY_ACCOUNT_ID, 9L)

        assertEquals(ShareOperationResult.Success, result)
        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/api/files/share/9", request.path)
        assertNull(database.shareDao().get(LEGACY_ACCOUNT_ID, 9L))
    }

    @Test
    fun revokingAShareIdInOneAccountKeepsTheSameServerLocalIdInAnotherAccount() = runTest {
        val otherAccount = io.github.mgarmash.filex.model.AccountId("00000000-0000-4000-8000-000000000002")
        database.accountDao().upsert(testAccountRow(otherAccount, server.url("/").toString()))
        for (accountId in listOf(LEGACY_ACCOUNT_ID, otherAccount)) {
            database.shareDao().upsertAll(
                listOf(
                    ShareCacheRow(
                        accountId = accountId,
                        id = 9L,
                        token = "tok-${accountId.value}",
                        url = "http://test/s/tok",
                        remotePath = "Files://same.txt",
                        hasPin = false,
                        expiresAt = null,
                        maxDownloads = null,
                        downloadCount = 0,
                        state = ShareCacheState.ACTIVE,
                        createdAt = 1L,
                    ),
                ),
            )
        }
        enqueue(200, """{"ok":true}""")

        assertEquals(ShareOperationResult.Success, repository.revoke(LEGACY_ACCOUNT_ID, 9L))

        assertNull(database.shareDao().get(LEGACY_ACCOUNT_ID, 9L))
        assertNotNull(database.shareDao().get(otherAccount, 9L))
    }

    private fun client(): FilexClient = FilexClient(
        FilexClient.Config(
            baseUrl = server.url("/").toString(),
            tokenProvider = { "test-token" },
            userAgent = "filex-android-test",
            okHttp = OkHttpClient(),
        ),
    )

    private fun enqueue(code: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body))
    }

    private fun sharePage(start: Int, count: Int, total: Int): String {
        val items = (start until start + count).joinToString(",") { id ->
            val state = when (id) {
                2 -> "expired"
                else -> "active"
            }
            val expires = if (id == 2) """"2026-12-01T00:00:00Z"""" else "null"
            val maxDownloads = if (id == 3) "2" else "null"
            """{"share":{"id":$id,"token":"tok$id","has_pin":${id == 1},""" +
                """"expires_at":$expires,"max_downloads":$maxDownloads,"download_count":${id % 3},""" +
                """"state":"$state","kind":"download","created_at":"2026-12-01T01:02:03Z"},""" +
                """"node_path":"/docs/file-$id.txt","storage_name":"Files","url":"http://test/s/tok$id"}"""
        }
        return """{"items":[$items],"total":$total}"""
    }
}
