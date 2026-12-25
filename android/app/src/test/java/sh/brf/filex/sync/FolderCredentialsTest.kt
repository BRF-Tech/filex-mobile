package sh.brf.filex.sync

import io.github.mgarmash.filex.model.RemotePath
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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

/** The folder key's life on the server: minted held to its folder, revoked with itself or by id. */
class FolderCredentialsTest {
    private lateinit var server: MockWebServer
    private lateinit var credentials: FolderCredentials
    private val folder = RemotePath.parse("Files://Team/Reports 2026")

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
        val http = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
        credentials = FolderCredentials(http, "filex-android/test")
    }

    @After
    fun stop() {
        runCatching { server.shutdown() }
    }

    private fun base(path: String = "") = server.url(path).toString().trimEnd('/')

    @Test
    fun mintAsksForAKeyHeldToTheFolder() {
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"token":"fx_folder","row":{"id":42,"label":"x"}}"""))
        val minted = credentials.mint(base("/team"), "account-key", folder, "filex Android sync - Pixel - Files://Team/Reports 2026")
        assertEquals(FolderCredentials.Minted("fx_folder", 42), minted)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/team/api/tokens", request.path)
        assertEquals("Bearer account-key", request.getHeader("Authorization"))
        assertEquals("filex-android/test", request.getHeader("User-Agent"))
        val body = Json.parseToJsonElement(request.body.readUtf8()) as JsonObject
        assertEquals("read,write,delete,root:Files://Team/Reports 2026", body["scopes"]!!.jsonPrimitive.content)
        assertTrue(body["label"]!!.jsonPrimitive.content.startsWith("filex Android sync - "))
        assertEquals("true", body["for_device"]!!.jsonPrimitive.content)
    }

    @Test
    fun mintRefusalsKeepTheirReason() {
        for ((code, reason) in listOf(401 to "refused", 403 to "forbidden", 400 to "failed", 429 to "busy", 500 to "busy", 503 to "busy")) {
            server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":"no"}"""))
            try {
                credentials.mint(base(), "account-key", folder, "label")
                fail("HTTP $code minted a key")
            } catch (error: FolderSyncException) {
                assertEquals(reason, error.code)
            }
        }
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"row":{"id":1}}"""))
        try {
            credentials.mint(base(), "account-key", folder, "label")
            fail("an answer without a token minted a key")
        } catch (error: FolderSyncException) {
            assertEquals("failed", error.code)
        }
    }

    @Test
    fun anUnreachableServerSaysSo() {
        val gone = base()
        runCatching { server.shutdown() }
        try {
            credentials.mint(gone, "account-key", folder, "label")
            fail("minted without a server")
        } catch (error: FolderSyncException) {
            assertEquals("unreachable", error.code)
        }
        assertEquals(Revocation.FAILED, credentials.revoke(gone, "fx_folder", 42, "account-key"))
    }

    @Test
    fun theFolderKeyRevokesItselfFirst() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"id":42}"""))
        assertEquals(Revocation.REVOKED, credentials.revoke(base(), "fx_folder", 42, "account-key"))
        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/api/auth/token", request.path)
        assertEquals("Bearer fx_folder", request.getHeader("Authorization"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun anOlderServerRevokesByIdWithTheAccountKey() {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        assertEquals(Revocation.REVOKED, credentials.revoke(base(), "fx_folder", 42, "account-key"))
        server.takeRequest()
        val byId = server.takeRequest()
        assertEquals("DELETE", byId.method)
        assertEquals("/api/tokens/42", byId.path)
        assertEquals("Bearer account-key", byId.getHeader("Authorization"))
    }

    @Test
    fun withoutAWayToRevokeItIsUnsupported() {
        server.enqueue(MockResponse().setResponseCode(405))
        assertEquals(Revocation.UNSUPPORTED, credentials.revoke(base(), "fx_folder", 42, null))
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(Revocation.UNSUPPORTED, credentials.revoke(base(), "fx_folder", null, "account-key"))
    }

    @Test
    fun aKeyAlreadyGoneCountsAsRevoked() {
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(Revocation.REVOKED, credentials.revoke(base(), "fx_folder", null, null))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(Revocation.REVOKED, credentials.revoke(base(), "fx_folder", 42, "account-key"))
    }

    /** Only the server's own 401 says that a key is over: a new one is made for that and nothing else. */
    @Test
    fun onlyTheServersNoIsARefusedKey() {
        for ((code, over) in listOf(200 to false, 401 to true, 403 to false, 404 to false, 429 to false, 503 to false)) {
            server.enqueue(MockResponse().setResponseCode(code))
            assertEquals("HTTP $code", over, credentials.isRefused(base("/team"), "fx_folder"))
            val request = server.takeRequest()
            assertEquals("/team/api/auth/me", request.path)
            assertEquals("Bearer fx_folder", request.getHeader("Authorization"))
        }
        val address = base()
        server.shutdown()
        assertEquals("no answer", false, credentials.isRefused(address, "fx_folder"))
    }

    @Test
    fun parsingAndNaming() {
        assertEquals(FolderCredentials.Minted("t", null), FolderCredentials.parseMinted("""{"token":"t"}"""))
        assertNull(FolderCredentials.parseMinted("""{"token":""}"""))
        assertNull(FolderCredentials.parseMinted("not json"))
        assertEquals("https://h/team/api/tokens", FolderCredentials.endpoint("https://h/team/", "api/tokens"))
        assertEquals("read,write,delete,root:Files://", FolderCredentials.scopes(RemotePath.parse("Files://")))
        val long = RemotePath.parse("Files://" + "a/".repeat(100) + "end")
        val label = FolderCredentials.label("Pixel 8", long)
        assertTrue(label.startsWith("filex Android sync - Pixel 8 - …"))
        assertTrue(label.endsWith("/end"))
    }
}
