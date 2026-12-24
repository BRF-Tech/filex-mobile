package sh.brf.filex.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.mgarmash.filex.model.RemotePath
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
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
import sh.brf.filex.sync.FolderSyncException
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

    private fun race(tag: String, work: (account: String, server: String, person: Person, folder: RemotePath) -> Unit): String {
        val person = Person.create(tag)
        val made = AtomicReference<String>()
        val asked = CountDownLatch(1)
        val signedOut = CountDownLatch(1)
        val server = between { request, pass ->
            pass().also { reply ->
                if (request.method == "POST" && request.path == "/api/tokens" && asked.count > 0) {
                    made.set(FolderCredentials.parseMinted(requireNotNull(reply.getBody()).readUtf8())?.token)
                    asked.countDown()
                    signedOut.await(60, TimeUnit.SECONDS)
                }
            }
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        try {
            val folder = person.folder(unique("dt-$tag"), mapOf("a.txt" to text("there")))
            val ended = AtomicReference<Throwable>()
            val working = Thread { runCatching { work(account, address, person, folder) }.onFailure(ended::set) }.apply { start() }
            assertTrue("a key is asked for", asked.await(60, TimeUnit.SECONDS))
            val id = requireNotNull(sync.accountId(account))
            val key = requireNotNull(made.get()) { "no key in the answer" }
            assertNull("the key works", refusal(key))
            sync.forget(account, person.token)
            signedOut.countDown()
            working.join(60_000)
            assertFalse(working.isAlive)
            assertTrue("it says that it did not work: ${ended.get()}", ended.get() is FolderSyncException)
            assertEquals("no key on the phone", emptySet<Long>(), sync.keys.pins(id.value).toSet())
            assertEquals("and none on the server", 401, refusal(key))
            assertNull("no row", runBlocking { sync.database.accountDao().get(id) })
            assertNull(sync.accountId(account))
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

    @Test
    fun keepingAFolder() {
        race("keepkey") { account, server, person, folder -> sync.keep(account, server, person.token, folder.toString(), "Device test") }
    }

    @Test
    fun turningTheCameraBackupOn() {
        val account = race("backupkey") { account, server, person, folder ->
            BackupCenter.get(DeviceEnv.context).set(account, server, person.token, BackupSettings(enabled = true, folder = folder.toString()))
        }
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
