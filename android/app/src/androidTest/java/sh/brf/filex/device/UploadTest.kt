package sh.brf.filex.device

import android.net.ConnectivityManager
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.getcapacitor.JSObject
import io.github.mgarmash.filex.model.RemotePath
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import sh.brf.filex.sync.FolderSyncException
import sh.brf.filex.sync.Revocation
import sh.brf.filex.transfer.BackgroundStore
import sh.brf.filex.transfer.ServerCalls
import sh.brf.filex.transfer.UploadCenter

/**
 * Uploads a person started, on Android's work without the app's page: a key
 * of their own that goes when they are through, nothing overwritten, and one
 * lost file does not hold up the others. (The same with the process killed in
 * the middle of 1 GB: scripts/device-test.mjs, KILLED.)
 */
@RunWith(AndroidJUnit4::class)
class UploadTest {
    private val center get() = UploadCenter.get(DeviceEnv.context)
    private val store get() = BackgroundStore.get(DeviceEnv.context)

    @Before
    fun setUp() {
        DeviceEnv.requireServer()
        grantNotifications()
    }

    /** A file as "Share to filex" leaves it in the cache. */
    private fun shared(name: String, bytes: ByteArray): File {
        val dir = File(File(DeviceEnv.context.cacheDir, "share"), UUID.randomUUID().toString())
        check(dir.mkdirs())
        return File(dir, name).also { it.writeBytes(bytes) }
    }

    private fun take(person: Person, folder: RemotePath, files: List<File>): JSObject =
        center.take(person.account, DeviceEnv.server, person.token, folder.toString(), files)

    private fun awaitNothingLeft(person: Person) =
        eventually("the uploads of ${person.email} over", 240, step = 1000) { if (store.uploadsOf(person.account).isEmpty()) true else null }

    @Test
    fun sharedFilesGoUpAndTheirKeyGoes() {
        val person = Person.create("upload")
        try {
            val folder = RemotePath(person.storage, unique("dt-upload"))
            runBlocking { person.api.mkdir(folder) }
            person.upload(folder, "note.txt", text("there first"))
            val large = ByteArray(20 * 1024 * 1024) { (it * 31 % 251).toByte() }
            val copies = listOf(shared("note.txt", text("shared")), shared("large.bin", large))
            assertEquals(2, take(person, folder, copies).getInt("started"))
            markLocked(person)
            assertFalse("the cached copies moved out of the cache", copies.any { it.exists() })
            awaitNothingLeft(person)

            assertArrayEquals(text("there first"), person.read(folder.child("note.txt")))
            assertArrayEquals(text("shared"), person.read(folder.child("note (1).txt")))
            assertArrayEquals(large, person.read(folder.child("large.bin")))
            // The phone keeps neither the copies nor the key; on a server where a key
            // cannot revoke itself, once the account is open again.
            val calls = ServerCalls(DeviceEnv.sync.http, DeviceEnv.sync.userAgent)
            val self = calls.json("GET", DeviceEnv.server, "api/files/capabilities", person.token)["token_self_revoke"]
            if (self.toString() != "true") center.opened(person.account, person.token)
            val id = requireNotNull(DeviceEnv.sync.accountId(person.account))
            eventually("the upload key is gone", 60) {
                if (DeviceEnv.sync.keys.pins(id.value).none { it <= UploadCenter.FIRST_SLOT }) true else null
            }
            assertEquals(emptyList<String>(), File(DeviceEnv.context.filesDir, "outbox").list()?.toList().orEmpty())
        } finally {
            person.forgetHere()
        }
    }

