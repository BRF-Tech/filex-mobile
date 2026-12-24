package sh.brf.filex.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.provider.MediaStore
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.mgarmash.filex.api.FilexApiException
import io.github.mgarmash.filex.model.RemotePath
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import sh.brf.filex.LocalNetwork
import sh.brf.filex.R
import sh.brf.filex.Words
import sh.brf.filex.sync.FolderSync
import sh.brf.filex.transfer.BackgroundOptions
import sh.brf.filex.transfer.BackgroundStore
import sh.brf.filex.transfer.ContentSource
import sh.brf.filex.transfer.Sender
import sh.brf.filex.transfer.ServerException
import sh.brf.filex.transfer.SourceGoneException

/**
 * The backup's work: a pass when the camera roll changes, one every six hours
 * for what a change missed, both under the person's conditions, and one under
 * none of them when they ask ("Back up now"). Plain WorkManager work, no
 * foreground service (docs/PLAN.md, "Foreground services"): Android stops a
 * pass after ten minutes and the next goes on where it stopped.
 */
object BackupSchedule {
    private const val TAG = "camera-backup"

    private fun key(account: String) = java.util.UUID.nameUUIDFromBytes(account.toByteArray(Charsets.UTF_8)).toString()
    fun runName(account: String) = "backup-run-${key(account)}"
    fun nowName(account: String) = "backup-now-${key(account)}"
    fun watchName(account: String) = "backup-watch-${key(account)}"
    fun periodicName(account: String) = "backup-periodic-${key(account)}"

    /** The backup's own choice, or the one for everything in the background. */
    private fun wifiOnly(context: Context, settings: BackupSettings) = settings.wifiOnly || BackgroundOptions.wifiOnly(context)

    fun constraints(context: Context, settings: BackupSettings): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (wifiOnly(context, settings)) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresCharging(settings.chargingOnly)
        .setRequiresBatteryNotLow(true)
        .build()

    /** Whether a pass could go now, to tell the person what a waiting one waits for. */
    fun conditionsMet(context: Context, settings: BackupSettings): Boolean {
        val network = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = network.getNetworkCapabilities(network.activeNetwork) ?: return false
        if (wifiOnly(context, settings) && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return false
        return !settings.chargingOnly || context.getSystemService(BatteryManager::class.java).isCharging
    }

    /** Everything the settings ask for, replacing what older settings asked. */
    fun arm(context: Context, account: String, settings: BackupSettings) {
        val periodic = PeriodicWorkRequestBuilder<BackupWorker>(6, TimeUnit.HOURS)
            .setInputData(workDataOf(BackupWorker.ACCOUNT to account))
            .setConstraints(constraints(context, settings))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(periodicName(account), ExistingPeriodicWorkPolicy.UPDATE, periodic).result.get()
        run(context, account, settings, ExistingWorkPolicy.REPLACE)
        watch(context, account, ExistingWorkPolicy.REPLACE)
    }

    fun run(context: Context, account: String, settings: BackupSettings, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setInputData(workDataOf(BackupWorker.ACCOUNT to account))
            .setConstraints(constraints(context, settings))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(runName(account), policy, request).result.get()
    }

    fun now(context: Context, account: String) {
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setInputData(workDataOf(BackupWorker.ACCOUNT to account, BackupWorker.ASKED to true))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(nowName(account), ExistingWorkPolicy.KEEP, request).result.get()
    }

    /** Wakes when a photo or video was added; each wake arms the next. */
    fun watch(context: Context, account: String, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<CameraWatchWorker>()
            .setInputData(workDataOf(BackupWorker.ACCOUNT to account))
            .setConstraints(
                Constraints.Builder()
                    .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
                    .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
                    .setTriggerContentUpdateDelay(10, TimeUnit.SECONDS)
                    .setTriggerContentMaxDelay(5, TimeUnit.MINUTES)
                    .build(),
            )
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(watchName(account), policy, request).result.get()
    }

    fun cancel(context: Context, account: String) {
        val manager = WorkManager.getInstance(context)
        for (name in listOf(runName(account), nowName(account), watchName(account), periodicName(account))) {
            manager.cancelUniqueWork(name).result.get()
        }
    }
}

/** The camera roll changed: queues a pass under the person's conditions and waits for the next change. */
class CameraWatchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val account = inputData.getString(BackupWorker.ACCOUNT) ?: return@withContext Result.success()
        val center = BackupCenter.get(applicationContext)
        val settings = center.settings(account)
        if (settings.enabled) {
            BackupSchedule.run(applicationContext, account, settings, ExistingWorkPolicy.APPEND_OR_REPLACE)
            BackupSchedule.watch(applicationContext, account, ExistingWorkPolicy.APPEND_OR_REPLACE)
            center.tell(account, always = true)
        }
        Result.success()
    }
}

