package io.github.mgarmash.filex.sync

import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.plan.Baseline
import io.github.mgarmash.filex.sync.plan.Node
import io.github.mgarmash.filex.sync.plan.Snapshot
import java.io.File
import java.io.IOException

class RemoteRootMissing(message: String, cause: Throwable? = null) : IOException(message, cause)

class RemoteUnavailable(cause: Throwable? = null, message: String = "the server is unavailable") :
    IOException(message, cause)

class AuthFailure(message: String = "authentication failed", cause: Throwable? = null) : IOException(message, cause)

class PreconditionFailed(message: String = "the file changed on the server since it was listed") : IOException(message)

class LocalChanged(message: String = "the file changed locally while it was being synced") : IOException(message)

class SizeMismatch(expected: Long, actual: Long) :
    IOException("the server listed $expected bytes but sent $actual; not installed")

interface RemoteFs {
    suspend fun walk(root: RemotePath, concurrency: Int, progress: (dirs: Int, items: Int) -> Unit): Snapshot

    suspend fun changes(root: RemotePath, since: String?): ChangesAnswer

    suspend fun mkdir(path: RemotePath)

    suspend fun delete(path: RemotePath)

    suspend fun download(path: RemotePath, size: Long, dest: File, resumeFrom: Long, progress: (Long) -> Unit)

    suspend fun upload(local: File, path: RemotePath, expect: String, progress: (Long) -> Unit): Node?

    suspend fun list(dir: RemotePath): Snapshot
}

interface LocalFs {
    fun walk(): Snapshot

    fun signature(rel: String): String

    fun file(rel: String): File

    fun tempFileIn(relDir: String): File

    fun install(tmp: File, rel: String, remoteMod: Long)

    fun mkdirs(rel: String)

    fun delete(rel: String)

    fun exists(): Boolean

    fun sameContent(a: File, b: File): Boolean
}

interface SyncStateStore {
    suspend fun loadBaseline(pinId: Long): Baseline?

    suspend fun saveBaseline(pinId: Long, baseline: Baseline)

    suspend fun loadPinState(pinId: Long): PinSyncState

    suspend fun savePinState(pinId: Long, state: PinSyncState)

    suspend fun replaceIssues(pinId: Long, issues: List<SyncIssue>)
}

sealed interface ChangesAnswer {
    data class Changed(val cursor: String?) : ChangesAnswer

    data class Unchanged(val cursor: String?) : ChangesAnswer

    data object Unsupported : ChangesAnswer
}

data class PinSyncState(
    val cursor: String? = null,
    val lastFullWalkAt: Long = 0,
    val holding: Boolean = false,
    val heldCount: Int = 0,
)

enum class SyncIssueKind { CONFLICT_COPY, MIXED, NAME_TOO_LONG, FAILED }

data class SyncIssue(
    val rel: String,
    val kind: SyncIssueKind,
    val detail: String,
    val createdAt: Long = 0,
)

data class PinSpec(val id: Long, val remoteRoot: String, val isFile: Boolean) {
    val remotePath: RemotePath
        get() = RemotePath.parse(remoteRoot)
}

enum class RunMode { SCHEDULED, MANUAL }

enum class RunStatus { SUCCESS, IN_STEP, HOLDING, ERROR, REMOTE_MISSING, LOCAL_MISSING, AUTH_REQUIRED }

data class RunResult(
    val planned: Int = 0,
    val applied: Int = 0,
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val removedHere: Int = 0,
    val removedServer: Int = 0,
    val conflicts: Int = 0,
    val identical: Int = 0,
    val held: Int = 0,
    val failed: Int = 0,
    val durationMs: Long = 0,
    val status: RunStatus = RunStatus.SUCCESS,
    val issues: List<SyncIssue> = emptyList(),
)

enum class SyncPhase { INVENTORY, PLAN, MKDIRS, TRANSFERS, CLEANUP, SETTLING }

interface SyncListener {
    fun onPhase(phase: SyncPhase, done: Int, total: Int, bytesDone: Long, bytesTotal: Long)

    fun onIssue(issue: SyncIssue)

    object None : SyncListener {
        override fun onPhase(phase: SyncPhase, done: Int, total: Int, bytesDone: Long, bytesTotal: Long) = Unit

        override fun onIssue(issue: SyncIssue) = Unit
    }
}
