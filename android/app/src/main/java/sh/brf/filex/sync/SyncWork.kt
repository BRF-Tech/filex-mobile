// The scheduling and the run of one folder follow mgarmash/filex-android
// 91250c13 app/.../work/SyncScheduler.kt, SyncPinWorker.kt and
// SyncPinExecutor.kt (MIT, res/raw/filex_android_license), without the
// foreground service: see SyncNotifier.
package sh.brf.filex.sync

import android.content.Context
import android.provider.DocumentsContract
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.api.upload.Uploader
import io.github.mgarmash.filex.data.db.PinKind
import io.github.mgarmash.filex.data.db.PinRow
import io.github.mgarmash.filex.data.db.PinStatus
import io.github.mgarmash.filex.data.repo.RoomUploadBookmarkStore
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.data.syncstore.SyncRunner
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.AuthFailure
import io.github.mgarmash.filex.sync.RunMode
import io.github.mgarmash.filex.sync.RunResult
import io.github.mgarmash.filex.sync.RunStatus
import io.github.mgarmash.filex.sync.SyncIssue
import io.github.mgarmash.filex.sync.SyncIssueKind
import io.github.mgarmash.filex.sync.SyncListener
import io.github.mgarmash.filex.sync.SyncPhase
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import sh.brf.filex.LocalNetwork
import sh.brf.filex.transfer.BackgroundOptions

/** The WorkManager side: one unique job per folder, one periodic pass over every folder. */
object FolderSchedule {
    private const val PERIODIC = "folder-sync-all"
    private const val TAG = "folder-sync"

    fun name(accountId: AccountId, pinId: Long) = "folder-${accountId.value}-$pinId"

    fun enqueue(
        context: Context,
        accountId: AccountId,
        pinId: Long,
        mode: RunMode,
        delayMillis: Long = 0L,
        replaceWhenIdle: Boolean = false,
        anyNetwork: Boolean = false,
        stopRunning: Boolean = false,
    ) {
        val manager = WorkManager.getInstance(context)
        val unique = name(accountId, pinId)
        val active = manager.getWorkInfosForUniqueWork(unique).get().any {
            it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.BLOCKED
        }
        // A run already going keeps going; a waiting one is pushed back when a new edit arrives.
        val running = manager.getWorkInfosForUniqueWork(unique).get().any { it.state == WorkInfo.State.RUNNING }
        if (active && !stopRunning && (running || !replaceWhenIdle)) return
        val request = OneTimeWorkRequestBuilder<FolderSyncWorker>()
            .setInputData(
                workDataOf(
                    FolderSyncWorker.ACCOUNT to accountId.value,
                    FolderSyncWorker.PIN to pinId,
                    FolderSyncWorker.MODE to mode.name,
                ),
            )
            .setConstraints(Constraints.Builder().setRequiredNetworkType(if (anyNetwork) NetworkType.CONNECTED else network(context)).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .addTag(TAG)
            .apply { if (delayMillis > 0) setInitialDelay(delayMillis, TimeUnit.MILLISECONDS) }
            .build()
        manager.enqueueUniqueWork(unique, ExistingWorkPolicy.REPLACE, request).result.get()
    }

    fun cancel(context: Context, accountId: AccountId, pinId: Long) {
        WorkManager.getInstance(context).cancelUniqueWork(name(accountId, pinId)).result.get()
    }

    /** What a pass nobody asked for just now waits for ("Only on Wi-Fi", transfer/BackgroundOptions). */
    private fun network(context: Context) =
        if (BackgroundOptions.wifiOnly(context)) NetworkType.UNMETERED else NetworkType.CONNECTED

    /** "Only on Wi-Fi" changed: what waits, and what runs, goes on under the new rule. */
    fun networkChanged(context: Context, pins: List<PinRow>) {
        ensurePeriodic(context, wanted = pins.isNotEmpty())
        val manager = WorkManager.getInstance(context)
        for (pin in pins) {
            val waits = manager.getWorkInfosForUniqueWork(name(pin.accountId, pin.id)).get().any { !it.state.isFinished }
            if (waits) enqueue(context, pin.accountId, pin.id, RunMode.SCHEDULED, stopRunning = true)
        }
    }

    /** Every hour while any folder is kept, not on a low battery. */
    fun ensurePeriodic(context: Context, wanted: Boolean) {
        val manager = WorkManager.getInstance(context)
        if (!wanted) {
            manager.cancelUniqueWork(PERIODIC).result.get()
            return
        }
        val request = PeriodicWorkRequestBuilder<AllFoldersWorker>(1, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(network(context))
                    .setRequiresBatteryNotLow(true)
                    .build(),
            )
            .addTag(TAG)
            .build()
        manager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request).result.get()
    }
}

