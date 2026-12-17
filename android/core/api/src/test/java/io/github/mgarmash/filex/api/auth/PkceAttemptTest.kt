package io.github.mgarmash.filex.api.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PkceAttemptTest {
    @Test
    fun rfc7636AppendixBVerifierProducesExpectedChallenge() {
        val attempt = PkceAttempt(
            state = "state",
            verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk",
        )

        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", attempt.challenge)
    }

    @Test
    fun generatedStateAndVerifierHaveRequiredShape() {
        val first = PkceAttempt.generate()
        val second = PkceAttempt.generate()

        assertEquals(32, first.state.length)
        assertEquals(43, first.verifier.length)
        assertTrue(first.state.matches(Regex("[A-Za-z0-9_-]+")))
        assertTrue(first.verifier.matches(Regex("[A-Za-z0-9_-]+")))
        assertNotEquals(first.state, second.state)
        assertNotEquals(first.verifier, second.verifier)
    }

    @Test
    fun loginUrlUsesNormalizedServerAndDesktopParameters() {
        val attempt = PkceAttempt("state-1", "verifier-1")

        assertEquals(
            "https://server.example/filex/admin/login?desktop_state=state-1&desktop_challenge=${attempt.challenge}",
            attempt.loginUrl("https://server.example/filex/"),
        )
    }
}
