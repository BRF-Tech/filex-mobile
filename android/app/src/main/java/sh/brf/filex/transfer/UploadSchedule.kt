package sh.brf.filex.transfer

import android.annotation.SuppressLint
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * How Android runs the uploads a person started. Android 14 and later: a
 * user-initiated data transfer job, which starts at once, has no ten-minute
 * limit and is run again when the process dies. Below: WorkManager, which
 * stops a run after ten minutes; the next goes on in the middle of the file.
 *
 * On 14 WorkManager looks after the job as well: a restart of the phone drops
 * the job, and one whose process was killed in the background can wait longer
 * than anyone would (measured on Android 16: not run again in ten minutes).
 * The work comes a minute later, leaves when the job is at it, and takes over
 * when it is not.
 */
object UploadSchedule {
    private const val WORK = "uploads"
    private const val JOB = 1
    private const val NAMESPACE = "filex.uploads"
    private const val TAG = "filex-uploads"

    fun start(context: Context, bytes: Long) {
        val job = Build.VERSION.SDK_INT >= 34 && startJob(context, bytes)
        startWork(context, if (job) 1L else 0L)
    }

    /** False when Android would not take it: a user-initiated job starts only from an app in front. */
    @RequiresApi(34)
    private fun startJob(context: Context, bytes: Long): Boolean {
        val network = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            // Through a VPN too, and also on a local network that reaches the server but not the internet.
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .apply { if (BackgroundOptions.wifiOnly(context)) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
            .build()
        val info = JobInfo.Builder(JOB, ComponentName(context, UploadJob::class.java))
            .setUserInitiated(true)
            .setRequiredNetwork(network)
            .setEstimatedNetworkBytes(JobInfo.NETWORK_BYTES_UNKNOWN.toLong(), bytes.coerceAtLeast(1))
            .setBackoffCriteria(JobInfo.DEFAULT_INITIAL_BACKOFF_MILLIS / 3, JobInfo.BACKOFF_POLICY_LINEAR)
            .build()
        return try {
            scheduler(context).schedule(info) == JobScheduler.RESULT_SUCCESS
        } catch (refused: RuntimeException) {
            Log.i(TAG, "no user-initiated job: ${refused.message}")
            false
        }
    }

    @RequiresApi(34)
    private fun scheduler(context: Context): JobScheduler =
        context.getSystemService(JobScheduler::class.java).forNamespace(NAMESPACE)

    private fun startWork(context: Context, delayMinutes: Long) {
        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (BackgroundOptions.wifiOnly(context)) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .build(),
            )
            .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .addTag(WORK)
            .build()
        // A run already going finds the new files itself; the one put behind it finds nothing left.
        val policy = if (delayMinutes > 0) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, policy, request).result.get()
    }

    fun cancel(context: Context) {
        if (Build.VERSION.SDK_INT >= 34) scheduler(context).cancel(JOB)
        WorkManager.getInstance(context).cancelUniqueWork(WORK).result.get()
    }
}

// The id lives in a namespace of its own, which WorkManager's ids never enter.
@SuppressLint("SpecifyJobSchedulerIdRange")
class UploadJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var going: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        val center = UploadCenter.get(this)
        // Android wants the notification within seconds of the start.
        setNotification(params, NOTIFICATION, center.startingNotification(), JOB_END_NOTIFICATION_POLICY_REMOVE)
        going = scope.launch {
            var again = true
            try {
                again = !center.drain { setNotification(params, NOTIFICATION, it, JOB_END_NOTIFICATION_POLICY_REMOVE) }
            } catch (error: java.io.IOException) {
                Log.i("filex-uploads", "stopped: ${error.javaClass.simpleName}")
            }
            jobFinished(params, again)
        }
        return true
    }

    /** The network went, or the person stopped it in Android's task manager; true: run it again. */
    override fun onStopJob(params: JobParameters): Boolean {
        going?.cancel()
        if (Build.VERSION.SDK_INT >= 31 && params.stopReason == JobParameters.STOP_REASON_USER) {
            val app = applicationContext
            Thread { UploadCenter.get(app).cancelAll() }.start()
            return false
        }
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val NOTIFICATION = 31
    }
}

class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val center = UploadCenter.get(applicationContext)
        // The job is sending; this looks again later, in case the process does not live that long.
        if (center.busy) return@withContext Result.retry()
        try {
            if (center.drain { center.post(it) }) Result.success() else Result.retry()
        } catch (error: java.io.IOException) {
            Result.retry()
        } finally {
            center.postDone()
        }
    }
}

/** Cancel, on the upload's notification. */
class UploadCancel : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = context.applicationContext
        Thread {
            try {
                UploadCenter.get(app).cancelAll()
            } finally {
                pending.finish()
            }
        }.start()
    }
}
