package sh.brf.filex.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignOutsTest {
    private val outs = SignOuts()

    private fun writes(account: String, since: Int): Boolean = runBlocking {
        try {
            outs.keep(account, since) { true }
        } catch (gone: FolderSyncException) {
            false
        }
    }

    @Test
    fun nothingIsWrittenOnceSignedOut() = runBlocking {
        val since = outs.count("a")
        assertTrue(writes("a", since))
        outs.signOut("b") { }
        assertTrue("another account's sign-out", writes("a", since))
        outs.signOut("a") { }
        assertFalse(writes("a", since))
        assertTrue("signed in again", writes("a", outs.count("a")))
    }

    @Test
    fun whatStartsDuringASignOutWritesNothing() = runBlocking {
        withTimeout(10_000) {
            val server = CompletableDeferred<Unit>()
            val leaving = launch { outs.signOut("a") { server.await() } }
            while (outs.count("a") == 0) yield()
            val since = outs.count("a")
            assertFalse("while it goes on", writes("a", since))
            assertTrue("another account does not wait for it", writes("b", outs.count("b")))
            server.complete(Unit)
            leaving.join()
            assertFalse("and after it", writes("a", since))
        }
    }

    @Test
    fun aSignOutThatFailsEnds() = runBlocking {
        assertTrue(runCatching { outs.signOut("a") { error("the disk") } }.isFailure)
        assertEquals(true, writes("a", outs.count("a")))
    }
}
