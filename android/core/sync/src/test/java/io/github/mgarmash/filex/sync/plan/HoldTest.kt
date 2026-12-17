// Ported from BRF-Tech/filex v0.62.1 backend/internal/filesync/hold.go (MIT).
package io.github.mgarmash.filex.sync.plan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HoldTest {
    @Test
    fun `101 local-only uploads with a remote file on first run hold`() {
        val result = Hold.shouldHold(
            actions = uploads(Hold.MASS_UPLOAD_THRESHOLD + 1),
            remote = snap(file("server.txt", 10, 2000)),
            firstRun = true,
            holding = false,
            filePin = false,
        )

        assertEquals(true to true, result)
    }

    @Test
    fun `100 local-only uploads do not hold`() {
        val result = Hold.shouldHold(
            actions = uploads(Hold.MASS_UPLOAD_THRESHOLD),
            remote = snap(file("server.txt", 10, 2000)),
            firstRun = true,
            holding = false,
            filePin = false,
        )

        assertEquals(false to false, result)
    }

    @Test
    fun `101 uploads into a remote with directories but no files do not hold`() {
        val result = Hold.shouldHold(
            actions = uploads(Hold.MASS_UPLOAD_THRESHOLD + 1),
            remote = snap(dir("empty"), dir("empty/nested")),
            firstRun = true,
            holding = false,
            filePin = false,
        )

        assertEquals(false to false, result)
    }

    @Test
    fun `101 uploads do not hold after the first run`() {
        val result = Hold.shouldHold(
            actions = uploads(Hold.MASS_UPLOAD_THRESHOLD + 1),
            remote = snap(file("server.txt", 10, 2000)),
            firstRun = false,
            holding = false,
            filePin = false,
        )

        assertEquals(false to false, result)
    }

    @Test
    fun `an existing hold holds regardless of the new plan`() {
        val result = Hold.shouldHold(
            actions = emptyList(),
            remote = emptyMap(),
            firstRun = false,
            holding = true,
            filePin = false,
        )

        assertEquals(true to false, result)
    }

    @Test
    fun `a file pin never triggers a hold`() {
        val result = Hold.shouldHold(
            actions = uploads(Hold.MASS_UPLOAD_THRESHOLD + 1),
            remote = snap(file("server.txt", 10, 2000)),
            firstRun = true,
            holding = false,
            filePin = true,
        )

        assertEquals(false to false, result)
    }

    @Test
    fun `holdLocalOnly removes unknown uploads and remote mkdirs and marks unknown conflicts`() {
        val uploadUnknown = action(ActionKind.UPLOAD, "new.txt", localSig = "10:1000")
        val mkdirUnknown = action(ActionKind.MKDIR_REMOTE, "new-dir", localSig = "dir")
        val uploadKnown = action(ActionKind.UPLOAD, "known.txt", localSig = "20:3000")
        val conflictUnknown = action(ActionKind.CONFLICT, "conflict.txt", localSig = "30:4000", remoteSig = "31:5000")
        val conflictKnown = action(ActionKind.CONFLICT, "known-conflict.txt", localSig = "40:6000", remoteSig = "41:7000")
        val download = action(ActionKind.DOWNLOAD, "download.txt", remoteSig = "50:8000")
        val base = mapOf(
            "known.txt" to entry("10:1000", "10:2000"),
            "known-conflict.txt" to entry("40:1000", "41:2000"),
        )

        val result = Hold.holdLocalOnly(
            listOf(uploadUnknown, mkdirUnknown, uploadKnown, conflictUnknown, conflictKnown, download),
            base,
        )

        assertEquals(
            mapOf("new.txt" to "10:1000", "new-dir" to "dir"),
            result.held,
        )
        assertEquals(
            listOf("known.txt", "conflict.txt", "known-conflict.txt", "download.txt"),
            result.kept.map { it.rel },
        )
        assertTrue(result.kept.first { it.rel == "conflict.txt" }.hold)
        assertFalse(result.kept.first { it.rel == "known-conflict.txt" }.hold)
        assertEquals(uploadKnown, result.kept.first { it.rel == "known.txt" })
        assertEquals(download, result.kept.first { it.rel == "download.txt" })
    }

    private fun uploads(count: Int): List<Action> =
        (0 until count).map { index ->
            action(ActionKind.UPLOAD, "local-$index.txt", localSig = "1:1000")
        }

    private fun action(
        kind: ActionKind,
        rel: String,
        localSig: String = "",
        remoteSig: String = "",
    ): Action = Action(
        kind = kind,
        rel = rel,
        reason = "test",
        localSig = localSig,
        remoteSig = remoteSig,
    )
}
