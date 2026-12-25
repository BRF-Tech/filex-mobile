package sh.brf.filex.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.mgarmash.filex.model.RemotePath
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import sh.brf.filex.sync.FolderSyncException
import sh.brf.filex.transfer.UploadCenter

/**
 * Each kept folder has a server key of its own, listed under the
 * account's API keys. Removing the folder revokes it on the server; so does
 * signing out, for every folder of the account.
 */
@RunWith(AndroidJUnit4::class)
class FolderKeyTest {
    @Before
    fun setUp() = DeviceEnv.requireServer()

    private val api get() = DeviceEnv.api

    /** The folder's listing with a key: what the sync does with it. */
    private fun listWith(key: String, kept: Kept): Int =
        api.call("GET", "/api/files/manager?action=index&path=" + URLEncoder.encode(kept.folder.toString(), "UTF-8"), token = key).first

    @Test
    fun removingAFolderRevokesItsKey() {
        val person = Person.create("key")
        try {
            val kept = person.keep(unique("dt-key"), mapOf("k.txt" to text("k")))
            kept.awaitIdle()
            val key = requireNotNull(DeviceEnv.sync.keys.read(kept.accountId.value, kept.pinId, DeviceEnv.server)) { "no folder key" }
            assertEquals("the folder key opens its folder", 200, listWith(key.token, kept))
            assertTrue("the account's API keys list it", api.call("GET", "/api/tokens", token = person.token).second.contains(kept.folder.toString()))

            val result = DeviceEnv.sync.release(person.account, DeviceEnv.server, person.token, kept.pinId, false)
            assertTrue("removed", result.getBoolean("removed"))
            assertEquals("revoked", result.getString("revoked"))

            assertEquals("the server refuses the folder key", 401, listWith(key.token, kept))
            assertFalse("the account's API keys no longer list it", api.call("GET", "/api/tokens", token = person.token).second.contains(kept.folder.toString()))
            assertNull("no key left on the phone", DeviceEnv.sync.keys.read(kept.accountId.value, kept.pinId, DeviceEnv.server))
            assertNull("the account has no folder in the Files app", Docs.root(person))
        } finally {
            person.forgetHere()
        }
    }

