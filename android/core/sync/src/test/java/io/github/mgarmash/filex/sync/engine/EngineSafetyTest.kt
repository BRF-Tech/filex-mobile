// Ported from BRF-Tech/filex v0.62.1 backend/internal/filesync/engine_safety_test.go (MIT).
package io.github.mgarmash.filex.sync.engine

import io.github.mgarmash.filex.sync.RunStatus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EngineSafetyTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun harness(name: String): EngineHarness = EngineHarness(temporary.newFolder(name))

    @Test
    fun `a body that is not the listed file is never installed`() = runTest(StandardTestDispatcher()) {
        val h = harness("wrong-body")
        val real = "8BPS".repeat(250)
        val preparing = """{"name":"poster v02.psd","percent":0,"ready":false,"size":151983227,"state":"preparing"}"""
        h.writeRemote("poster.psd", real)
        h.overrideServedBody("poster.psd", preparing.toByteArray())

        val first = h.run()

        assertFalse(h.localExists("poster.psd"))
        assertEquals(1, first.failed)
        assertTrue(h.partials().isEmpty())
        assertEquals(0, h.run().uploaded)
        assertEquals(real, h.readRemote("poster.psd"))

        h.overrideServedBody("poster.psd", null)
        h.run()
        assertEquals(real, h.readLocal("poster.psd"))
    }

    @Test
    fun `a conflict whose server copy is wrong uploads nothing`() = runTest(StandardTestDispatcher()) {
        val h = harness("wrong-conflict-body")
        h.writeLocal("report.txt", "v1")
        h.run()
        h.writeLocal("report.txt", "my edit")
        h.writeRemote("report.txt", "their edit")
        h.overrideServedBody("report.txt", """{"state":"preparing"}""".toByteArray())

        val result = h.run()

        assertEquals("their edit", h.readRemote("report.txt"))
        assertEquals(0, result.uploaded)
        assertEquals("my edit", h.readLocal("report.txt"))
    }

    @Test
    fun `identical twins are adopted not conflicted`() = runTest(StandardTestDispatcher()) {
        val h = harness("identical-twins")
        h.writeLocal("budget.xlsx", "the same bytes")
        h.writeRemote("budget.xlsx", "the same bytes")

        val result = h.run()

        assertEquals(0, result.conflicts)
        assertEquals(1, result.identical)
        assertEquals(0, result.uploaded)
        assertTrue(h.localNamesContaining("copy").isEmpty())
        assertEquals(0, h.run().planned)
    }

    @Test
    fun `both sides changed to the same bytes is not a conflict`() = runTest(StandardTestDispatcher()) {
        val h = harness("same-edit")
        h.writeLocal("a.txt", "v1")
        h.run()
        h.writeLocal("a.txt", "v2")
        h.writeRemote("a.txt", "v2")

        val result = h.run()

        assertEquals(0, result.conflicts)
        assertEquals(1, result.identical)
        assertEquals(0, result.uploaded)
        assertEquals(0, h.run().planned)
    }

    @Test
    fun `a conflict on a conflict copy is not nested`() = runTest(StandardTestDispatcher()) {
        val h = harness("nested-copy")
        val name = "sheet (server copy 2026-08-01 09-00).xlsx"
        h.writeLocal(name, "v1")
        h.run()
        h.writeLocal(name, "mine")
        h.writeRemote(name, "theirs")

        val result = h.run()

        assertEquals(1, result.conflicts)
        for (copy in h.localNamesContaining("(server copy")) {
            assertTrue("nested conflict copy name: $copy", copy.split("(server copy").size <= 2)
        }
        assertEquals(2, h.localNamesContaining("sheet (server copy").size)
    }

    @Test
    fun `two conflicts in one minute keep both server copies`() = runTest(StandardTestDispatcher()) {
        val h = harness("same-minute")
        h.writeLocal("r.txt", "v1")
        h.run()
        h.writeLocal("r.txt", "mine 1")
        h.writeRemote("r.txt", "theirs 1")
        h.run()
        h.touchLocal("r.txt", "mine 2")
        h.writeRemote("r.txt", "theirs 2")

        h.run()

        val copyBodies = h.localNamesContaining("r (server copy").map { h.readLocal(it) }.toSet()
        assertTrue(copyBodies.contains("theirs 1"))
        assertTrue(copyBodies.contains("theirs 2"))
    }

    @Test
    fun `a conflict copy is on both sides and remembered`() = runTest(StandardTestDispatcher()) {
        val h = harness("remember-copy")
        h.writeLocal("report.txt", "v1")
        h.run()
        h.writeLocal("report.txt", "my edit")
        h.writeRemote("report.txt", "their edit")
        h.run()

        val side = h.localNamesContaining("report (server copy").single()
        assertEquals("their edit", h.readLocal(side))
        assertEquals("their edit", h.readRemote(side))
        assertTrue(h.store.baseline(1)!!.containsKey(side))

        h.deleteRemote(side)
        val result = h.run()
        assertEquals(0, result.uploaded)
        assertFalse(h.localExists(side))
    }

    @Test
    fun `an upload without an answer is resolved by one listing`() = runTest(StandardTestDispatcher()) {
        val h = harness("pending-upload")
        h.writeLocal("a.txt", "payload")
        h.remote.omitUploadEcho = true

        val result = h.run()

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(1, result.uploaded)
        val row = h.store.baseline(1)!!.getValue("a.txt")
        assertTrue(row.local.isNotEmpty())
        assertTrue(row.remote.isNotEmpty())
        assertEquals(0, h.run().planned)
    }
}
