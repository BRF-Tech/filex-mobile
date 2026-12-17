package io.github.mgarmash.filex.data.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactorTest {
    @Test
    fun secretsInRealisticCorpusAreRedacted() {
        val hexToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val corpus = """
            Authorization: Bearer fx-live-token-123456789
            bearer abcdef123456789
            Bearer x
            https://files.example/s/sharetoken?pin=482916&code=desktop-code-1&token=abc123
            https://files.example/api/public/s/publicsharetoken
            https://user%40example.com:password123@files.example/
            login verifier=pkce-verifier-value password=hunter2 session=session-cookie sessionid=cookie-session
            Cookie: sessionid=cookie-header-secret; other=1
            account max@example.com password_pin=12345678 totp=654321 ticket=login-ticket endpoint=https://push.example/subscription-secret
            {"token":"json-token","code":"json-code","password":"json-password","password_pin":"json-pin","p256dh":"push-key","endpoint":"https://push.example/json-endpoint-secret"}
            $hexToken
            content://com.android.providers.downloads.documents/document/123
        """.trimIndent()

        val redacted = Redactor.redact(corpus)

        listOf(
            "fx-live-token-123456789",
            "abcdef123456789",
            "Bearer x",
            "sharetoken",
            "publicsharetoken",
            "password123",
            "user%40example.com",
            "max@example.com",
            "json-pin",
            "push-key",
            "login-ticket",
            "subscription-secret",
            "json-endpoint-secret",
            "654321",
            "12345678",
            "482916",
            "desktop-code-1",
            "abc123",
            "pkce-verifier-value",
            "hunter2",
            "session-cookie",
            "cookie-session",
            "cookie-header-secret",
            "json-token",
            "json-code",
            "json-password",
            hexToken,
            "com.android.providers.downloads.documents",
        ).forEach { secret ->
            assertFalse("still contains $secret", redacted.contains(secret))
        }
        assertTrue(Redactor.redact("Bearer abcdef123456789").contains("Bearer ██"))
        assertTrue(Redactor.redact("Bearer x").contains("Bearer ██"))
        assertTrue(redacted.contains("pin=██"))
        assertTrue(redacted.contains("/s/██"))
        assertTrue(redacted.contains("m***@example.com"))
        assertTrue(redacted.contains("content://██"))
    }

    @Test
    fun ordinaryTextIsKept() {
        val text = "sync finished: 12 uploaded, 4 downloaded"
        org.junit.Assert.assertEquals(text, Redactor.redact(text))
    }
}