    @Test
    fun aLostFileDoesNotHoldUpTheOthers() {
        val person = Person.create("lost")
        try {
            val folder = RemotePath(person.storage, unique("dt-lost"))
            runBlocking { person.api.mkdir(folder) }
            shell("svc wifi disable")
            shell("svc data disable")
            val network = DeviceEnv.context.getSystemService(ConnectivityManager::class.java)
            eventually("no network", 60) { if (network.activeNetwork == null) true else null }
            // Offline nothing starts: the page is told, and keeps the files.
            val offline = shared("offline.txt", text("x"))
            val refused = runCatching { take(person, folder, listOf(offline)) }.exceptionOrNull()
            assertEquals("unreachable", (refused as? FolderSyncException)?.code)
            assertTrue(offline.exists())
            shell("svc wifi enable")
            shell("svc data enable")
            eventually("the network back", 60) { person.names(folder).let { true } }

            store.addUpload(
                person.account, folder.toString(), "gone.txt", "file:///data/data/${DeviceEnv.context.packageName}/files/outbox/none/gone.txt",
                3, 0, UploadCenter.FIRST_SLOT - 500,
            )
            take(person, folder, listOf(shared("kept.txt", text("kept"))))
            awaitNothingLeft(person)
            assertEquals(setOf("kept.txt"), person.names(folder))
        } finally {
            shell("svc wifi enable")
            shell("svc data enable")
            person.forgetHere()
        }
    }

