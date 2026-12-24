package sh.brf.filex.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.text.format.Formatter
import sh.brf.filex.MainActivity
import sh.brf.filex.R
import sh.brf.filex.Words

/**
 * The folder sync's notifications, on this phone only: nothing is pushed
 * from anywhere, the worker posts them as it runs.
 *
 * Two channels the person can turn off each on its own (Android settings ›
 * Apps › filex › Notifications): the progress of a long sync, quiet; and
 * what needs them (a conflict, a sync that failed, a folder key the server
 * no longer accepts, deletions waiting). On the lock screen they show only
 * "filex": the folder names stay behind the phone's lock.
 *
 * There is no foreground service: a sync runs as WorkManager work, which
 * Android stops after ten minutes and the next run resumes (docs/PLAN.md,
 * "Foreground services").
 */
class SyncNotifier(context: Context) {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(NotificationManager::class.java)
    private val lastProgress = HashMap<Long, Long>()

    enum class Problem(val slot: Int) { CONFLICT(1), FAILED(2), KEY(3), DELETES(4), UPLOADS(5) }

    fun channels() {
        manager.createNotificationChannel(
            NotificationChannel(PROGRESS, Words.text(context, R.string.sync_channel_progress), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
        manager.createNotificationChannel(
            NotificationChannel(PROBLEMS, Words.text(context, R.string.sync_channel_problems), NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    /** Whether a notification would be seen at all (Android 13+ asks first). */
    fun allowed(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return manager.areNotificationsEnabled()
    }

    /** At most once a second per folder. */
    fun progress(pinId: Long, folder: String, done: Int, total: Int, bytesDone: Long, bytesTotal: Long) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lastProgress) {
            val last = lastProgress[pinId]
            if (last != null && now - last < 1000) return
            lastProgress[pinId] = now
        }
        if (!allowed()) return
        val text = Words.text(
            context,
            R.string.sync_progress_text,
            "done" to done,
            "total" to total,
            "sent" to Formatter.formatShortFileSize(context, bytesDone),
            "size" to Formatter.formatShortFileSize(context, bytesTotal),
        )
        val notification = builder(PROGRESS)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(Words.text(context, R.string.sync_progress_title, "folder" to folder))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total, done, total == 0)
            .setPublicVersion(publicVersion(PROGRESS, R.string.sync_public_progress))
            .build()
        manager.notify(tag(pinId), PROGRESS_ID, notification)
    }

    fun progressDone(pinId: Long) {
        synchronized(lastProgress) { lastProgress.remove(pinId) }
        manager.cancel(tag(pinId), PROGRESS_ID)
    }

    fun problem(pinId: Long, problem: Problem, folder: String, count: Int = 0) {
        if (!allowed()) return
        val (title, text) = when (problem) {
            Problem.CONFLICT -> Words.text(context, R.string.sync_conflict_title, "folder" to folder) to
                Words.text(context, R.string.sync_conflict_text)
            Problem.FAILED -> Words.text(context, R.string.sync_failed_title, "folder" to folder) to
                Words.text(context, R.string.sync_failed_text)
            Problem.KEY -> Words.text(context, R.string.sync_key_title, "folder" to folder) to
                Words.text(context, R.string.sync_key_text)
            Problem.DELETES -> Words.text(context, R.string.sync_deletes_title, "folder" to folder) to
                Words.count(context, R.plurals.sync_deletes_text, count)
            Problem.UPLOADS -> Words.text(context, R.string.sync_uploads_title, "folder" to folder) to
                Words.count(context, R.plurals.sync_uploads_text, count)
        }
        val notification = builder(PROBLEMS)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .setPublicVersion(publicVersion(PROBLEMS, R.string.sync_public_problem))
            .build()
        manager.notify(tag(pinId), PROBLEM_BASE + problem.slot, notification)
    }

    fun clear(pinId: Long, vararg problems: Problem) {
        for (problem in problems) manager.cancel(tag(pinId), PROBLEM_BASE + problem.slot)
    }

    fun clearAll(pinId: Long) {
        progressDone(pinId)
        clear(pinId, *Problem.entries.toTypedArray())
    }

    private fun builder(channel: String): Notification.Builder =
        Notification.Builder(context, channel)
            .setCategory(if (channel == PROGRESS) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)

    private fun publicVersion(channel: String, text: Int): Notification =
        Notification.Builder(context, channel)
            .setSmallIcon(if (channel == PROGRESS) android.R.drawable.stat_notify_sync else android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(Words.text(context, text))
            .build()

    private fun openApp(): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun tag(pinId: Long) = "folder-$pinId"

    companion object {
        const val PROGRESS = "folder-sync-progress"
        const val PROBLEMS = "folder-sync-problems"
        private const val PROGRESS_ID = 1
        private const val PROBLEM_BASE = 10
    }
}
