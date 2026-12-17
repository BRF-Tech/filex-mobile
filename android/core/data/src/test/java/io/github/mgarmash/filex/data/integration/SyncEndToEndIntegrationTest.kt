package io.github.mgarmash.filex.data.integration

import io.github.mgarmash.filex.api.FilexApi
import io.github.mgarmash.filex.api.upload.StagedSession
import io.github.mgarmash.filex.api.upload.StagedStatus
import io.github.mgarmash.filex.api.upload.UploadSource
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.PinSpec
import io.github.mgarmash.filex.sync.RemoteFs
import io.github.mgarmash.filex.sync.RunMode
import io.github.mgarmash.filex.sync.RunStatus
import io.github.mgarmash.filex.sync.fake.InMemoryStateStore
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

open class SyncEndToEndIntegrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: IntegrationServer
    private lateinit var fixture: SyncIntegrationFixture
    private lateinit var root: RemotePath
    private lateinit var pin: PinSpec
    private lateinit var localRoot: File

    protected open fun serverEnvPrefix(): String = "FILEX_IT"

    @Before
    fun setUp() {
        server = IntegrationServer.require(serverEnvPrefix())
        val api = server.client()
        root = RemotePath.parse("Files://it-" + UUID.randomUUID().toString().replace("-", ""))
        runBlocking { api.mkdir(root) }
        fixture = SyncIntegrationFixture(server, api, root)
        pin = PinSpec(id = 1, remoteRoot = root.toString(), isFile = false)
        localRoot = temp.newFolder("mirror")
    }

    @After
    fun tearDown() {
        if (::fixture.isInitialized) {
            runBlocking { runCatching { fixture.api.delete(root) } }
        }
    }

    @Test
    fun a1EmptyLocalFolderDownloadsPopulatedServerFolderWithoutDeletes(): Unit = runBlocking {
        fixture.api.mkdir(root.child("sub"))
        fixture.putRemoteFile(root.child("alpha.txt"), "alpha".toByteArray())
        fixture.putRemoteFile(root.child("sub/bravo.txt"), "bravo".toByteArray())
        val alphaRemote = requireNotNull(fixture.remoteEntry(root.child("alpha.txt")))
        val bravoRemote = requireNotNull(fixture.remoteEntry(root.child("sub/bravo.txt")))
        val store = InMemoryStateStore()
        val engine = fixture.engine(localRoot, store, InMemoryUploadBookmarkStore())

        val result = engine.run(pin, RunMode.MANUAL)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(2, result.downloaded)
        assertEquals(0, result.uploaded)
        assertEquals(0, result.removedHere)
        assertEquals(0, result.removedServer)
        assertEquals(0, result.failed)
        assertEquals("alpha", File(localRoot, "alpha.txt").readText())
        assertEquals("bravo", File(localRoot, "sub/bravo.txt").readText())
        assertEquals(alphaRemote.lastModified, File(localRoot, "alpha.txt").lastModified())
        assertEquals(bravoRemote.lastModified, File(localRoot, "sub/bravo.txt").lastModified())
        assertTrue(store.hasBaseline(pin.id))

        val second = engine.run(pin, RunMode.MANUAL)
        assertEquals(RunStatus.SUCCESS, second.status)
        assertEquals(0, second.downloaded)
        assertEquals(0, second.failed)
    }

    @Test
    fun a2EditsOnBothSidesKeepTheServerCopyBesideTheLocalFile(): Unit = runBlocking {
        fixture.putRemoteFile(root.child("conflict.txt"), "original".toByteArray())
        val store = InMemoryStateStore()
        val engine = fixture.engine(localRoot, store, InMemoryUploadBookmarkStore())
        assertEquals(RunStatus.SUCCESS, engine.run(pin, RunMode.MANUAL).status)

        writeLocal("conflict.txt", "local edit")
        fixture.putRemoteFile(root.child("conflict.txt"), "server edit".toByteArray())

        val result = engine.run(pin, RunMode.MANUAL)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(1, result.conflicts)
        assertEquals(0, result.failed)
        assertEquals("local edit", File(localRoot, "conflict.txt").readText())
        val side = localRoot.listFiles().orEmpty().single { it.name.contains("server copy") }
        assertEquals("server edit", side.readText())
        assertEquals("local edit", String(fixture.readRemoteFile(root.child("conflict.txt"))))
        assertEquals("server edit", String(fixture.readRemoteFile(root.child(side.name))))
    }

    @Test
    fun a3DeletesOnEitherSidePropagateAfterBaseline(): Unit = runBlocking {
        fixture.putRemoteFile(root.child("delete-local.txt"), "delete local".toByteArray())
        fixture.putRemoteFile(root.child("delete-remote.txt"), "delete remote".toByteArray())
        val store = InMemoryStateStore()
        val engine = fixture.engine(localRoot, store, InMemoryUploadBookmarkStore())
        assertEquals(RunStatus.SUCCESS, engine.run(pin, RunMode.MANUAL).status)

        assertTrue(File(localRoot, "delete-local.txt").delete())
        fixture.api.delete(root.child("delete-remote.txt"))

        val result = engine.run(pin, RunMode.MANUAL)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(1, result.removedServer)
        assertEquals(1, result.removedHere)
        assertFalse(File(localRoot, "delete-local.txt").exists())
        assertFalse(File(localRoot, "delete-remote.txt").exists())
        assertFalse(fixture.remoteExists(root.child("delete-local.txt")))
        assertFalse(fixture.remoteExists(root.child("delete-remote.txt")))
    }

    @Test
    fun a4DeleteOnOneSideAndEditOnTheOtherKeepsTheEdit(): Unit = runBlocking {
        fixture.putRemoteFile(root.child("edited-here.txt"), "original here".toByteArray())
        fixture.putRemoteFile(root.child("edited-server.txt"), "original server".toByteArray())
        val store = InMemoryStateStore()
        val engine = fixture.engine(localRoot, store, InMemoryUploadBookmarkStore())
        assertEquals(RunStatus.SUCCESS, engine.run(pin, RunMode.MANUAL).status)

        fixture.api.delete(root.child("edited-here.txt"))
        writeLocal("edited-here.txt", "edited on the phone")
        assertTrue(File(localRoot, "edited-server.txt").delete())
        fixture.putRemoteFile(root.child("edited-server.txt"), "edited on the server".toByteArray())

        val result = engine.run(pin, RunMode.MANUAL)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(1, result.uploaded)
        assertEquals(1, result.downloaded)
        assertEquals(0, result.failed)
        assertEquals("edited on the phone", String(fixture.readRemoteFile(root.child("edited-here.txt"))))
        assertEquals("edited on the server", File(localRoot, "edited-server.txt").readText())
    }

    @Test
    fun a5CancellationMidStagedUploadResumesWithoutADuplicate(): Unit = runBlocking {
        val size = 9L * 1024 * 1024 + 123
        writeLocalBytes("large.bin", deterministicBytes(size))
        val store = InMemoryStateStore()
        val bookmarks = BlockingBookmarkStore(signalOffset = 8L * 1024 * 1024)
        val recordingApi = RecordingFilexApi(fixture.api)
        val engine = fixture.engine(localRoot, store, bookmarks, api = recordingApi)

        val running = async { engine.run(pin, RunMode.MANUAL) }
        bookmarks.firstChunkSaved.await()
        running.cancel()
        bookmarks.releaseAfterFirstChunk.complete(Unit)
        try {
            running.await()
        } catch (_: CancellationException) {
        }

        assertTrue(bookmarks.all().any { it.offset >= 8L * 1024 * 1024 })
        assertFalse(fixture.remoteExists(root.child("large.bin")))

        val result = engine.run(pin, RunMode.MANUAL)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(0, result.failed)
        val entry = requireNotNull(fixture.remoteEntry(root.child("large.bin")))
        assertEquals(size, entry.size)
        assertEquals(sha256Hex(File(localRoot, "large.bin").readBytes()), sha256Hex(fixture.readRemoteFile(root.child("large.bin"))))
        val remoteNames = fixture.api.list(root).entries.map { it.path.name }.filter { it.startsWith("large") }
        assertEquals(listOf("large.bin"), remoteNames)
        assertEquals(1, recordingApi.stagedBeginCount.get())
        assertTrue(recordingApi.stagedPutOffsets.any { it > 0L })
    }

    @Test
    fun a9ServerStopFailsTheRunWithoutDeletesAndRestartCompletesIt(): Unit = runBlocking {
        fixture.putRemoteFile(root.child("keep.txt"), "keep".toByteArray())
        val store = InMemoryStateStore()
        val plainEngine = fixture.engine(localRoot, store, InMemoryUploadBookmarkStore())
        assertEquals(RunStatus.SUCCESS, plainEngine.run(pin, RunMode.MANUAL).status)
        assertEquals("keep", File(localRoot, "keep.txt").readText())

        fixture.putRemoteFile(root.child("offline.bin"), deterministicBytes(2L * 1024 * 1024))
        val gate = DownloadGate()
        val gatedEngine = fixture.engine(localRoot, store, InMemoryUploadBookmarkStore(), wrapRemote = { remote ->
            object : RemoteFs by remote {
                override suspend fun download(
                    path: RemotePath,
                    size: Long,
                    dest: File,
                    resumeFrom: Long,
                    progress: (Long) -> Unit,
                ) {
                    if (path.name == "offline.bin") {
                        gate.started.complete(Unit)
                        gate.release.await()
                    }
                    remote.download(path, size, dest, resumeFrom, progress)
                }
            }
        })

        val running = async { gatedEngine.run(pin, RunMode.MANUAL) }
        gate.started.await()
        server.stopContainer()
        val stoppedResult = try {
            gate.release.complete(Unit)
            running.await()
        } finally {
            server.startContainer()
            server.waitHealthy(fixture.api)
        }

        assertEquals(RunStatus.ERROR, stoppedResult.status)
        assertTrue(stoppedResult.failed > 0)
        assertEquals("keep", File(localRoot, "keep.txt").readText())
        assertFalse(File(localRoot, "offline.bin").exists())
        assertTrue(fixture.remoteExists(root.child("keep.txt")))

        val completed = plainEngine.run(pin, RunMode.MANUAL)
        assertEquals(RunStatus.SUCCESS, completed.status)
        assertEquals(0, completed.failed)
        assertEquals(sizeBytesHex(2L * 1024 * 1024), sha256Hex(File(localRoot, "offline.bin").readBytes()))
        assertEquals("keep", File(localRoot, "keep.txt").readText())
    }

    @Test
    fun a10RenamedPinRootReportsRemoteMissingAndDoesNotDeleteOrReupload(): Unit = runBlocking {
        fixture.putRemoteFile(root.child("keep.txt"), "keep".toByteArray())
        val store = InMemoryStateStore()
        val engine = fixture.engine(localRoot, store, InMemoryUploadBookmarkStore())
        assertEquals(RunStatus.SUCCESS, engine.run(pin, RunMode.MANUAL).status)
        assertEquals("keep", File(localRoot, "keep.txt").readText())

        val renamed = RemotePath.parse("Files://${root.name}-renamed")
        fixture.renameRemote(root, renamed.name)

        val result = engine.run(pin, RunMode.MANUAL)

        assertEquals(RunStatus.REMOTE_MISSING, result.status)
        assertEquals(0, result.uploaded)
        assertEquals(0, result.removedHere)
        assertEquals(0, result.removedServer)
        assertEquals("keep", File(localRoot, "keep.txt").readText())
        assertFalse(fixture.remoteExists(root))
        assertTrue(fixture.remoteExists(renamed))

        fixture.api.delete(renamed)
    }

    private fun writeLocal(rel: String, text: String) {
        writeLocalBytes(rel, text.toByteArray())
    }

    private fun writeLocalBytes(rel: String, bytes: ByteArray) {
        val file = File(localRoot, rel)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
    }

    private class RecordingFilexApi(
        private val delegate: FilexApi,
    ) : FilexApi by delegate {
        val stagedBeginCount = AtomicInteger()
        val stagedPutOffsets = CopyOnWriteArrayList<Long>()

        override suspend fun stagedBegin(dir: RemotePath, name: String, size: Long, sha256Hex: String): StagedSession {
            stagedBeginCount.incrementAndGet()
            return delegate.stagedBegin(dir, name, size, sha256Hex)
        }

        override suspend fun stagedPut(
            id: String,
            source: UploadSource,
            offset: Long,
            length: Long,
            total: Long,
            progress: (Long) -> Unit,
        ): StagedStatus {
            stagedPutOffsets += offset
            return delegate.stagedPut(id, source, offset, length, total, progress)
        }
    }

    private class DownloadGate {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    private class BlockingBookmarkStore(
        private val signalOffset: Long,
    ) : InMemoryUploadBookmarkStore() {
        val firstChunkSaved = CompletableDeferred<Unit>()
        val releaseAfterFirstChunk = CompletableDeferred<Unit>()
        private var waiting = false

        override suspend fun save(bookmark: io.github.mgarmash.filex.api.upload.UploadBookmark) {
            super.save(bookmark)
            if (!waiting && bookmark.offset >= signalOffset) {
                waiting = true
                firstChunkSaved.complete(Unit)
                releaseAfterFirstChunk.await()
            }
        }
    }
}

private fun deterministicBytes(size: Long): ByteArray {
    val out = ByteArray(size.toInt())
    var index = 0
    while (index < out.size) {
        out[index] = (index * 31 % 251).toByte()
        index++
    }
    return out
}

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private fun sizeBytesHex(size: Long): String = sha256Hex(deterministicBytes(size))