    /**
     * One file waits, and the server has ended its key, as a password change that signs the phones out does.
     * [then] gets the account behind another address, and what the page was told last.
     */
    private fun withAnEndedKey(tag: String, then: (account: String, address: String, person: Person, folder: RemotePath) -> Unit) {
        val person = Person.create(tag)
        val away = AtomicBoolean(true)
        val server = between { request, pass ->
            if (away.get() && request.path.orEmpty().contains("action=upload")) MockResponse().setResponseCode(503) else pass()
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        try {
            val folder = person.folder(unique("dt-$tag"), emptyMap())
            center.take(account, address, person.token, folder.toString(), listOf(shared("only.txt", text("the only copy"))))
            val id = requireNotNull(DeviceEnv.sync.accountId(account))
            val row = store.uploadsOf(account).single()
            val key = requireNotNull(DeviceEnv.sync.keys.read(id.value, row.slot, address))
            assertEquals(Revocation.REVOKED, DeviceEnv.sync.credentials.revoke(DeviceEnv.server, key.token, key.serverId, person.token))
            assertTrue(DeviceEnv.sync.credentials.isRefused(address, key.token))
            val told = AtomicInteger()
            center.listener = { if (!it.optBoolean("active", true)) told.set(it.optInt("refused")) }
            away.set(false)
            center.networkChanged()
            eventually("the person is told", 120) { if (told.get() == 1) true else null }
            assertEquals("its row stays", listOf(row.id), store.uploadsOf(account).map { it.id })
            assertEquals("and the file", "the only copy", File(requireNotNull(Uri.parse(row.source).path)).readText())
            then(account, address, person, folder)
            eventually("the uploads over", 240, step = 1000) { if (store.uploadsOf(account).isEmpty()) true else null }
            assertArrayEquals(text("the only copy"), person.read(folder.child("only.txt")))
        } finally {
            center.listener = null
            runCatching { DeviceEnv.sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    @Test
    fun aFileWhoseKeyEndedGoesOnOnceTheAccountIsOpen() = withAnEndedKey("ended") { account, _, person, _ ->
        center.opened(account, person.token)
    }

    @Test
    fun anotherFileForThatFolderGetsANewKey() = withAnEndedKey("endedtoo") { account, address, person, folder ->
        center.take(account, address, person.token, folder.toString(), listOf(shared("next.txt", text("next"))))
        eventually<Boolean>("the next one too", 240, step = 1000) { if ("next.txt" in person.names(folder)) true else null }
        Unit
    }

    /** Signed out while a file waits: it stays without a key, survives another account's Cancel, and goes only once the same person is back. */
    @Test
    fun aSignOutKeepsWhatWaits() {
        val person = Person.create("leaves")
        val other = Person.create("comes")
        val away = AtomicBoolean(true)
        val server = between { request, pass ->
            if (away.get() && request.path.orEmpty().contains("action=upload")) MockResponse().setResponseCode(503) else pass()
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        val sync = DeviceEnv.sync
        fun signIn(name: String, token: String) {
            sync.know(name, address)
            sync.signedIn(name)
            center.opened(name, token)
        }
        try {
            val folder = person.folder(unique("dt-leaves"), emptyMap())
            center.take(account, address, person.token, folder.toString(), listOf(shared("only.txt", text("the only copy"))))
            val row = store.uploadsOf(account).single()
            val copy = File(requireNotNull(Uri.parse(row.source).path))
            val id = requireNotNull(sync.accountId(account))
            val key = requireNotNull(sync.keys.read(id.value, row.slot, address)).token

            sync.forget(account, person.token, keep = true)
            assertTrue("its key ended", sync.credentials.isRefused(address, key))
            assertEquals(emptyList<Long>(), sync.keys.pins(id.value).toList())
            away.set(false)
            signIn("$address|${other.email}", other.token)
            center.networkChanged()
            center.cancelAll()
            Thread.sleep(5_000)
            assertEquals("its row stays", listOf(row.id), store.uploadsOf(account).map { it.id })
            assertEquals("and the file", "the only copy", copy.readText())
            assertEquals(emptySet<String>(), person.names(folder))

            signIn(account, person.token)
            eventually("it goes on for the same person", 240, step = 1000) { if (store.uploadsOf(account).isEmpty()) true else null }
            assertArrayEquals(text("the only copy"), person.read(folder.child("only.txt")))
        } finally {
            runCatching { sync.forget("$address|${other.email}", other.token) }
            runCatching { sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    /** Signed out and nothing is to stay: the phone keeps no copy of what waited. */
    @Test
    fun aSignOutThatDeletesLeavesNoCopy() {
        val person = Person.create("deletes")
        val server = between { request, pass ->
            if (request.path.orEmpty().contains("action=upload")) MockResponse().setResponseCode(503) else pass()
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        try {
            val folder = person.folder(unique("dt-deletes"), emptyMap())
            center.take(account, address, person.token, folder.toString(), listOf(shared("only.txt", text("not to stay"))))
            val copy = File(requireNotNull(Uri.parse(store.uploadsOf(account).single().source).path))
            assertTrue("it waits", copy.exists())
            DeviceEnv.sync.forget(account, person.token)
            assertTrue(store.uploadsOf(account).isEmpty())
            assertFalse("nor its folder in the outbox", requireNotNull(copy.parentFile).exists())
        } finally {
            runCatching { DeviceEnv.sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    /** What waits is counted: the Connect screen says how much a signed-out account has here. */
    @Test
    fun whatWaitsIsCounted() {
        val person = Person.create("queued")
        try {
            fun queued(account: String) = DeviceEnv.sync.unsentChanges(account).optInt("queued", 0)
            assertEquals(0, queued(person.account))
            for (name in listOf("a.txt", "b.txt")) {
                store.addUpload(
                    person.account, "${person.storage}://", name, "file:///data/data/${DeviceEnv.context.packageName}/files/outbox/none/$name",
                    3, 0, UploadCenter.FIRST_SLOT - 500,
                )
            }
            assertEquals(2, queued(person.account))
            assertEquals("another account's are not this one's", 0, queued(person.account + "x"))
            center.forget(person.account)
            assertEquals(0, queued(person.account))
        } finally {
            person.forgetHere()
        }
    }

    @Test
    fun aPlaceThatHoldsNoFilesIsRefused() {
        val person = Person.create("place")
        try {
            val file = shared("a.txt", text("a"))
            for (place in listOf(".trash", "${person.storage}://.trash", "Nowhere://x")) {
                val refused = runCatching {
                    center.take(person.account, DeviceEnv.server, person.token, place, listOf(file))
                }.exceptionOrNull()
                assertTrue("$place: $refused", refused is FolderSyncException)
                assertTrue("the file stays for another folder", file.exists())
            }
        } finally {
            person.forgetHere()
        }
    }
}