    /** A folder around a kept one takes it in, and the server refuses it a key: what is only on the phone stays. */
    @Test
    fun aFolderThatGetsNoKeyTakesNothingWithIt() {
        val person = Person.create("nokey")
        val sync = DeviceEnv.sync
        val refuses = AtomicBoolean()
        val server = between { request, pass ->
            if (refuses.get() && request.method == "POST" && request.path == "/api/tokens") MockResponse().setResponseCode(403) else pass()
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        try {
            val outer = RemotePath(person.storage, unique("dt-nokey"))
            val inner = outer.child("inner")
            runBlocking {
                person.api.mkdir(outer)
                person.api.mkdir(inner)
            }
            fun keep(folder: RemotePath) = sync.keep(account, address, person.token, folder.toString(), "Device test")
            val pinId = keep(inner).getLong("pinId")
            val id = requireNotNull(sync.accountId(account))
            fun kept() = runBlocking { sync.folderPins(id) }
            eventually("the first sync", 120) { kept().single().lastSuccessAt }
            val only = File(sync.localRoot(kept().single()), "only-here.txt").apply { writeText("not sent") }

            refuses.set(true)
            assertTrue(runCatching { keep(outer) }.exceptionOrNull() is FolderSyncException)
            assertTrue("the file that is only here stays", only.exists())
            assertEquals("its folder is still the one kept", listOf(pinId), kept().map { it.id })
            assertEquals(1, sync.unsentChanges(account).getInt("uploads"))
            val key = requireNotNull(sync.keys.read(id.value, pinId, address)) { "its key is gone" }.token

            refuses.set(false)
            val now = keep(outer).getLong("pinId")
            assertEquals(listOf(now), kept().map { it.id })
            assertEquals("not sent", only.readText())
            assertEquals("one key, the new folder's", listOf(now), sync.keys.pins(id.value))
            assertEquals("the inner one's ended", 401, api.call("GET", "/api/auth/me", token = key).first)
            eventually("it is sent with the new folder", 120) { if ("only-here.txt" in person.names(inner)) true else null }
        } finally {
            runCatching { sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    /** Signed out with a file that is only here: it waits, out of the Files app and without a key, and only for the same person. */
    @Test
    fun whatIsOnlyHereWaitsForTheSameAccount() {
        val person = Person.create("stays")
        val other = Person.create("staysnot")
        val sync = DeviceEnv.sync
        val uploads = UploadCenter.get(DeviceEnv.context)
        fun signIn(who: Person) {
            sync.know(who.account, DeviceEnv.server)
            sync.signedIn(who.account)
            uploads.opened(who.account, who.token)
        }
        fun left() = sync.leftBehind().getJSONArray("accounts").let { all -> (0 until all.length()).map { all.getString(it) } }
        try {
            val same = person.keep(unique("dt-same"), mapOf("a.txt" to text("a")))
            val changed = person.keep(unique("dt-changed"), mapOf("b.txt" to text("b")))
            same.awaitIdle()
            changed.awaitIdle()
            val keys = listOf(same, changed).map { it to requireNotNull(sync.keys.read(it.accountId.value, it.pinId, DeviceEnv.server)).token }
            val gone = same.local("a.txt")
            val only = changed.local("only-here.txt").apply { writeText("the only copy") }

            sync.forget(person.account, person.token, keep = true)
            for ((kept, key) in keys) assertEquals("every key ended", 401, listWith(key, kept))
            assertFalse("what the server has is gone from here", gone.exists())
            assertEquals("the only copy", only.readText())
            assertNull("the Files app shows nothing of it", Docs.root(person))
            assertEquals(listOf(person.account), left())
            assertEquals(1, sync.unsentChanges(person.account).getInt("uploads"))

            signIn(other)
            sync.goOn()
            changed.awaitIdle()
            assertEquals("not sent for somebody else", setOf("b.txt"), person.names(changed.folder))
            assertTrue(only.exists())

            signIn(person)
            assertEquals(emptyList<String>(), left())
            eventually("it goes on for the same person", 120) { if ("only-here.txt" in person.names(changed.folder)) true else null }
            assertArrayEquals(text("the only copy"), person.read(changed.child("only-here.txt")))

            changed.awaitIdle()
            only.writeText("changed again")
            sync.forget(person.account, person.token, keep = true)
            assertEquals(listOf(person.account), left())
            sync.forget(person.account, null)
            assertFalse("deleted when the person says so", only.exists())
            assertEquals(emptyList<String>(), left())
        } finally {
            person.forgetHere()
            other.forgetHere()
        }
    }

    @Test
    fun signingOutRevokesEveryFolderKey() {
        val person = Person.create("signout")
        try {
            val one = person.keep(unique("dt-out-a"), mapOf("a.txt" to text("a")))
            val two = person.keep(unique("dt-out-b"), mapOf("b.txt" to text("b")))
            one.awaitIdle()
            two.awaitIdle()
            val keys = listOf(one, two).map { kept ->
                kept to requireNotNull(DeviceEnv.sync.keys.read(kept.accountId.value, kept.pinId, DeviceEnv.server)).token
            }
            for ((kept, key) in keys) assertEquals("a folder key works before", 200, listWith(key, kept))
            assertEquals("everything is on the server", 0, DeviceEnv.sync.unsentChanges(person.account).getInt("uploads"))
            two.local("only-here.txt").writeText("not sent")
            val unsent = DeviceEnv.sync.unsentChanges(person.account)
            assertEquals("it is counted", 1, unsent.getInt("uploads"))
            assertFalse(unsent.getBoolean("unknown"))
            val result = DeviceEnv.sync.forget(person.account, person.token)
            assertEquals(2, result.getInt("revoked"))
            assertEquals(0, result.getInt("left"))
            for ((kept, key) in keys) assertEquals("the server refuses a folder key", 401, listWith(key, kept))
            assertNull(Docs.root(person))
        } finally {
            person.forgetHere()
        }
    }
}