/** The periodic pass: queues every kept folder of every account. */
class AllFoldersWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val sync = FolderSync.get(applicationContext)
        val folders = sync.database.pinDao().observeAll().first().filter { it.offlineEnabled && it.kind == PinKind.DIR }
        for (pin in folders) {
            if (pin.status != PinStatus.SYNCING) sync.pins.markQueued(pin.accountId, pin.id)
            FolderSchedule.enqueue(applicationContext, pin.accountId, pin.id, RunMode.SCHEDULED)
        }
        if (folders.isEmpty()) FolderSchedule.ensurePeriodic(applicationContext, wanted = false)
        return Result.success()
    }
}

/** One folder, one pass (unique work `folder-<account>-<pin>`). */
class FolderSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val accountId = inputData.getString(ACCOUNT)?.let { runCatching { AccountId(it) }.getOrNull() } ?: return Result.failure()
        val pinId = inputData.getLong(PIN, -1L).takeIf { it > 0 } ?: return Result.failure()
        val mode = runCatching { RunMode.valueOf(inputData.getString(MODE).orEmpty()) }.getOrDefault(RunMode.SCHEDULED)
        return when (FolderRun(FolderSync.get(applicationContext)).run(accountId, pinId, mode)) {
            FolderRun.Outcome.DONE -> Result.success()
            FolderRun.Outcome.AGAIN -> if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
        }
    }

    companion object {
        const val ACCOUNT = "account"
        const val PIN = "pin"
        const val MODE = "mode"
        private const val MAX_ATTEMPTS = 6
    }
}

/** One pass of one kept folder with its own key, and what the person is told about it. */
class FolderRun(private val sync: FolderSync) {
    enum class Outcome { DONE, AGAIN }

