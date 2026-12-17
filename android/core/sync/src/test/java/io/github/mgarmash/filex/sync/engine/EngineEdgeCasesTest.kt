package io.github.mgarmash.filex.sync.engine

import io.github.mgarmash.filex.sync.RunStatus
import io.github.mgarmash.filex.sync.SyncIssueKind
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EngineEdgeCasesTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `mixed file folder conflict touches nothing and is reported`() = runTest(StandardTestDispatcher()) {
        val h = EngineHarness(temporary.newFolder("mixed"))
        File(h.localRoot, "thing").mkdirs()
        h.writeRemote("thing", "remote file")

        val result = h.run()

        assertEquals(RunStatus.ERROR, result.status)
        assertEquals(1, result.failed)
        assertEquals(SyncIssueKind.MIXED, result.issues.single { it.rel == "thing" }.kind)
        assertTrue(File(h.localRoot, "thing").isDirectory)
        assertEquals("remote file", h.readRemote("thing"))
    }

    @Test
    fun `a server name too long for the device is skipped and reported`() = runTest(StandardTestDispatcher()) {
        val h = EngineHarness(temporary.newFolder("long-name"))
        val longName = "a".repeat(256) + ".txt"
        h.writeRemote(longName, "too long")

        val result = h.run()

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(0, result.downloaded)
        assertEquals(0, result.uploaded)
        assertEquals(SyncIssueKind.NAME_TOO_LONG, result.issues.single().kind)
        assertFalse(h.localExists(longName))
    }

    @Test
    fun `clearing a hold uploads the held files on the next run`() = runTest(StandardTestDispatcher()) {
        val h = EngineHarness(temporary.newFolder("hold-confirm"))
        repeat(101) { index -> h.writeLocal("held-%03d.txt".format(index), "held $index") }
        h.writeRemote("server.txt", "server")
        val first = h.run()
        assertEquals(RunStatus.HOLDING, first.status)

        h.store.savePinState(1, h.store.pinState(1).copy(holding = false, heldCount = 0))
        val second = h.run()

        assertEquals(RunStatus.SUCCESS, second.status)
        assertEquals(101, second.uploaded)
        assertTrue(h.remoteExists("held-000.txt"))
    }

    @Test
    fun `fitName keeps the conflict marker and extension within 255 bytes`() {
        val stem = "x".repeat(250)
        val marker = " (server copy 2026-08-07 14-05)"
        val fitted = fitName(stem, "$marker.bin")

        assertTrue(fitted.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(fitted.endsWith("$marker.bin"))
    }

    @Test
    fun `freeSideName uses numbered suffixes before the extension`() {
        val dir = temporary.newFolder("side-names")
        val marker = "report (server copy 2026-08-07 14-05).txt"
        File(dir, marker).writeText("taken")

        val free = freeSideName(dir, "", marker, emptyMap())

        assertEquals("report (server copy 2026-08-07 14-05) (2).txt", free)
    }
}
