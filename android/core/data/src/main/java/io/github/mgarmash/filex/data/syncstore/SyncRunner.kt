package io.github.mgarmash.filex.data.syncstore

import io.github.mgarmash.filex.api.FilexApi
import io.github.mgarmash.filex.api.upload.UploadBookmarkStore
import io.github.mgarmash.filex.api.upload.Uploader
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.PinKind
import io.github.mgarmash.filex.data.db.PinStatus
import io.github.mgarmash.filex.data.repo.PinRepository
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.AuthFailure
import io.github.mgarmash.filex.sync.PinSpec
import io.github.mgarmash.filex.sync.RemoteFs
import io.github.mgarmash.filex.sync.RemoteRootMissing
import io.github.mgarmash.filex.sync.RunMode
import io.github.mgarmash.filex.sync.RunResult
import io.github.mgarmash.filex.sync.RunStatus
import io.github.mgarmash.filex.sync.SyncListener
import io.github.mgarmash.filex.sync.engine.SyncEngine
import io.github.mgarmash.filex.sync.local.JvmLocalFs
import java.io.File
import java.time.Clock
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Runs one persisted pin and reflects the pass into its Room status fields.
 * A file pin's engine root is the parent directory, because file-pin snapshots
 * are keyed by the file's basename; folder pins use the pinned folder itself.
 */
class SyncRunner(
    private val filesDir: File,
    private val database: FilexDatabase,
    private val api: FilexApi,
    private val uploader: Uploader,
    private val bookmarks: UploadBookmarkStore,
    private val settings: SettingsStore,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val listener: SyncListener = SyncListener.None,
    private val remoteOverride: RemoteFs? = null,
) {
    private val pinDao = database.pinDao()

    suspend fun run(accountId: AccountId, pinId: Long, mode: RunMode = RunMode.SCHEDULED): RunResult {
        val pin = pinDao.get(accountId, pinId) ?: throw IllegalArgumentException("pin $pinId does not exist")
        if (!pin.offlineEnabled) return RunResult(status = RunStatus.SUCCESS)
        pinDao.updateStatus(pin.accountId, pinId, PinStatus.SYNCING, null)
        return try {
            val remotePath = RemotePath.parse(pin.remotePath)
            val isFile = pin.kind == PinKind.FILE
            val engine = SyncEngine(
                remote = remoteOverride ?: ApiRemoteFs(api, uploader, bookmarks),
                local = JvmLocalFs(localRoot(filesDir, pin.accountId, remotePath, isFile)),
                store = RoomSyncStateStore(database, accountId),
                clock = clock,
                zone = zone,
                transfers = settings.transfers.first().coerceIn(1, MAX_TRANSFERS),
                listeners = listener,
            )
            val result = engine.run(
                PinSpec(id = pinId, remoteRoot = pin.remotePath, isFile = isFile),
                mode,
            )
            updateLocalBytesSafely(pin.accountId, pinId, remotePath, isFile)
            pinDao.updateStatus(pin.accountId, pinId, pinStatusFor(result.status), statusDetail(result))
            pinDao.updateRunResult(
                accountId = pin.accountId,
                pinId = pinId,
                lastSuccessAt = if (countsAsSuccessfulPass(result.status)) clock.millis() else pin.lastSuccessAt,
                lastRunJson = runResultJson(result),
            )
            result
        } catch (error: CancellationException) {
            updateLocalBytesSafely(pin.accountId, pinId, RemotePath.parse(pin.remotePath), pin.kind == PinKind.FILE)
            pinDao.updateStatus(pin.accountId, pinId, PinStatus.ERROR, "sync cancelled")
            throw error
        } catch (error: Exception) {
            updateLocalBytesSafely(pin.accountId, pinId, RemotePath.parse(pin.remotePath), pin.kind == PinKind.FILE)
            pinDao.updateStatus(pin.accountId, pinId, pinStatusFor(error), error.message ?: error.javaClass.simpleName)
            throw error
        }
    }


    private suspend fun updateLocalBytesSafely(accountId: io.github.mgarmash.filex.model.AccountId, pinId: Long, remotePath: RemotePath, isFile: Boolean) {
        runCatching {
            pinDao.updateLocalBytes(accountId, pinId, PinRepository.computeLocalBytes(filesDir, accountId, remotePath, isFile))
        }
    }

    private fun pinStatusFor(status: RunStatus): PinStatus = when (status) {
        RunStatus.SUCCESS, RunStatus.IN_STEP -> PinStatus.IDLE
        RunStatus.HOLDING -> PinStatus.HOLDING
        RunStatus.ERROR -> PinStatus.ERROR
        RunStatus.REMOTE_MISSING -> PinStatus.REMOTE_MISSING
        RunStatus.LOCAL_MISSING -> PinStatus.LOCAL_MISSING
        RunStatus.AUTH_REQUIRED -> PinStatus.AUTH_REQUIRED
    }

    private fun pinStatusFor(error: Throwable): PinStatus = when {
        hasCause<AuthFailure>(error) -> PinStatus.AUTH_REQUIRED
        hasCause<RemoteRootMissing>(error) -> PinStatus.REMOTE_MISSING
        else -> PinStatus.ERROR
    }

    private fun countsAsSuccessfulPass(status: RunStatus): Boolean =
        status == RunStatus.SUCCESS || status == RunStatus.IN_STEP || status == RunStatus.HOLDING

    private fun statusDetail(result: RunResult): String? {
        if (result.status == RunStatus.SUCCESS || result.status == RunStatus.IN_STEP || result.status == RunStatus.HOLDING) {
            return null
        }
        val issue = result.issues.firstOrNull { it.rel.isEmpty() } ?: result.issues.firstOrNull() ?: return null
        return if (issue.rel.isEmpty()) issue.detail else "${issue.rel}: ${issue.detail}"
    }

    private fun runResultJson(result: RunResult): String = buildJsonObject {
        put("planned", result.planned)
        put("applied", result.applied)
        put("uploaded", result.uploaded)
        put("downloaded", result.downloaded)
        put("removedHere", result.removedHere)
        put("removedServer", result.removedServer)
        put("conflicts", result.conflicts)
        put("identical", result.identical)
        put("held", result.held)
        put("failed", result.failed)
        put("durationMs", result.durationMs)
        put("status", result.status.name)
    }.toString()

    private inline fun <reified T : Throwable> hasCause(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is T) return true
            current = current.cause
        }
        return false
    }

    companion object {
        private const val MAX_TRANSFERS = 4

        /** The local mirror root used by [JvmLocalFs], confined to `filesDir/pins`. */
        fun localRoot(filesDir: File, accountId: io.github.mgarmash.filex.model.AccountId, remotePath: RemotePath, isFile: Boolean): File =
            PinRoots.localRoot(filesDir, accountId, remotePath, isFile)

    }
}