/** One pass over one account's camera roll. */
class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val account = inputData.getString(ACCOUNT) ?: return Result.success()
        if (!inputData.getBoolean(ASKED, false)) {
            // Android can start a pass on a state a moment old (the charger just pulled).
            val settings = BackupCenter.get(applicationContext).settings(account)
            if (settings.enabled && !BackupSchedule.conditionsMet(applicationContext, settings)) return Result.retry()
        }
        // A pass asked for while one is going waits for it, then finds what is left.
        return locks.getOrPut(account) { Mutex() }.withLock {
            when (withContext(Dispatchers.IO) { BackupRun(applicationContext).run(account) }) {
                BackupRun.Outcome.DONE -> Result.success()
                BackupRun.Outcome.AGAIN -> if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
            }
        }
    }

    companion object {
        const val ACCOUNT = "account"
        /** "Back up now": the person's conditions do not hold it back. */
        const val ASKED = "asked"
        private const val MAX_ATTEMPTS = 8
        private val locks = ConcurrentHashMap<String, Mutex>()
    }
}

class BackupRun(private val context: Context) {
    enum class Outcome { DONE, AGAIN }

    private val center = BackupCenter.get(context)
    private val sync = FolderSync.get(context)
    private val store = BackgroundStore.get(context)

    suspend fun run(account: String): Outcome {
        val settings = center.settings(account)
        if (!settings.enabled) return Outcome.DONE
        if (center.roll.access() == CameraRoll.Access.NONE) {
            center.tell(account, always = true)
            return Outcome.DONE
        }
        // Android keeps the app from the server until the person allows it: trying again does not help.
        val server = sync.accountId(account)?.let { sync.server(it) }
        if (server != null && LocalNetwork.stops(context, account, server)) {
            center.finished(account, LocalNetwork.REASON, completed = false)
            return Outcome.DONE
        }
        var outcome = Outcome.AGAIN
        var error: String? = null
        var completed = false
        center.started(account)
        try {
            pass(account, settings)
            completed = true
            outcome = Outcome.DONE
            center.notifier.outcomeGone(center.tag(account))
        } catch (stopped: CancellationException) {
            throw stopped
        } catch (refused: KeyRefused) {
            error = "key"
            outcome = Outcome.DONE
            problem(account, R.string.backup_key_text)
        } catch (failed: SomeFailed) {
            error = "failed"
            completed = true
            problem(account, R.string.backup_failed_text)
        } catch (offline: IOException) {
            // The network or the server went away: tried again, nothing to tell the person yet.
        } finally {
            center.notifier.progressDone(center.tag(account))
            center.finished(account, error, completed)
        }
        return outcome
    }

    private class KeyRefused : Exception()
    private class SomeFailed : Exception()

    private suspend fun pass(account: String, settings: BackupSettings) {
        val shots = center.pending(account, settings)
        if (shots.isEmpty()) return
        val id = sync.accountId(account) ?: throw KeyRefused()
        val server = sync.server(id) ?: throw KeyRefused()
        val key = sync.keys.read(id.value, BackupCenter.KEY_SLOT, server) ?: throw KeyRefused()
        val sender = Sender(sync, id, server, key.token, RemotePath.parse(settings.folder))
        refusable { sender.look() }

        val tag = center.tag(account)
        val title = Words.text(context, R.string.backup_progress_title)
        val bytesTotal = shots.sumOf { it.size }
        var bytes = 0L
        var failures = 0
        var inARow = 0
        shots.forEachIndexed { index, shot ->
            currentCoroutineContext().ensureActive()
            fun progress(sent: Long) = center.notifier.progress(tag) {
                center.notifier.progressNotification(title, R.string.backup_public_progress, index + 1, shots.size, bytes + sent, bytesTotal)
            }
            fun failed(one: Shot) {
                store.markFailed(account, settings.folder, one.media, one.stamp)
                failures++
                // Every one refused (no room left, say): the rest would be too.
                if (++inARow >= 3) throw SomeFailed()
            }
            try {
                progress(0)
                val uri = center.roll.original(shot.uri)
                // As the file is now: MediaStore can be behind it.
                val size = ContentSource.sizeOf(context.contentResolver, uri) ?: shot.size
                refusable {
                    sender.send(shot.name, ContentSource(context.contentResolver, uri, size), shot.uri.toString(), shot.modified, trustSize = true) { progress(it) }
                }
                store.markSent(account, settings.folder, shot.media, shot.stamp)
                inARow = 0
            } catch (gone: SourceGoneException) {
                // Deleted on the phone since the scan: nothing to back up.
            } catch (refused: FilexApiException) {
                if (refused.status == 429 || refused.status >= 500 && refused.status != 507) throw refused
                failed(shot)
            } catch (broken: IOException) {
                // The network, or this one file? The server answering says which.
                sender.look()
                failed(shot)
            }
            bytes += shot.size
            center.tell(account)
        }
        if (failures > 0) throw SomeFailed()
    }

    /** 401 and 403: the folder's key no longer opens it. */
    private inline fun <T> refusable(call: () -> T): T = try {
        call()
    } catch (error: FilexApiException) {
        if (error.status == 401 || error.status == 403) throw KeyRefused()
        throw error
    } catch (error: ServerException) {
        if (error.status == 401 || error.status == 403) throw KeyRefused()
        throw error
    }

    private fun problem(account: String, text: Int) = center.notifier.outcome(
        center.tag(account), Words.text(context, R.string.backup_problem_title), Words.text(context, text), R.string.backup_public_problem, needsPerson = true,
    )
}
