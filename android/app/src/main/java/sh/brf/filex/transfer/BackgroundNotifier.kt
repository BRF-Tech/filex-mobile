package sh.brf.filex.transfer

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
import sh.brf.filex.BuildConfig
import sh.brf.filex.MainActivity
import sh.brf.filex.R
import sh.brf.filex.Words

/**
 * The camera backup's and the background uploads' notifications, posted on
 * this phone by the work itself: progress on a quiet channel, what needs the
 * person on another. The lock screen shows no file or folder name.
 */
class BackgroundNotifier(context: Context) {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(NotificationManager::class.java)
    private var last = 0L

    fun channels() {
        manager.createNotificationChannel(
            NotificationChannel(PROGRESS, Words.text(context, if (BuildConfig.CAMERA_BACKUP) R.string.transfer_channel_progress else R.string.upload_channel_progress), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
        manager.createNotificationChannel(
            NotificationChannel(PROBLEMS, Words.text(context, if (BuildConfig.CAMERA_BACKUP) R.string.transfer_channel_problems else R.string.upload_channel_problems), NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    fun allowed(): Boolean =
        (Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            manager.areNotificationsEnabled()

    /** At most once a second. */
    fun progress(tag: String, notification: () -> Notification) {
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            if (now - last < 1000) return
            last = now
        }
        if (allowed()) manager.notify(tag, PROGRESS_ID, notification())
    }

    fun progressNotification(title: String, publicText: Int, done: Int, total: Int, bytesDone: Long, bytesTotal: Long, cancel: PendingIntent? = null): Notification {
        val text = Words.text(
            context, R.string.sync_progress_text, "done" to done, "total" to total,
            "sent" to Formatter.formatShortFileSize(context, bytesDone), "size" to Formatter.formatShortFileSize(context, bytesTotal),
        )
        // In thousandths: a file can be larger than an Int counts.
        val part = if (bytesTotal > 0) (bytesDone * 1000 / bytesTotal).toInt().coerceIn(0, 1000) else 0
        return builder(PROGRESS, title, text, publicText)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(1000, part, bytesTotal <= 0)
            .apply {
                if (cancel != null) {
                    addAction(Notification.Action.Builder(null, Words.text(context, R.string.upload_cancel), cancel).build())
                }
            }
            .build()
    }

    fun progressDone(tag: String) = manager.cancel(tag, PROGRESS_ID)

    /** A line that says how it ended: [needsPerson] picks the channel. */
    fun outcome(tag: String, title: String, text: String, publicText: Int, needsPerson: Boolean) {
        if (!allowed()) return
        val notification = builder(if (needsPerson) PROBLEMS else PROGRESS, title, text, publicText)
            .setCategory(Notification.CATEGORY_STATUS)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        manager.notify(tag, OUTCOME_ID, notification)
    }

    fun outcomeGone(tag: String) = manager.cancel(tag, OUTCOME_ID)

    /** Every outcome whose tag begins with [start]. */
    fun outcomesGone(start: String) {
        for (shown in manager.activeNotifications) if (shown.id == OUTCOME_ID && shown.tag.orEmpty().startsWith(start)) outcomeGone(shown.tag)
    }

    private fun builder(channel: String, title: String, text: String, publicText: Int): Notification.Builder {
        val icon = if (channel == PROGRESS) android.R.drawable.stat_sys_upload else android.R.drawable.stat_notify_error
        val public = Notification.Builder(context, channel)
            .setSmallIcon(icon)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(Words.text(context, publicText))
            .build()
        return Notification.Builder(context, channel)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openApp())
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
    }

    private fun openApp(): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    companion object {
        const val PROGRESS = "transfer-progress"
        const val PROBLEMS = "transfer-problems"
        const val PROGRESS_ID = 21
        const val OUTCOME_ID = 22
    }
}
