package io.github.mgarmash.filex.sync.engine

import io.github.mgarmash.filex.sync.RunMode
import io.github.mgarmash.filex.sync.RunStatus
import io.github.mgarmash.filex.sync.fake.FakeRemoteFs.Operation
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EngineMatrixTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun harness(name: String = "case"): EngineHarness = EngineHarness(temporary.newFolder(name))

    @Test
    fun `E1_firstRunUnionMerge`() = runTest(StandardTestDispatcher()) {
        val h = harness("e1")
        h.writeRemote("a.txt", "alpha")
        h.writeRemote("docs/b.txt", "bravo")

        val result = h.run()

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(2, result.downloaded)
        assertEquals(0, result.removedHere)
        assertEquals(0, result.removedServer)
        assertEquals("alpha", h.readLocal("a.txt"))
        assertEquals("bravo", h.readLocal("docs/b.txt"))
        val remoteSignature = h.remote.fileSignature(h.absoluteRemoteRel("a.txt"))!!
        assertEquals(remoteSignature.substringAfter(':').toLong(), File(h.localRoot, "a.txt").lastModified())
    }

    @Test
    fun `E1k_interruptedFirstRunResumesWithoutConflicts`() = runTest(StandardTestDispatcher()) {
        val h = harness("e1k")
        repeat(50) { index -> h.writeRemote("f%02d.txt".format(index), "x".repeat(index + 1)) }
        var job: Job? = null
        h.remote.onNamedPoint = { point ->
            if (point.startsWith("download-complete:") && h.remote.completedDownloads == 37) {
                job?.cancel()
            }
        }

        job = launch { h.newEngine(transfers = 1).run(h.pin, RunMode.MANUAL) }
        job.join()

        assertTrue("the injected cancellation did not cancel the run", job.isCancelled)
        assertEquals(37, h.remote.completedDownloads)
        h.remote.onNamedPoint = null

        val resumed = h.run(transfers = 1)

        assertEquals(RunStatus.SUCCESS, resumed.status)
        assertEquals(14, resumed.downloaded) // the 37th completed body had not been installed when the run stopped
        assertEquals(0, resumed.conflicts)
        assertTrue(h.localNamesContaining("copy").isEmpty())
        repeat(50) { index ->
            assertEquals("x".repeat(index + 1), h.readLocal("f%02d.txt".format(index)))
        }
    }

    @Test
    fun `E2_conflictKeepsBothSides`() = runTest(StandardTestDispatcher()) {
        val h = harness("e2")
        h.writeLocal("report.txt", "v1")
        h.run()
        h.writeLocal("report.txt", "my edit")
        h.writeRemote("report.txt", "their edit")

        val result = h.run()

        assertEquals(1, result.conflicts)
        assertEquals("my edit", h.readLocal("report.txt"))
        assertEquals("my edit", h.readRemote("report.txt"))
        val copies = h.localNamesContaining("report (server copy")
        assertEquals(1, copies.size)
        assertEquals("their edit", h.readLocal(copies.single()))
        assertTrue(h.remoteFiles().containsKey(copies.single()))
    }

    @Test
    fun `E2s_bothEditedToSameBytesSettlesWithoutCopy`() = runTest(StandardTestDispatcher()) {
        val h = harness("e2s")
        h.writeLocal("a.txt", "v1")
        h.run()
        h.writeLocal("a.txt", "same v2")
        h.writeRemote("a.txt", "same v2")

        val result = h.run()

        assertEquals(0, result.conflicts)
        assertEquals(1, result.identical)
        assertEquals(0, result.uploaded)
        assertTrue(h.localNamesContaining("copy").isEmpty())
        assertEquals(0, h.run().planned)
    }

    @Test
    fun `E3_deleteOneSideAfterBaselinePropagates`() = runTest(StandardTestDispatcher()) {
        val h = harness("e3")
        h.writeLocal("gone-remote.txt", "remote delete wins")
        h.writeLocal("gone-local.txt", "local delete wins")
        h.run()
        h.deleteRemote("gone-remote.txt")
        File(h.localRoot, "gone-local.txt").delete()

        val result = h.run()

        assertEquals(1, result.removedHere)
        assertEquals(1, result.removedServer)
        assertFalse(h.localExists("gone-remote.txt"))
        assertFalse(h.remoteExists("gone-local.txt"))
    }

    @Test
    fun `E3f_deleteOneSideOnFirstRunNeverDeletes`() = runTest(StandardTestDispatcher()) {
        val h = harness("e3f")
        h.writeLocal("only-local.txt", "local")
        h.writeRemote("only-remote.txt", "remote")

        val result = h.run()

        assertEquals(1, result.uploaded)
        assertEquals(1, result.downloaded)
        assertEquals(0, result.removedHere)
        assertEquals(0, result.removedServer)
        assertTrue(h.remoteExists("only-local.txt"))
        assertTrue(h.localExists("only-remote.txt"))
    }

    @Test
    fun `E4_deleteOneSideEditOtherEditWinsBothDirections`() = runTest(StandardTestDispatcher()) {
        val h = harness("e4")
        h.writeLocal("edited-here.txt", "v1")
        h.writeLocal("edited-there.txt", "v1")
        h.run()
        h.deleteRemote("edited-here.txt")
        h.writeLocal("edited-here.txt", "edited here")
        File(h.localRoot, "edited-there.txt").delete()
        h.writeRemote("edited-there.txt", "edited there")

        val result = h.run()

        assertEquals(1, result.uploaded)
        assertEquals(1, result.downloaded)
        assertEquals("edited here", h.readRemote("edited-here.txt"))
        assertEquals("edited there", h.readLocal("edited-there.txt"))
    }

    @Test
    fun `E5_cancelMidUploadRerunResumesWithoutDuplicate`() = runTest(StandardTestDispatcher()) {
        val h = harness("e5")
        h.remote.chunkSize = 100
        val bytes = ByteArray(250) { (it % 26 + 'a'.code).toByte() }
        h.writeLocalBytes("big.bin", bytes)
        var job: Job? = null
        h.remote.onNamedPoint = { point ->
            if (point == "upload-chunk:work/big.bin:1") job?.cancel()
        }

        job = launch { h.newEngine(transfers = 1).run(h.pin, RunMode.MANUAL) }
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(100, h.remote.partialUploadSize("work/big.bin"))
        assertFalse(h.remote.hasFile("work/big.bin"))
        h.remote.onNamedPoint = null

        val result = h.run(transfers = 1)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(1, h.remote.resumedUploads)
        assertTrue(bytes.contentEquals(h.remote.fileBytes("work/big.bin")))
        assertEquals(1, h.remote.filesRecursive().keys.count { it.endsWith("big.bin") })
    }

    @Test
    fun `E6_cancelMidDownloadRerunNeverInstallsShort`() = runTest(StandardTestDispatcher()) {
        val h = harness("e6")
        h.remote.chunkSize = 100
        val bytes = ByteArray(250) { (it % 26 + 'a'.code).toByte() }
        h.writeRemoteBytes("big.bin", bytes)
        var job: Job? = null
        h.remote.onNamedPoint = { point ->
            if (point == "download-chunk:work/big.bin:1") job?.cancel()
        }

        job = launch { h.newEngine(transfers = 1).run(h.pin, RunMode.MANUAL) }
        job.join()

        assertTrue(job.isCancelled)
        assertFalse(h.localExists("big.bin"))
        assertTrue(h.partials().isEmpty())
        h.remote.onNamedPoint = null

        val result = h.run(transfers = 1)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(1, result.downloaded)
        assertTrue(bytes.contentEquals(h.localBytes("big.bin")))
    }

    @Test
    fun `E7_listingFailureFailsRunAndKeepsBaseline`() = runTest(StandardTestDispatcher()) {
        val h = harness("e7")
        h.writeRemote("docs/a.txt", "kept")
        h.run()
        val baseline = h.store.baseline(1)
        h.remote.listError = IOException("HTTP 502: bad gateway")

        val result = h.run()

        assertEquals(RunStatus.ERROR, result.status)
        assertTrue(h.localExists("docs/a.txt"))
        assertTrue(h.remoteExists("docs/a.txt"))
        assertEquals(baseline, h.store.baseline(1))
        h.remote.listError = null
        assertEquals(0, h.run().planned)
    }

    @Test
    fun `E8_pinRootMissingIsRemoteMissingAndTouchesNothing`() = runTest(StandardTestDispatcher()) {
        val h = harness("e8")
        h.writeRemote("a.txt", "kept")
        h.run()
        h.remote.removeTree("work")

        val result = h.run()

        assertEquals(RunStatus.REMOTE_MISSING, result.status)
        assertTrue(h.localExists("a.txt"))
        assertEquals(0, result.uploaded)
        assertEquals(0, result.removedHere)
    }

    @Test
    fun `E9_localRootMissingWithBaselineIsLocalMissing`() = runTest(StandardTestDispatcher()) {
        val h = harness("e9")
        h.writeRemote("a.txt", "on server")
        h.writeLocal("b.txt", "on device")
        h.run()
        check(h.localRoot.deleteRecursively())

        val result = h.run()

        assertEquals(RunStatus.LOCAL_MISSING, result.status)
        assertFalse(h.localRoot.exists())
        assertTrue(h.remoteExists("a.txt"))
        assertTrue(h.remoteExists("b.txt"))
    }

    @Test
    fun `E10_preparingOrShortBodyIsNotInstalledAndIsRetried`() = runTest(StandardTestDispatcher()) {
        val h = harness("e10")
        val real = "8BPS".repeat(250).toByteArray()
        val preparing = """{"state":"preparing","ready":false}""".toByteArray()
        h.writeRemoteBytes("poster.psd", real)
        h.overrideServedBody("poster.psd", preparing)

        val first = h.run()

        assertEquals(RunStatus.ERROR, first.status)
        assertEquals(1, first.failed)
        assertFalse(h.localExists("poster.psd"))
        assertTrue(h.partials().isEmpty())
        val second = h.run()
        assertEquals(0, second.uploaded)
        assertTrue(real.contentEquals(h.remote.fileBytes(h.absoluteRemoteRel("poster.psd"))))

        h.overrideServedBody("poster.psd", null)
        val third = h.run()
        assertEquals(1, third.downloaded)
        assertTrue(real.contentEquals(h.localBytes("poster.psd")))
    }

    @Test
    fun `E11_uploadPreconditionFailureBecomesNextPassConflict`() = runTest(StandardTestDispatcher()) {
        val h = harness("e11")
        h.writeLocal("report.txt", "v1")
        h.run()
        h.writeLocal("report.txt", "my edit")
        h.remote.beforeUpload = { rel ->
            if (rel == "work/report.txt") {
                h.remote.putFile("work/report.txt", "browser save")
            }
        }

        val raced = h.run()

        assertEquals(0, raced.failed)
        assertEquals("my edit", h.readLocal("report.txt"))
        assertEquals("browser save", h.readRemote("report.txt"))
        h.remote.beforeUpload = null

        val conflict = h.run()
        assertEquals(1, conflict.conflicts)
        assertEquals(1, h.localNamesContaining("report (server copy").size)
        assertEquals("my edit", h.readRemote("report.txt"))
    }

    @Test
    fun `E12_localEditBeforeInstallStandsDownThenConflicts`() = runTest(StandardTestDispatcher()) {
        val h = harness("e12")
        h.writeLocal("report.txt", "v1")
        h.run()
        h.writeRemote("report.txt", "server edit")
        h.remote.onNamedPoint = { point ->
            if (point.startsWith("download-complete:work/report.txt")) {
                h.touchLocal("report.txt", "racing local edit")
            }
        }

        val raced = h.run()

        assertEquals(0, raced.failed)
        assertEquals("racing local edit", h.readLocal("report.txt"))
        assertEquals("server edit", h.readRemote("report.txt"))
        h.remote.onNamedPoint = null

        val conflict = h.run()
        assertEquals(1, conflict.conflicts)
        assertEquals(1, h.localNamesContaining("report (server copy").size)
    }

    @Test
    fun `E13_failedOriginalUploadAfterSideCopyMakesNoSecondCopy`() = runTest(StandardTestDispatcher()) {
        val h = harness("e13")
        h.writeLocal("report.txt", "v1")
        h.run()
        h.writeLocal("report.txt", "my edit")
        h.writeRemote("report.txt", "their edit")
        h.remote.uploadError = { rel ->
            if (rel == "work/report.txt") IOException("quota full") else null
        }

        val first = h.run()

        assertEquals(0, first.conflicts) // the copy exists, but the conflict action did not complete
        assertEquals(1, first.failed)
        assertEquals(1, h.localNamesContaining("report (server copy").size)
        h.remote.uploadError = null

        val second = h.run()

        assertEquals(0, second.conflicts)
        assertEquals(1, second.uploaded)
        assertEquals(1, h.localNamesContaining("report (server copy").size)
        assertEquals("my edit", h.readRemote("report.txt"))
    }

    @Test
    fun `E14_firstRunMassUploadHoldsLocalOnlyFilesAndStillDownloads`() = runTest(StandardTestDispatcher()) {
        val h = harness("e14")
        repeat(101) { index -> h.writeLocal("local-%03d.txt".format(index), "local $index") }
        h.writeRemote("server.txt", "from server")

        val result = h.run()

        assertEquals(RunStatus.HOLDING, result.status)
        assertEquals(101, result.held)
        assertEquals(0, result.uploaded)
        assertEquals(1, result.downloaded)
        assertTrue(h.store.pinState(1).holding)
        assertEquals(101, h.store.pinState(1).heldCount)
        assertTrue(h.localExists("server.txt"))
        assertFalse(h.remoteExists("local-000.txt"))
    }

    @Test
    fun `E15_deterministicFinalTreesAcrossShuffledFakeLatencies`() = runTest(StandardTestDispatcher()) {
        var expectedPlan: Int? = null
        var expectedLocal: Map<String, String>? = null
        var expectedRemote: Map<String, String>? = null
        repeat(20) { iteration ->
            val h = harness("e15-$iteration")
            h.writeLocal("same.txt", "same")
            h.writeRemote("same.txt", "same")
            h.writeLocal("upload.txt", "upload")
            h.writeRemote("download.txt", "download")
            h.writeLocal("conflict.txt", "local")
            h.writeRemote("conflict.txt", "remote")
            h.remote.operationDelayMillis = { operation, rel ->
                Math.floorMod(rel.hashCode() + operation.ordinal * 17 + iteration * 31, 4).toLong()
            }

            val result = h.run(transfers = 3)

            if (iteration == 0) {
                expectedPlan = result.planned
                expectedLocal = h.localFiles()
                expectedRemote = h.remoteFiles()
            } else {
                assertEquals(expectedPlan, result.planned)
                assertEquals(expectedLocal, h.localFiles())
                assertEquals(expectedRemote, h.remoteFiles())
            }
        }
    }

    @Test
    fun `E16_baselineCheckpointsAfterFiftyTransfersBeforeRunEnds`() = runTest(StandardTestDispatcher()) {
        val h = harness("e16")
        repeat(51) { index -> h.writeRemote("f%02d.txt".format(index), "file $index") }
        val result = h.run(transfers = 1)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(51, result.downloaded)
        // The final ledger write is always one save; the additional save is the
        // mid-run checkpoint written after the first 50 settled transfers.
        assertTrue("no mid-run checkpoint was written", h.store.baselineSaveCount >= 2)
        assertTrue((h.store.baseline(1)?.size ?: 0) >= 51)
    }
}
