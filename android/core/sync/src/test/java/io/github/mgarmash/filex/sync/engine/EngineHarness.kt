package io.github.mgarmash.filex.sync.engine

import io.github.mgarmash.filex.sync.PinSpec
import io.github.mgarmash.filex.sync.RunMode
import io.github.mgarmash.filex.sync.RunResult
import io.github.mgarmash.filex.sync.SyncListener
import io.github.mgarmash.filex.sync.fake.FakeRemoteFs
import io.github.mgarmash.filex.sync.fake.InMemoryStateStore
import io.github.mgarmash.filex.sync.local.JvmLocalFs
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

internal class MutableClock(
    private var current: Instant,
    private val zone: ZoneId = ZoneOffset.UTC,
) : Clock() {
    override fun getZone(): ZoneId = zone

    override fun withZone(zone: ZoneId): Clock = MutableClock(current, zone)

    override fun instant(): Instant = current

    fun millisNow(): Long = current.toEpochMilli()

    fun advanceMillis(millis: Long) {
        current = current.plusMillis(millis)
    }
}

internal class EngineHarness(
    baseDir: File,
    val pin: PinSpec = PinSpec(1, "Files://work", isFile = false),
) {
    val localRoot: File = File(baseDir, "local")
    val remote = FakeRemoteFs()
    val store = InMemoryStateStore()
    val clock = MutableClock(Instant.parse("2026-08-07T14:05:00Z"))
    val zone: ZoneId = ZoneOffset.UTC
    val local = JvmLocalFs(localRoot)

    init {
        check(localRoot.mkdirs() || localRoot.isDirectory)
        if (pin.isFile) {
            remote.putDir(pin.remotePath.parent().rel)
        } else {
            remote.putDir(pin.remotePath.rel)
        }
    }

    fun absoluteRemoteRel(rel: String): String {
        val root = if (pin.isFile) pin.remotePath.parent().rel else pin.remotePath.rel
        return if (root.isEmpty()) rel else "$root/$rel"
    }

    private fun stripRemoteRoot(rel: String): String? {
        val root = if (pin.isFile) pin.remotePath.parent().rel else pin.remotePath.rel
        if (root.isEmpty()) return rel
        return if (rel.startsWith("$root/")) rel.substring(root.length + 1) else null
    }

    fun newEngine(transfers: Int = 3, listener: SyncListener = SyncListener.None): SyncEngine =
        SyncEngine(
            remote = remote,
            local = local,
            store = store,
            clock = clock,
            zone = zone,
            transfers = transfers,
            listeners = listener,
        )

    suspend fun run(mode: RunMode = RunMode.MANUAL, transfers: Int = 3): RunResult =
        newEngine(transfers).run(pin, mode)

    fun writeLocal(rel: String, body: String) {
        val file = File(localRoot, rel)
        check(file.parentFile.mkdirs() || file.parentFile.isDirectory)
        file.writeBytes(body.toByteArray(Charsets.UTF_8))
        clock.advanceMillis(60_000)
        check(file.setLastModified(clock.millisNow()))
    }

    fun writeLocalBytes(rel: String, bytes: ByteArray) {
        val file = File(localRoot, rel)
        check(file.parentFile.mkdirs() || file.parentFile.isDirectory)
        file.writeBytes(bytes)
        clock.advanceMillis(60_000)
        check(file.setLastModified(clock.millisNow()))
    }

    fun touchLocal(rel: String, body: String) {
        val file = File(localRoot, rel)
        file.writeBytes(body.toByteArray(Charsets.UTF_8))
        check(file.setLastModified(clock.millisNow() + 10_000))
    }

    fun readLocal(rel: String): String = File(localRoot, rel).readText()

    fun localBytes(rel: String): ByteArray = File(localRoot, rel).readBytes()

    fun localExists(rel: String): Boolean = File(localRoot, rel).exists()

    fun writeRemote(rel: String, body: String) {
        remote.putFile(absoluteRemoteRel(rel), body)
    }

    fun writeRemoteBytes(rel: String, bytes: ByteArray) {
        remote.putFile(absoluteRemoteRel(rel), bytes)
    }

    fun deleteRemote(rel: String) {
        remote.deleteFile(absoluteRemoteRel(rel))
    }

    fun overrideServedBody(rel: String, bytes: ByteArray?) {
        val absolute = absoluteRemoteRel(rel)
        if (bytes == null) remote.servedBodies.remove(absolute) else remote.servedBodies[absolute] = bytes
    }

    fun readRemote(rel: String): String =
        String(remote.fileBytes(absoluteRemoteRel(rel)) ?: error("no remote file $rel"), Charsets.UTF_8)

    fun remoteExists(rel: String): Boolean = remote.hasFile(absoluteRemoteRel(rel))

    fun localFiles(): Map<String, String> {
        val out = sortedMapOf<String, String>()
        fun visit(dir: File, prefix: String) {
            for (child in dir.listFiles().orEmpty().sortedBy { it.name }) {
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    visit(child, rel)
                } else if (child.isFile) {
                    out[rel] = child.readText()
                }
            }
        }
        visit(localRoot, "")
        return out
    }

    fun remoteFiles(): Map<String, String> =
        remote.filesRecursive().mapNotNull { (rel, bytes) ->
            stripRemoteRoot(rel)?.let { it to String(bytes, Charsets.UTF_8) }
        }.toMap().toSortedMap()

    fun localNamesContaining(marker: String): List<String> {
        val out = mutableListOf<String>()
        fun visit(dir: File) {
            for (child in dir.listFiles().orEmpty()) {
                if (child.isDirectory) visit(child)
                if (child.name.contains(marker)) out += child.name
            }
        }
        visit(localRoot)
        return out.sorted()
    }

    fun partials(): List<File> {
        val out = mutableListOf<File>()
        fun visit(dir: File) {
            for (child in dir.listFiles().orEmpty()) {
                if (child.isDirectory) visit(child)
                if (child.name.startsWith(".filex-part-")) out += child
            }
        }
        if (localRoot.exists()) visit(localRoot)
        return out
    }
}
