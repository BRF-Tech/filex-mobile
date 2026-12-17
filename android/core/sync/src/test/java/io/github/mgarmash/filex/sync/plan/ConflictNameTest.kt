// Ported from BRF-Tech/filex v0.62.1 backend/internal/filesync/plan.go (MIT).
package io.github.mgarmash.filex.sync.plan

import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class ConflictNameTest {
    private val now: ZonedDateTime = ZonedDateTime.of(2026, 8, 7, 14, 5, 0, 0, ZoneId.of("Europe/Berlin"))

    @Test
    fun `conflictName fixtures match Go byte for byte`() {
        val cases = listOf(
            "report.xlsx" to "report (server copy 2026-08-07 14-05).xlsx",
            "dir/sub/report.xlsx" to "report (server copy 2026-08-07 14-05).xlsx",
            "README" to "README (server copy 2026-08-07 14-05)",
            ".bashrc" to " (server copy 2026-08-07 14-05).bashrc",
            "archive.tar.gz" to "archive.tar (server copy 2026-08-07 14-05).gz",
            "report (server copy 2026-08-01 09-00).xlsx" to "report (server copy 2026-08-07 14-05).xlsx",
            "report (server copy 2026-08-01 09-00) (2).xlsx" to "report (server copy 2026-08-07 14-05).xlsx",
            "x (server copy 2026-01-01 00-00) (local copy 2026-01-02 00-00).txt" to
                "x (server copy 2026-08-07 14-05).txt",
            "(server copy 2026-01-01 00-00).txt" to
                "(server copy 2026-01-01 00-00) (server copy 2026-08-07 14-05).txt",
        )

        for ((input, expected) in cases) {
            assertEquals("input: $input", expected, conflictName(input, now))
        }
    }

    @Test
    fun `conflictName does not strip a marker before a trailing newline`() {
        assertEquals(
            "x (server copy)\n (server copy 2026-08-07 14-05)",
            conflictName("x (server copy)\n", now),
        )
    }

    @Test
    fun `conflictName without a time omits the timestamp`() {
        assertEquals("report (server copy).xlsx", conflictName("report.xlsx", null))
    }
}
