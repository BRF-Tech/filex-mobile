package io.github.mgarmash.filex.api.auth

import io.github.mgarmash.filex.api.FilexClient
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** One browser sign-in attempt for the filex desktop PKCE hand-off. */
data class PkceAttempt(val state: String, val verifier: String) {
    val challenge: String
        get() = base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    fun loginUrl(baseUrl: String): String {
        val normalized = FilexClient.normalizeBaseUrl(baseUrl)
        return "$normalized/admin/login?desktop_state=$state&desktop_challenge=$challenge"
    }

    companion object {
        fun generate(random: SecureRandom = SecureRandom()): PkceAttempt {
            val stateBytes = ByteArray(24)
            val verifierBytes = ByteArray(32)
            random.nextBytes(stateBytes)
            random.nextBytes(verifierBytes)
            return PkceAttempt(
                state = base64Url(stateBytes),
                verifier = base64Url(verifierBytes),
            )
        }

        private fun base64Url(bytes: ByteArray): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