    suspend fun run(accountId: AccountId, pinId: Long, mode: RunMode): Outcome {
        val pin = sync.database.pinDao().get(accountId, pinId) ?: return Outcome.DONE
        if (!pin.offlineEnabled || pin.kind != PinKind.DIR) return Outcome.DONE
        // Signed out: it waits for the account, and the Connect screen says so.
        if (sync.isLeft(accountId)) return Outcome.DONE
        val folder = folderName(pin)
        val server = sync.server(accountId)
        val key = server?.let { sync.keys.read(accountId.value, pinId, it) }
        if (server == null || key == null) {
            sync.database.pinDao().updateStatus(accountId, pinId, PinStatus.AUTH_REQUIRED, "no key for this folder")
            sync.notifier.problem(pinId, SyncNotifier.Problem.KEY, folder)
            return Outcome.DONE
        }

        // Android keeps the app from the server until the person allows it: trying again does not help.
        if (LocalNetwork.stops(sync.context, sync.accountKey(accountId) ?: accountId.value, server)) {
            sync.database.pinDao().updateStatus(accountId, pinId, PinStatus.ERROR, LocalNetwork.REASON)
            notifyFolderChanged(pin)
            return Outcome.DONE
        }

        // Many deletions from this phone at once wait for the person (DeleteGuard).
        val root = sync.localRoot(pin)
        val held = DeleteGuard.heldCount(sync.database.baselineDao().load(accountId, pinId), root)
        if (held > 0 && held > sync.approvedDeletes(pinId)) {
            if (held != sync.heldDeletes(pinId)) sync.notifier.problem(pinId, SyncNotifier.Problem.DELETES, folder, held)
            sync.setHeldDeletes(pinId, held)
            sync.database.pinDao().updateStatus(accountId, pinId, PinStatus.IDLE, null)
            return Outcome.DONE
        }

        val api = FilexClient(
            FilexClient.Config(
                baseUrl = server,
                tokenProvider = { key.token },
                userAgent = sync.userAgent,
                okHttp = sync.http,
            ),
        )
        val listener = object : SyncListener {
            override fun onPhase(phase: SyncPhase, done: Int, total: Int, bytesDone: Long, bytesTotal: Long) {
                if (total > PROGRESS_FROM_ACTIONS || bytesTotal > PROGRESS_FROM_BYTES) {
                    sync.notifier.progress(pinId, folder, done, total, bytesDone, bytesTotal)
                }
            }

            override fun onIssue(issue: SyncIssue) = Unit
        }
        val runner = SyncRunner(
            filesDir = sync.syncDir,
            database = sync.database,
            api = api,
            uploader = Uploader(api, server),
            bookmarks = RoomUploadBookmarkStore(sync.database.uploadBookmarkDao(), accountId),
            settings = SettingsStore(sync.context),
            listener = listener,
        )
        val result = try {
            runner.run(accountId, pinId, mode)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (hasCause<AuthFailure>(error)) RunResult(status = RunStatus.AUTH_REQUIRED) else null
        } finally {
            sync.notifier.progressDone(pinId)
            notifyFolderChanged(pin)
        }
        if (held == 0 || held <= sync.approvedDeletes(pinId)) sync.clearDeleteHold(pinId)
        if (result == null) {
            sync.notifier.problem(pinId, SyncNotifier.Problem.FAILED, folder)
            return Outcome.AGAIN
        }
        tell(pinId, folder, result)
        return if (result.status == RunStatus.ERROR) Outcome.AGAIN else Outcome.DONE
    }

    private fun tell(pinId: Long, folder: String, result: RunResult) {
        val notifier = sync.notifier
        if (result.conflicts > 0 || result.issues.any { it.kind == SyncIssueKind.CONFLICT_COPY }) {
            notifier.problem(pinId, SyncNotifier.Problem.CONFLICT, folder)
        }
        when (result.status) {
            RunStatus.AUTH_REQUIRED -> notifier.problem(pinId, SyncNotifier.Problem.KEY, folder)
            RunStatus.ERROR, RunStatus.REMOTE_MISSING, RunStatus.LOCAL_MISSING ->
                notifier.problem(pinId, SyncNotifier.Problem.FAILED, folder)
            RunStatus.HOLDING -> notifier.problem(pinId, SyncNotifier.Problem.UPLOADS, folder, result.held)
            RunStatus.SUCCESS, RunStatus.IN_STEP -> notifier.clear(
                pinId,
                SyncNotifier.Problem.FAILED,
                SyncNotifier.Problem.KEY,
                SyncNotifier.Problem.UPLOADS,
                SyncNotifier.Problem.DELETES,
            )
        }
    }

    private fun notifyFolderChanged(pin: PinRow) {
        val authority = FolderDocumentsProvider.authority(sync.context)
        val uri = DocumentsContract.buildChildDocumentsUri(authority, FolderDocumentsProvider.documentId(pin.accountId, pin.id, ""))
        sync.context.contentResolver.notifyChange(uri, null)
    }

    private fun folderName(pin: PinRow): String =
        runCatching { RemotePath.parse(pin.remotePath).let { it.name.ifEmpty { it.storage } } }.getOrDefault(pin.remotePath)

    private inline fun <reified T : Throwable> hasCause(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is T) return true
            current = current.cause
        }
        return false
    }

    private companion object {
        const val PROGRESS_FROM_ACTIONS = 20
        const val PROGRESS_FROM_BYTES = 50L * 1024L * 1024L
    }
}
