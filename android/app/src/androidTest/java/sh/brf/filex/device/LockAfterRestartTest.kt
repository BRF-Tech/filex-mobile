package sh.brf.filex.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The lock across a restart: run in a process of its own after LockTest
 * (scripts/device-test.mjs starts each test class anew, and `am instrument`
 * stops the app first). Nothing of the open lock survives the process, so
 * LockTest's locked account is hidden until its lock opens again; the account
 * without a lock shows as before.
 */
@RunWith(AndroidJUnit4::class)
class LockAfterRestartTest {
    @Before
    fun setUp() = DeviceEnv.requireServer()

    @Test
    fun aRestartLocksTheAccount() {
        val state = LockTest.state()
        val locked = requireNotNull(state.getString("locked", null)) { "run LockTest first, in its own process" }
        val other = requireNotNull(state.getString("other", null))
        try {
            assertNull("after a restart the locked account is hidden", rootOf(state.getString("lockedEmail", null)))
            assertNotNull("the account without the lock shows", rootOf(state.getString("otherEmail", null)))
            DeviceEnv.sync.lock.opened(locked)
            assertNotNull("its lock opened: shown", rootOf(state.getString("lockedEmail", null)))
        } finally {
            runCatching { DeviceEnv.sync.forget(locked, null) }
            runCatching { DeviceEnv.sync.forget(other, null) }
            state.edit().clear().commit()
        }
    }

    private fun rootOf(email: String?) = Docs.roots().firstOrNull { it.summary == email }
}
