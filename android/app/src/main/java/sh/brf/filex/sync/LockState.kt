package sh.brf.filex.sync

/**
 * Whether the Files app may show an account's kept folders.
 *
 * An account without the app's lock is always shown. An account behind it
 * only while it is open in the app: from the moment its lock opens until it
 * is locked again, another account is opened, or the app has been in the
 * background for [relockAfterMs] (the page relocks after the same time, see
 * src/main.ts RELOCK_AFTER_MS). Nothing here survives the process, so after
 * a restart a locked account is hidden until its lock opens again.
 */
class LockState(
    private val clock: () -> Long,
    private val relockAfterMs: Long = RELOCK_AFTER_MS,
) {
    private var open: String? = null
    private var backgroundSince: Long? = null

    /** The lock of [account] opened (null: no account is open). */
    @Synchronized
    fun opened(account: String?) {
        open = account
    }

    /** [account] was locked or signed out (null: whichever was open). */
    @Synchronized
    fun closed(account: String?) {
        if (account == null || account == open) open = null
    }

    @Synchronized
    fun background() {
        backgroundSince = clock()
    }

    @Synchronized
    fun foreground() {
        expire()
        backgroundSince = null
    }

    @Synchronized
    fun shows(account: String, locked: Boolean): Boolean {
        if (!locked) return true
        expire()
        return open == account
    }

    private fun expire() {
        val since = backgroundSince ?: return
        if (clock() - since >= relockAfterMs) open = null
    }

    companion object {
        const val RELOCK_AFTER_MS = 5L * 60L * 1000L
    }
}
