package io.github.mgarmash.filex.sync.engine

import io.github.mgarmash.filex.sync.PinSpec
import io.github.mgarmash.filex.sync.RunStatus
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FilePinEngineTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun fileHarness(name: String): EngineHarness = EngineHarness(
        temporary.newFolder(name),
        pin = PinSpec(1, "Files://work/docs/a.txt", isFile = true),
    )

    @Test
    fun `file pin first run downloads`() = runTest(StandardTestDispatcher()) {
        val h = fileHarness("download")
        h.writeRemote("a.txt", "from the server")

        val result = h.run()

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(1, result.downloaded)
        assertEquals("from the server", h.readLocal("a.txt"))
    }

    @Test
    fun `file pin uploads a local edit`() = runTest(StandardTestDispatcher()) {
        val h = fileHarness("upload")
        h.writeRemote("a.txt", "v1")
        h.run()
        h.writeLocal("a.txt", "v2 edited here")

        val result = h.run()

        assertEquals(1, result.uploaded)
        assertEquals("v2 edited here", h.readRemote("a.txt"))
    }

    @Test
    fun `file pin remote delete deletes the local copy`() = runTest(StandardTestDispatcher()) {
        val h = fileHarness("remote-delete")
        h.writeRemote("a.txt", "short-lived")
        h.run()
        h.deleteRemote("a.txt")

        val result = h.run()

        assertEquals(1, result.removedHere)
        assertFalse(File(h.localRoot, "a.txt").exists())
    }

    @Test
    fun `file pin conflict copy stays beside the file`() = runTest(StandardTestDispatcher()) {
        val h = fileHarness("conflict")
        h.writeRemote("a.txt", "v1")
        h.run()
        h.writeLocal("a.txt", "mine")
        h.writeRemote("a.txt", "theirs")

        val result = h.run()

        assertEquals(1, result.conflicts)
        val copy = h.localNamesContaining("a (server copy").single()
        assertEquals("theirs", h.readLocal(copy))
        assertFalse(h.remoteFiles().containsKey(copy))
        assertEquals("mine", h.readRemote("a.txt"))
    }
}
