package sh.brf.filex.transfer

import android.annotation.SuppressLint
import android.app.Notification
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
import java.util.concurrent.ConcurrentHashMap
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
 * On 14 a second, ordinary job looks after the first: a restart of the phone
 * drops that one, and after its process was killed in the background it can
 * wait longer than anyone would (measured on Android 16: not run again in ten
 * minutes). The second comes a minute later, leaves when the first is at it,
 * and takes over when it is not.
 *
 * It is not WorkManager's: in a process started for one of its jobs, its
 * clean-up at the start can cancel that very job while the worker goes on.
 * Nothing holds the process then, and Android freezes it five seconds later
 * with the upload in the middle (measured on Android 16).
 */
object UploadSchedule {
    private const val WORK = "uploads"
    const val JOB = 1
    private const val SECOND = 2
    const val LOOK = 3
    private const val NAMESPACE = "filex.uploads"
    private const val TAG = "filex-uploads"

    fun start(context: Context, bytes: Long) {
        if (Build.VERSION.SDK_INT >= 34) startJobs(context, bytes) else startWork(context)
    }

    @RequiresApi(34)
    private fun startJobs(context: Context, bytes: Long) {
        val network = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            // Through a VPN too, and also on a local network that reaches the server but not the internet.
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .apply { if (BackgroundOptions.wifiOnly(context)) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
            .build()
        fun job(id: Int) = JobInfo.Builder(id, ComponentName(context, UploadJob::class.java))
            .setRequiredNetwork(network)
            .setBackoffCriteria(JobInfo.DEFAULT_INITIAL_BACKOFF_MILLIS / 3, JobInfo.BACKOFF_POLICY_LINEAR)
        val jobs = scheduler(context)
        // Android takes a user-initiated job only from an app in front.
        val first = try {
            val estimate = bytes.coerceAtLeast(1)
            jobs.schedule(job(JOB).setUserInitiated(true).setEstimatedNetworkBytes(JobInfo.NETWORK_BYTES_UNKNOWN.toLong(), estimate).build()) == JobScheduler.RESULT_SUCCESS
        } catch (refused: RuntimeException) {
            Log.i(TAG, "no user-initiated job: ${refused.message}")
            false
        }
        // Without an estimate: Android holds back an ordinary job it thinks too large for its time.
        jobs.schedule(job(SECOND).setPersisted(true).setMinimumLatency(if (first) TimeUnit.MINUTES.toMillis(1) else 0).build())
    }

    /**
     * Files wait for the local network's permission (LocalNetwork, Android 17):
     * every quarter of an hour, on any network, a look whether their server is
     * reached another way by now, a public address away from home, say.
     */
    fun lookAgain(context: Context) {
        if (Build.VERSION.SDK_INT < 37) return
        val jobs = scheduler(context)
        if (jobs.getPendingJob(LOOK) != null) return
        jobs.schedule(
            JobInfo.Builder(LOOK, ComponentName(context, UploadJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(TimeUnit.MINUTES.toMillis(15))
                .setPersisted(true)
                .build(),
        )
    }

    fun lookedEnough(context: Context) {
        if (Build.VERSION.SDK_INT >= 34) scheduler(context).cancel(LOOK)
    }

    @RequiresApi(34)
    private fun scheduler(context: Context): JobScheduler =
        context.getSystemService(JobScheduler::class.java).forNamespace(NAMESPACE)

    private fun startWork(context: Context) {
        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (BackgroundOptions.wifiOnly(context)) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .addTag(WORK)
            .build()
        // A run already going finds the new files itself; the one put behind it finds nothing left.
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request).result.get()
    }

    fun cancel(context: Context) {
        if (Build.VERSION.SDK_INT >= 34) {
            scheduler(context).run { cancel(JOB); cancel(SECOND); cancel(LOOK) }
        } else {
            WorkManager.getInstance(context).cancelUniqueWork(WORK).result.get()
        }
    }
}

// The ids live in a namespace of their own, which WorkManager's ids never enter.
@SuppressLint("SpecifyJobSchedulerIdRange")
class UploadJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** What each job is at, by its id: Android gives both the same service. */
    private val going = ConcurrentHashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        val center = UploadCenter.get(this)
        if (params.jobId == UploadSchedule.LOOK) {
            going[params.jobId] = scope.launch {
                val waits = center.resume()
                jobFinished(params, false)
                if (!waits) UploadSchedule.lookedEnough(applicationContext)
            }
            return true
        }
        val first = params.jobId == UploadSchedule.JOB
        val show: (Notification) -> Unit = {
            if (first && Build.VERSION.SDK_INT >= 34) setNotification(params, NOTIFICATION, it, JOB_END_NOTIFICATION_POLICY_REMOVE) else center.post(it)
        }
        // Android wants a user-initiated job's notification within seconds of the start.
        if (first) show(center.startingNotification())
        going[params.jobId] = scope.launch {
            var again = true
            // The first job is sending: the second looks again later, in case the process does not live that long.
            if (first || !center.busy) {
                try {
                    again = !center.drain(show)
                } catch (error: java.io.IOException) {
                    Log.i("filex-uploads", "stopped: ${error.javaClass.simpleName}")
                } finally {
                    if (!first) center.postDone()
                }
            }
            jobFinished(params, again)
        }
        return true
    }

    /** The network went, or the person stopped it in Android's task manager; true: run it again. */
    override fun onStopJob(params: JobParameters): Boolean {
        going.remove(params.jobId)?.cancel()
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
