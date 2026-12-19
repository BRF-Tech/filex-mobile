package sh.brf.filex.device

import android.app.Notification
import android.app.NotificationManager
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.mgarmash.filex.model.RemotePath
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import sh.brf.filex.sync.SyncNotifier

/**
 * The folder sync has two notification channels of its own, and a
 * long sync shows its progress on the first, without the folder's name on the
 * lock screen.
 */
@RunWith(AndroidJUnit4::class)
class NotificationsTest {
    @Before
    fun setUp() {
        DeviceEnv.requireServer()
        grantNotifications()
    }

    @Test
    fun twoChannels() {
        DeviceEnv.sync
        val ours = notifications().notificationChannels.filter { it.id.startsWith("folder-sync") }.associateBy { it.id }
        assertEquals(setOf(SyncNotifier.PROGRESS, SyncNotifier.PROBLEMS), ours.keys)
        assertEquals(NotificationManager.IMPORTANCE_LOW, ours.getValue(SyncNotifier.PROGRESS).importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, ours.getValue(SyncNotifier.PROBLEMS).importance)
        for (channel in ours.values) assertTrue("${channel.id} has a name", channel.name.isNotBlank())
    }

    @Test
    fun aLongSyncShowsItsProgress() {
        val person = Person.create("progress")
        try {
            // More than 20 files: the sync says how far it is.
            val name = unique("dt-progress")
            val folder = RemotePath(person.storage, name)
            val block = ByteArray(512 * 1024) { (it % 251).toByte() }
            runBlocking { person.api.mkdir(folder) }
            for (i in 1..30) person.upload(folder, "part-$i.bin", block)

            val result = DeviceEnv.sync.keep(person.account, DeviceEnv.server, person.token, folder.toString(), "Device test")
            val kept = Kept(person, folder, result.getLong("pinId"))
            var seen: StatusBarNotification? = null
            val end = SystemClock.elapsedRealtime() + 180_000
            while (SystemClock.elapsedRealtime() < end) {
                seen = seen ?: shownFor(kept).firstOrNull { it.notification.channelId == SyncNotifier.PROGRESS }
                if (kept.pin()?.lastSuccessAt != null) break
                Thread.sleep(25)
            }
            assertNotNull("the first sync of 30 files ended", kept.pin()?.lastSuccessAt)
            val progress = assertNotNullAnd("a progress notification while it ran", seen)
            val n = progress.notification
            assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
            val lockScreen = assertNotNullAnd("a lock-screen version", n.publicVersion)
            val publicText = "${lockScreen.extras.getCharSequence(Notification.EXTRA_TITLE)} ${lockScreen.extras.getCharSequence(Notification.EXTRA_TEXT)}"
            assertFalse("the lock screen does not name the folder: $publicText", publicText.contains(name))
            assertTrue("the notification itself names it", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains(name))

            // Once the sync is over the progress goes away.
            eventually("the progress notification gone", 30) {
                if (shownFor(kept).none { it.notification.channelId == SyncNotifier.PROGRESS }) true else null
            }
        } finally {
            person.forgetHere()
        }
    }

    private fun <T : Any> assertNotNullAnd(what: String, value: T?): T = value ?: throw AssertionError(what)
}
