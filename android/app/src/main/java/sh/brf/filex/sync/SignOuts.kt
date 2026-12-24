package sh.brf.filex.sync

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * How often each account was signed out since this process began. Work that
 * asks the server something for an account takes the [count] before it starts
 * and writes what it got through [keep]: a sign-out takes away what was
 * written before it, and nothing is written during it or after. One account
 * never waits for another.
 */
class SignOuts {
    private class State {
        val lock = Mutex()

        @Volatile
        var count = 0

        /** Sign-outs going on now. */
        var leaving = 0
    }

    private val states = ConcurrentHashMap<String, State>()

    private fun of(account: String): State = states[account] ?: State().let { states.putIfAbsent(account, it) ?: it }

    fun count(account: String): Int = states[account]?.count ?: 0

    /** Throws, with [work] not done, when the person signed out [since]. ⚠ A sign-out waits for [work]: nothing slow, and no server, in it. */
    suspend fun <T> keep(account: String, since: Int, work: suspend () -> T): T {
        val state = of(account)
        return state.lock.withLock {
            if (state.leaving > 0 || state.count != since) throw FolderSyncException("failed", "the account was signed out meanwhile")
            work()
        }
    }

    /** [work] takes the account's things away; what began before it ended writes nothing. */
    suspend fun <T> signOut(account: String, work: suspend () -> T): T {
        val state = of(account)
        state.lock.withLock {
            state.count++
            state.leaving++
        }
        try {
            return work()
        } finally {
            state.lock.withLock {
                state.count++
                state.leaving--
            }
        }
    }
}
