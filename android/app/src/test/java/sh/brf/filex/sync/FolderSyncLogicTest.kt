package sh.brf.filex.sync

import io.github.mgarmash.filex.data.db.BaselineRow
import io.github.mgarmash.filex.model.AccountId
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The folder keys' store, the deletion hold and the Files app's view of a locked account. */
class FolderSyncLogicTest {

    /** Seals by reversing the bytes, refusing any other associated data than the one it sealed with. */
    private class FakeSealer : Sealer {
        override fun seal(plain: ByteArray, aad: ByteArray): String =
            String(aad, Charsets.UTF_8).hashCode().toString() + ":" + String(plain.reversedArray(), Charsets.UTF_8)

        override fun open(sealed: String, aad: ByteArray): ByteArray? {
            val (tag, body) = sealed.split(':', limit = 2)
            if (tag != String(aad, Charsets.UTF_8).hashCode().toString()) throw IllegalStateException("aad")
            return body.toByteArray(Charsets.UTF_8).reversedArray()
        }
    }

    private class MapStore : KeyValueStore {
        val map = LinkedHashMap<String, String>()
        override fun get(key: String) = map[key]
        override fun put(values: Map<String, String?>) {
            for ((k, v) in values) if (v == null) map.remove(k) else map[k] = v
        }
        override fun keys(): Set<String> = map.keys.toSet()
    }

    @Test
    fun folderKeysAreSealedPerFolderAndServer() {
        val store = MapStore()
        val keys = SyncKeys(store, FakeSealer())
        keys.put("acc", 7, "https://files.example.org", "fx_seven", 42)
        keys.put("acc", 9, "https://files.example.org", "fx_nine", null)
        keys.put("other", 7, "https://files.example.org", "fx_other", 1)
        assertTrue(store.map.values.none { it.contains("fx_seven") })
        assertEquals(FolderKey("fx_seven", 42), keys.read("acc", 7, "https://files.example.org"))
        assertEquals(FolderKey("fx_nine", null), keys.read("acc", 9, "https://files.example.org"))
        // Sealed for another server: not opened.
        assertNull(keys.read("acc", 7, "https://elsewhere.example.org"))
        assertEquals(listOf(7L, 9L), keys.pins("acc"))
        keys.remove("acc", 7)
        assertNull(keys.read("acc", 7, "https://files.example.org"))
        assertEquals(listOf(9L), keys.pins("acc"))
        assertEquals(FolderKey("fx_other", 1), keys.read("other", 7, "https://files.example.org"))
    }

    private val account = AccountId("00000000-0000-4000-8000-000000000002")

    private fun row(rel: String, dir: Boolean = false) = BaselineRow(account, 1, rel, "sig", "rsig", dir)

    @Test
    fun manyDeletionsHereWaitForThePerson() {
        val root = Files.createTempDirectory("guard").toFile()
        try {
            val rows = (1..10).map { row("f$it.txt") } + row("sub", dir = true) + (1..4).map { row("sub/g$it.txt") }
            for (r in rows) {
                val file = File(root, r.rel)
                if (r.isDir) file.mkdirs() else file.apply { parentFile?.mkdirs() }.writeText("x")
            }
            assertEquals(0, DeleteGuard.heldCount(rows, root))
            // Four of fourteen files: a few deletions pass.
            for (i in 1..4) File(root, "f$i.txt").delete()
            assertEquals(0, DeleteGuard.heldCount(rows, root))
            // The subfolder too: 8 of 14 files, more than half.
            File(root, "sub").deleteRecursively()
            assertEquals(8, DeleteGuard.heldCount(rows, root))
            assertEquals(9, DeleteGuard.missing(rows, root).size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun theHoldThresholds() {
        assertFalse(DeleteGuard.holds(4, 4))
        assertTrue(DeleteGuard.holds(5, 10))
        assertFalse(DeleteGuard.holds(5, 11))
        assertFalse(DeleteGuard.holds(24, 1000))
        assertTrue(DeleteGuard.holds(25, 1000))
    }

    @Test
    fun aLockedAccountShowsOnlyWhileOpen() {
        var now = 0L
        val lock = LockState(clock = { now }, relockAfterMs = 300_000)
        assertTrue("an account without the lock always shows", lock.shows("a", locked = false))
        assertFalse("after a restart a locked account is hidden", lock.shows("b", locked = true))
        lock.opened("b")
        assertTrue(lock.shows("b", locked = true))
        assertFalse(lock.shows("c", locked = true))
        lock.background()
        now += 299_000
        assertTrue(lock.shows("b", locked = true))
        now += 1_000
        assertFalse("hidden once the app has been away for the relock time", lock.shows("b", locked = true))
        lock.foreground()
        assertFalse(lock.shows("b", locked = true))
        lock.opened("b")
        lock.background()
        now += 10_000
        lock.foreground()
        assertTrue("a short trip away keeps it open", lock.shows("b", locked = true))
        lock.closed("c")
        assertTrue(lock.shows("b", locked = true))
        lock.closed("b")
        assertFalse(lock.shows("b", locked = true))
        lock.opened("b")
        lock.opened(null)
        assertFalse("opening another account closes it", lock.shows("b", locked = true))
    }
}
