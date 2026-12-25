package sh.brf.filex.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.mgarmash.filex.model.RemotePath
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import sh.brf.filex.backup.BackupCenter
import sh.brf.filex.backup.BackupSettings
import sh.brf.filex.sync.FolderCredentials
import sh.brf.filex.sync.FolderSync
import sh.brf.filex.sync.FolderSyncException
import sh.brf.filex.sync.Revocation
import sh.brf.filex.transfer.BackgroundStore
import sh.brf.filex.transfer.ServerCalls
import sh.brf.filex.transfer.ServerException
import sh.brf.filex.transfer.UploadCenter

/** The person signs out while the server makes a key for the account: the phone keeps nothing of it, and the server ends the key. */
@RunWith(AndroidJUnit4::class)
class KeyRaceTest {
    @Before
    fun setUp() {
        DeviceEnv.requireServer()
        grantNotifications()
    }

    private val sync get() = DeviceEnv.sync

    /**
     * [work] asks for a key, and the answer waits until the person has signed
     * out. [before] is done first. [again]: the person signs in once more and
     * does the same before the answer comes. [away]: the server cannot be
     * reached any more once it answered.
     */
    private fun race(
        tag: String,
        before: (account: String, server: String, person: Person, folder: RemotePath) -> Unit = { _, _, _, _ -> },
        again: Boolean = false,
        away: Boolean = false,
        work: (account: String, server: String, person: Person, folder: RemotePath) -> Unit,
    ): String {
        val person = Person.create(tag)
        val made = AtomicReference<FolderCredentials.Minted>()
        val ready = AtomicBoolean()
        val asked = CountDownLatch(1)
        val signedOut = CountDownLatch(1)
        val server = between { request, pass ->
            if (away && made.get() != null && request.method == "DELETE") return@between MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            pass().also { reply ->
                if (request.method == "POST" && request.path == "/api/tokens" && ready.compareAndSet(true, false)) {
                    made.set(FolderCredentials.parseMinted(requireNotNull(reply.getBody()).readUtf8()))
                    asked.countDown()
                    signedOut.await(60, TimeUnit.SECONDS)
                }
            }
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        try {
            val folder = person.folder(unique("dt-$tag"), mapOf("a.txt" to text("there")))
            before(account, address, person, folder)
            ready.set(true)
            val ended = AtomicReference<Throwable>()
            val working = Thread { runCatching { work(account, address, person, folder) }.onFailure(ended::set) }.apply { start() }
            assertTrue("a key is asked for", asked.await(60, TimeUnit.SECONDS))
            val id = requireNotNull(sync.accountId(account))
            val minted = requireNotNull(made.get()) { "no key in the answer" }
            val key = minted.token
            assertNull("the key works", refusal(key))
            sync.forget(account, person.token)
            assertNull(sync.accountId(account))
            if (again) work(account, address, person, folder)
            signedOut.countDown()
            working.join(60_000)
            assertFalse(working.isAlive)
            assertTrue("it says that it did not work: ${ended.get()}", ended.get() is FolderSyncException)
            assertEquals("no key on the phone", emptySet<Long>(), sync.keys.pins(id.value).toSet())
            assertNull("no row", runBlocking { sync.database.accountDao().get(id) })
            if (away) {
                assertNull("the server was not told", refusal(key))
                val said = shell("logcat -d -s filex-sync:W")
                assertTrue(said, said.contains("could not be given back"))
                assertFalse("never the key itself", said.contains(key))
                assertEquals(Revocation.REVOKED, sync.credentials.revoke(DeviceEnv.server, key, minted.id, person.token))
            }
            assertEquals("and none on the server", 401, refusal(key))
            if (again) {
                val now = requireNotNull(sync.accountId(account)) { "the new sign-in is gone" }
                val slots = sync.keys.pins(now.value)
                assertEquals("one key of the new sign-in", 1, slots.size)
                assertNull("and it works", refusal(requireNotNull(sync.keys.read(now.value, slots.single(), address)).token))
            } else {
                assertNull(sync.accountId(account))
            }
            return account
        } finally {
            signedOut.countDown()
            runCatching { sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    /** What the server says to a key, null when it takes it. */
    private fun refusal(key: String): Int? = try {
        ServerCalls(sync.http, sync.userAgent).json("GET", DeviceEnv.server, "api/auth/me", key)
        null
    } catch (error: ServerException) {
        error.status
    }

    /** Turned off while the server is away: the key it could not end is said, and ended once it is back. */
    @Test
    fun theBackupTurnedOffWhileTheServerIsAway() {
        val person = Person.create("backupaway")
        val away = AtomicBoolean()
        val server = between { _, pass ->
            if (away.get()) MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) else pass()
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        val center = BackupCenter.get(DeviceEnv.context)
        try {
            val on = BackupSettings(enabled = true, folder = "${person.storage}://${unique("dt-away")}")
            center.set(account, address, person.token, on)
            val id = requireNotNull(sync.accountId(account))
            val key = requireNotNull(sync.keys.read(id.value, BackupCenter.KEY_SLOT, address)).token
            assertFalse(center.state(account).getBoolean("keyLeft"))

            away.set(true)
            center.set(account, address, person.token, on.copy(enabled = false))
            assertEquals("off", center.state(account).getString("state"))
            assertTrue("it says that the key is left", center.state(account).getBoolean("keyLeft"))
            assertNull("the backup's own place is free", sync.keys.read(id.value, BackupCenter.KEY_SLOT, address))
            assertNull("the server still takes it", refusal(key))
            center.endLeft(account, person.token)
            assertTrue("still away", center.state(account).getBoolean("keyLeft"))

            away.set(false)
            center.endLeft(account, person.token)
            assertFalse(center.state(account).getBoolean("keyLeft"))
            assertEquals(401, refusal(key))
            assertEquals(emptyList<Long>(), sync.keys.pins(id.value))
        } finally {
            away.set(false)
            runCatching { sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    /** The settings are looked at while the server takes its time over the key that is left: nobody waits, and the page hears how it ended. */
    @Test
    fun aLeftKeyIsTriedBehindTheSettings() {
        val person = Person.create("backupslow")
        val away = AtomicBoolean()
        val hold = AtomicBoolean()
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val asks = AtomicInteger()
        val server = between { request, pass ->
            if (away.get()) return@between MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            if (hold.get() && request.method == "DELETE") {
                asks.incrementAndGet()
                asked.countDown()
                answer.await(60, TimeUnit.SECONDS)
            }
            pass()
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        val center = BackupCenter.get(DeviceEnv.context)
        val before = center.listener
        try {
            val on = BackupSettings(enabled = true, folder = "${person.storage}://${unique("dt-slow")}")
            center.set(account, address, person.token, on)
            val id = requireNotNull(sync.accountId(account))
            val key = requireNotNull(sync.keys.read(id.value, BackupCenter.KEY_SLOT, address)).token
            away.set(true)
            center.set(account, address, person.token, on.copy(enabled = false))
            hold.set(true)
            away.set(false)

            val ended = CountDownLatch(1)
            center.listener = { if (it.getString("accountId") == account && !it.getBoolean("keyLeft")) ended.countDown() }
            center.tryLeft(account, person.token)
            assertTrue("it is tried", asked.await(30, TimeUnit.SECONDS))
            assertTrue("the server has not answered", center.state(account).getBoolean("keyLeft"))
            center.tryLeft(account, person.token)
            assertFalse("it is not said to have ended", ended.await(2, TimeUnit.SECONDS))
            assertEquals("a second look asks no second time", 1, asks.get())

            answer.countDown()
            assertTrue("the page hears that it ended", ended.await(30, TimeUnit.SECONDS))
            assertFalse(center.state(account).getBoolean("keyLeft"))
            assertEquals(401, refusal(key))
        } finally {
            answer.countDown()
            away.set(false)
            center.listener = before
            runCatching { sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    private fun keep(account: String, server: String, person: Person, folder: RemotePath) {
        sync.keep(account, server, person.token, folder.toString(), "Device test")
    }

    @Test
    fun keepingAFolder() {
        race("keepkey", work = ::keep)
    }

    @Test
    fun keepingAFolderAndSignedInAgain() {
        race("keepagain", again = true, work = ::keep)
    }

    @Test
    fun keepingAFolderWithTheServerGone() {
        race("keepaway", away = true, work = ::keep)
    }

    @Test
    fun aNewKeyForAFolder() {
        race("resumekey", before = ::keep) { account, server, person, _ ->
            val id = requireNotNull(sync.accountId(account))
            sync.resume(account, server, person.token, sync.keys.pins(id.value).single(), "Device test")
        }
    }

    /** The app ended between the key and the folder: the key goes when the account is opened next. */
    @Test
    fun aKeyWithoutItsFolderIsGivenBack() {
        val person = Person.create("nofolder")
        try {
            val kept = person.keep(unique("dt-nofolder"), emptyMap())
            val id = kept.accountId.value
            val minted = sync.credentials.mint(DeviceEnv.server, person.token, kept.folder, "device test")
            sync.keys.put(id, FolderSync.NEW_KEYS.first, DeviceEnv.server, minted.token, minted.id)
            assertNull("the key works", refusal(minted.token))
            runBlocking { sync.sweepKeys(person.account, person.token) }
            assertEquals(401, refusal(minted.token))
            assertEquals("the folder's own key stays", listOf(kept.pinId), sync.keys.pins(id))
            assertNull(refusal(requireNotNull(sync.keys.read(id, kept.pinId, DeviceEnv.server)).token))
        } finally {
            person.forgetHere()
        }
    }

    /** The app ended after a folder was taken into another one, before the server was told: its key goes when the account is opened next. */
    @Test
    fun theKeyOfAFolderNobodyKeepsIsGivenBack() {
        val person = Person.create("leftkey")
        try {
            val kept = person.keep(unique("dt-leftkey"), emptyMap())
            val id = kept.accountId.value
            val minted = sync.credentials.mint(DeviceEnv.server, person.token, kept.folder, "device test")
            val nobodys = kept.pinId + 1000
            sync.keys.put(id, nobodys, DeviceEnv.server, minted.token, minted.id)
            assertNull("the key works", refusal(minted.token))
            runBlocking { sync.sweepKeys(person.account, person.token) }
            assertEquals(401, refusal(minted.token))
            assertEquals("the folder's own key stays", listOf(kept.pinId), sync.keys.pins(id))
            assertNull(refusal(requireNotNull(sync.keys.read(id, kept.pinId, DeviceEnv.server)).token))
        } finally {
            person.forgetHere()
        }
    }

    /** The folder cannot be written down, and the server does not end the new key: the phone keeps it until it does. */
    @Test
    fun aKeyTheServerDidNotEndStaysToBeEnded() {
        val person = Person.create("notended")
        val deaf = AtomicBoolean(true)
        val server = between { request, pass ->
            if (deaf.get() && request.method == "DELETE") MockResponse().setResponseCode(503) else pass()
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        try {
            val folder = person.folder(unique("dt-notended"), emptyMap())
            sync.know(account, address)
            val id = requireNotNull(sync.accountId(account)).value
            // A file where the folder's copy would go.
            val inTheWay = File(sync.syncDir, "pins/$id/${folder.storage}")
            assertTrue(inTheWay.parentFile!!.mkdirs())
            inTheWay.writeText("in the way")

            assertTrue(runCatching { keep(account, address, person, folder) }.exceptionOrNull() is FolderSyncException)
            val slot = sync.keys.pins(id).single()
            assertTrue("not under a folder's number: $slot", slot in FolderSync.NEW_KEYS)
            val key = requireNotNull(sync.keys.read(id, slot, address)).token
            assertNull("the server still takes it", refusal(key))

            runBlocking { sync.sweepKeys(account, person.token) }
            assertEquals("still not ended, still known", listOf(slot), sync.keys.pins(id))

            deaf.set(false)
            runBlocking { sync.sweepKeys(account, person.token) }
            assertEquals(401, refusal(key))
            assertEquals(emptyList<Long>(), sync.keys.pins(id))

            // And when the server does end it at once, nothing stays.
            assertTrue(runCatching { keep(account, address, person, folder) }.exceptionOrNull() is FolderSyncException)
            assertEquals(emptyList<Long>(), sync.keys.pins(id))
        } finally {
            runCatching { sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    @Test
    fun aKeyThatCannotBeStoredIsGivenBack() {
        val person = Person.create("nostore")
        val folder = person.folder(unique("dt-nostore"), emptyMap())
        val minted = sync.credentials.mint(DeviceEnv.server, person.token, folder, "device test")
        assertNull("the key works", refusal(minted.token))
        val failed = runCatching {
            runBlocking {
                sync.whileSignedIn(person.account, sync.signOuts(person.account), DeviceEnv.server, person.token, minted) { error("no room") }
            }
        }
        assertEquals("no room", failed.exceptionOrNull()?.message)
        assertEquals(401, refusal(minted.token))
    }

    /** The server takes its time over one account's sign-out: another account is worked for meanwhile. */
    @Test
    fun aSlowSignOutHoldsNoOtherAccount() {
        val slow = Person.create("slowout")
        val other = Person.create("otherone")
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val server = between { request, pass ->
            if (request.method == "DELETE") {
                asked.countDown()
                answer.await(90, TimeUnit.SECONDS)
            }
            pass()
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${slow.email}"
        try {
            keep(account, address, slow, slow.folder(unique("dt-slowout"), emptyMap()))
            val leaving = Thread { sync.forget(account, slow.token) }.apply { start() }
            assertTrue("the sign-out ends a key", asked.await(60, TimeUnit.SECONDS))
            val folder = other.folder(unique("dt-otherone"), emptyMap())
            val working = Thread { runCatching { keep(other.account, DeviceEnv.server, other, folder) } }.apply { start() }
            working.join(30_000)
            val done = !working.isAlive
            assertTrue("the sign-out still waits", leaving.isAlive)
            answer.countDown()
            leaving.join(60_000)
            working.join(60_000)
            assertTrue("the other account's folder was kept meanwhile", done)
            assertEquals(1, sync.keys.pins(requireNotNull(sync.accountId(other.account)).value).size)
        } finally {
            answer.countDown()
            runCatching { sync.forget(account, slow.token) }
            other.forgetHere()
            server.shutdown()
        }
    }

    private fun backUp(account: String, server: String, person: Person, folder: RemotePath) {
        BackupCenter.get(DeviceEnv.context).set(account, server, person.token, BackupSettings(enabled = true, folder = folder.toString()))
    }

    @Test
    fun turningTheCameraBackupOnAndSignedInAgain() {
        race("backupagain", again = true, work = ::backUp)
    }

    @Test
    fun turningTheCameraBackupOn() {
        val account = race("backupkey", work = ::backUp)
        val left = BackupCenter.get(DeviceEnv.context).settings(account)
        assertFalse("the backup is off", left.enabled)
        assertEquals("", left.folder)
    }

    @Test
    fun sendingFiles() {
        val dir = File(File(DeviceEnv.context.cacheDir, "share"), UUID.randomUUID().toString())
        assertTrue(dir.mkdirs())
        val file = File(dir, "sent.txt").also { it.writeText("sent") }
        val account = race("sendkey") { account, server, person, folder ->
            UploadCenter.get(DeviceEnv.context).take(account, server, person.token, folder.toString(), listOf(file))
        }
        assertTrue("nothing waits to go up", BackgroundStore.get(DeviceEnv.context).uploadsOf(account).isEmpty())
        assertTrue("the page still has its file", file.exists())
        file.delete()
    }
}
