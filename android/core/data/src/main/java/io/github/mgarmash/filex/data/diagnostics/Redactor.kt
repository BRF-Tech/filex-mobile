package io.github.mgarmash.filex.data.diagnostics

/** Redacts credentials and local content references before diagnostics text is written anywhere. */
object Redactor {
    private const val REDACTED = "██"

    private val bearerToken = Regex(
        """(?i)\b(bearer\s+)[A-Za-z0-9._~+/=-]+""",
    )
    private val sixtyFourHexToken = Regex(
        """(?<![0-9a-fA-F])[0-9a-fA-F]{64}(?![0-9a-fA-F])""",
    )
    private val sensitiveAssignment = Regex(
        """(?i)\b((?:password_pin|pin|code|token|verifier|password|session(?:_?id)?|totp|ticket|endpoint)\s*=)[^\s&]+""",
    )
    private val sensitiveJsonField = Regex(
        """(?i)("(?:password_pin|pin|code|token|verifier|password|session(?:_?id)?|totp|ticket|endpoint|authorization|secret|auth|p256dh)"\s*:\s*")(?:\\.|[^"\\])*(")""",
    )
    private val publicShareToken = Regex(
        """(?i)(/(?:api/public/)?s/)[A-Za-z0-9._~%-]+""",
    )
    private val urlUserInfo = Regex(
        """(?i)\b([a-z][a-z0-9+.-]*://)[^\s/@]+@""",
    )
    private val emailAddress = Regex(
        """\b([A-Za-z0-9._%+-])[A-Za-z0-9._%+-]*(@[A-Za-z0-9.-]+\.[A-Za-z]{2,})\b""",
    )
    private val authorizationHeader = Regex(
        """(?i)\b(authorization\s*:\s*)[^\r\n]+""",
    )
    private val cookieHeader = Regex(
        """(?i)\b((?:cookie|set-cookie)\s*:\s*)[^\r\n]+""",
    )
    private val contentUri = Regex(
        """content://[^\s"')]+""",
    )

    fun redact(text: String): String {
        var out = text
        out = bearerToken.replace(out) { match -> match.groupValues[1] + REDACTED }
        out = sixtyFourHexToken.replace(out, REDACTED)
        out = sensitiveAssignment.replace(out) { match -> match.groupValues[1] + REDACTED }
        out = sensitiveJsonField.replace(out) { match ->
            match.groupValues[1] + REDACTED + match.groupValues[2]
        }
        out = authorizationHeader.replace(out) { match -> match.groupValues[1] + REDACTED }
        out = cookieHeader.replace(out) { match -> match.groupValues[1] + REDACTED }
        out = publicShareToken.replace(out) { match -> match.groupValues[1] + REDACTED }
        out = urlUserInfo.replace(out) { match -> match.groupValues[1] + REDACTED + "@" }
        out = emailAddress.replace(out) { match -> match.groupValues[1] + "***" + match.groupValues[2] }
        out = contentUri.replace(out, "content://$REDACTED")
        return out
    }
}
