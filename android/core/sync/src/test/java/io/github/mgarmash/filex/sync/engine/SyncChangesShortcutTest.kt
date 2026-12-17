package io.github.mgarmash.filex.sync.engine

import io.github.mgarmash.filex.sync.ChangesAnswer
import io.github.mgarmash.filex.sync.RunMode
import io.github.mgarmash.filex.sync.RunStatus
import io.github.mgarmash.filex.sync.fake.FakeRemoteFs.Operation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyncChangesShortcutTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `scheduled unchanged pass within twenty four hours skips the remote walk`() = runTest(StandardTestDispatcher()) {
        val h = EngineHarness(temporary.newFolder("shortcut"))
        h.writeRemote("a.txt", "settled")
        h.run()
        val walks = h.remote.calls(Operation.WALK)
        h.remote.changesAnswer = ChangesAnswer.Unchanged("cursor-2")

        val result = h.run(RunMode.SCHEDULED)

        assertEquals(RunStatus.IN_STEP, result.status)
        assertEquals(walks, h.remote.calls(Operation.WALK))
        assertEquals("cursor-2", h.store.pinState(1).cursor)
    }

    @Test
    fun `a local difference prevents the unchanged shortcut`() = runTest(StandardTestDispatcher()) {
        val h = EngineHarness(temporary.newFolder("local-diff"))
        h.writeRemote("a.txt", "settled")
        h.run()
        val walks = h.remote.calls(Operation.WALK)
        h.writeLocal("local-edit.txt", "new")
        h.remote.changesAnswer = ChangesAnswer.Unchanged("cursor-2")

        val result = h.run(RunMode.SCHEDULED)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertTrue(h.remote.calls(Operation.WALK) > walks)
        assertEquals(1, result.uploaded)
    }

    @Test
    fun `the twenty four hour safety net forces a full walk`() = runTest(StandardTestDispatcher()) {
        val h = EngineHarness(temporary.newFolder("safety-net"))
        h.writeRemote("a.txt", "settled")
        h.run()
        val walks = h.remote.calls(Operation.WALK)
        h.clock.advanceMillis(24L * 60 * 60 * 1000 + 1)
        h.remote.changesAnswer = ChangesAnswer.Unchanged("cursor-2")

        val result = h.run(RunMode.SCHEDULED)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertTrue(h.remote.calls(Operation.WALK) > walks)
    }

    @Test
    fun `manual sync always walks`() = runTest(StandardTestDispatcher()) {
        val h = EngineHarness(temporary.newFolder("manual"))
        h.writeRemote("a.txt", "settled")
        h.run()
        val walks = h.remote.calls(Operation.WALK)
        h.remote.changesAnswer = ChangesAnswer.Unchanged("cursor-2")

        val result = h.run(RunMode.MANUAL)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertTrue(h.remote.calls(Operation.WALK) > walks)
    }
    @Test
    fun `a failed pass keeps the old changes cursor`() = runTest(StandardTestDispatcher()) {
        val h = EngineHarness(temporary.newFolder("failed-cursor"))
        h.writeRemote("a.txt", "settled")
        h.run()
        h.writeRemote("b.txt", "large enough")
        h.overrideServedBody("b.txt", "short".toByteArray())
        h.remote.changesAnswer = ChangesAnswer.Changed("cursor-after-change")

        val failed = h.run(RunMode.SCHEDULED)

        assertEquals(RunStatus.ERROR, failed.status)
        assertEquals(null, h.store.pinState(1).cursor)

        h.overrideServedBody("b.txt", null)
        val recovered = h.run(RunMode.SCHEDULED)
        assertEquals(RunStatus.SUCCESS, recovered.status)
        assertEquals("cursor-after-change", h.store.pinState(1).cursor)
    }

}
