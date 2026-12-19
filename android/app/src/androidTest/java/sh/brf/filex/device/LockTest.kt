package sh.brf.filex.device

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.io.FileNotFoundException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import sh.brf.filex.MainActivity
import sh.brf.filex.sync.LockState

/**
 * An account behind the app's lock shows in the Files app only
 * while it is open in the app. It leaves when it is locked, when another
 * account is opened, after five minutes in the background (the real five
 * minutes, through the activity's own pause) and after a restart
 * (LockAfterRestartTest, run in a new process); its folders keep syncing
 * meanwhile, with their own keys.
 */
@RunWith(AndroidJUnit4::class)
class LockTest {
    @Before
    fun setUp() = DeviceEnv.requireServer()

    private val lock get() = DeviceEnv.sync.lock

    @Test
    fun lockedOrAnotherAccountOpenItLeavesAndKeepsSyncing() {
        val locked = Person.create("locked")
        val other = Person.create("other")
        markLocked(locked)
        val kept = locked.keep(unique("dt-lock"), mapOf("before.txt" to text("before")))
        other.keep(unique("dt-other"), mapOf("o.txt" to text("o")))

        // Nobody has opened the lock in this process: hidden; the account without one shows.
        assertNull("a locked account is hidden before its lock opens", Docs.root(locked))
        assertNotNull("an account without the lock shows", Docs.root(other))

        lock.opened(locked.account)
        assertNotNull("open in the app: shown", Docs.root(locked))
        val doc = requireNotNull(Docs.child(Docs.folder(kept), "before.txt"))
        assertArrayEquals(text("before"), Docs.read(doc.documentId))

        // Locked: gone, and its documents no longer open.
        lock.closed(locked.account)
        assertNull("locked: hidden", Docs.root(locked))
        assertThrows(FileNotFoundException::class.java) { Docs.read(doc.documentId) }

        // Still syncing in the background, with the folder's own key.
        kept.awaitIdle()
        locked.upload(kept.folder, "while-locked.txt", text("synced while locked"))
        kept.syncNow()
        kept.awaitLocal("a sync while the account is locked", mapOf("while-locked.txt" to text("synced while locked")))
        assertNull("and still hidden", Docs.root(locked))

        // Another account opened in the app.
        lock.opened(locked.account)
        assertNotNull(Docs.root(locked))
        lock.opened(other.account)
        assertNull("another account open: hidden", Docs.root(locked))
        assertNotNull(Docs.root(other))

        // For LockAfterRestartTest, in the next process.
        state().edit().putString("locked", locked.account).putString("lockedEmail", locked.email)
            .putString("other", other.account).putString("otherEmail", other.email).commit()
    }

    @Test
    fun fiveMinutesInTheBackgroundLockIt() {
        val person = Person.create("relock")
        try {
            markLocked(person)
            person.keep(unique("dt-relock"), mapOf("r.txt" to text("r")))
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            ActivityScenario.launch(MainActivity::class.java).use {
                // The page's start-up first (it opens no account on a fresh install).
                SystemClock.sleep(5_000)
                lock.opened(person.account)
                assertNotNull(Docs.root(person))
                device.pressHome()
                val away = SystemClock.elapsedRealtime()
                device.waitForIdle()

                sleepUntil(away + 60_000)
                assertNotNull("a minute in the background: still shown", Docs.root(person))
                sleepUntil(away + LockState.RELOCK_AFTER_MS + 5_000)
                assertNull("five minutes in the background: hidden", Docs.root(person))

                // Back in the app it stays hidden until the lock opens again.
                // As the launcher does it (an app in the background may not start its own activity).
                shell("am start -W -n ${DeviceEnv.context.packageName}/sh.brf.filex.MainActivity")
                device.waitForIdle()
                SystemClock.sleep(3_000)
                assertNull("back in the app, still locked", Docs.root(person))
                lock.opened(person.account)
                assertNotNull("lock opened: shown", Docs.root(person))
            }
        } finally {
            person.forgetHere()
        }
    }

    private fun sleepUntil(at: Long) {
        val wait = at - SystemClock.elapsedRealtime()
        if (wait > 0) SystemClock.sleep(wait)
    }

    companion object {
        fun state() = DeviceEnv.context.getSharedPreferences("device-test.lock", Context.MODE_PRIVATE)
    }
}
