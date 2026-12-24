package sh.brf.filex.device

import android.Manifest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.mgarmash.filex.data.db.PinStatus
import io.github.mgarmash.filex.model.RemotePath
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import sh.brf.filex.LocalNetwork
import sh.brf.filex.backup.BackupCenter
import sh.brf.filex.backup.BackupRun
import sh.brf.filex.backup.BackupSettings
import sh.brf.filex.sync.FolderDocumentsProvider
import sh.brf.filex.sync.FolderSchedule
import sh.brf.filex.sync.FolderSync
import sh.brf.filex.transfer.BackgroundStore
import sh.brf.filex.transfer.UploadCenter
import sh.brf.filex.transfer.UploadSchedule

/**
 * The background work on Android 17 with the local network permission taken
 * away (scripts/local-network-test.mjs runs it). Taking a permission from an
 * app ends its process, and the test's with it, so the refusal is held in
 * place of the real one here: the test starts without the permission, on
 * rows written as the app writes them, and then gives it.
 */
@RunWith(AndroidJUnit4::class)
class LocalNetworkTest {
    private val context get() = DeviceEnv.context
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation

    @Before
    fun setUp() {
        DeviceEnv.requireServer()
        Assume.assumeTrue("Android 17 has the permission", android.os.Build.VERSION.SDK_INT >= 37)
        grantNotifications()
        automation.grantRuntimePermission(context.packageName, Manifest.permission.READ_MEDIA_IMAGES)
        automation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_MEDIA_LOCATION)
    }

    @Test
    fun workStopsWithoutThePermissionSaysSoOnceAndGoesOnWithIt() {
        assertFalse("starts without the permission", LocalNetwork.allowed(context))
        assertTrue(LocalNetwork.blocked(context, DeviceEnv.server))
        assertFalse("an internet address", LocalNetwork.blocked(context, "https://203.0.113.7"))
        assertFalse("this phone", LocalNetwork.blocked(context, "http://127.0.0.1:5212"))

        theFilesAppSaysWhyAtOnce()

        // An account whose rows are here and whose server cannot be reached yet.
        val account = "${DeviceEnv.server}|held@example.org"
        val folder = RemotePath("Files", "Held")
        registry(account)
        BackgroundStore.get(context).addUpload(account, folder.toString(), "held.txt", android.net.Uri.fromFile(File(context.cacheDir, "held.txt").apply { writeText("held") }).toString(), 4, 0, UploadCenter.FIRST_SLOT - 1)
        val began = android.os.SystemClock.elapsedRealtime()
        // True: nothing for Android to run again, although the file is still there.
        assertTrue("the uploads wait for the person", runBlocking { UploadCenter.get(context).drain {} })
        assertEquals("the file is kept", 1, BackgroundStore.get(context).uploadsOf(account).size)

        context.getSharedPreferences("filex.backup", android.content.Context.MODE_PRIVATE).edit()
            .putString("on|$account", "1").putString("folder|$account", folder.toString()).commit()
        assertEquals("the backup does not try again by itself", BackupRun.Outcome.DONE, runBlocking { BackupRun(context).run(account) })
        assertTrue("the page is told why", BackupCenter.get(context).state(account).getBoolean("localNetwork"))
        assertTrue("no connection was tried", android.os.SystemClock.elapsedRealtime() - began < 15_000)
        val told = eventually("one notification") { notifications().activeNotifications.filter { it.tag == "local-network" }.takeIf { it.size == 1 } }
        val at = told.single().postTime
        runBlocking { BackupRun(context).run(account) }
        assertEquals("told once", at, notifications().activeNotifications.single { it.tag == "local-network" }.postTime)
        val waiting = "the notification"
        fun posted() = notifications().activeNotifications.any { it.tag == "local-network" }
        val looks = context.getSystemService(android.app.job.JobScheduler::class.java).forNamespace("filex.uploads")
        assertNotNull("a look at other networks waits its turn", looks.getPendingJob(UploadSchedule.LOOK))
        assertTrue("the uploads still wait", UploadCenter.get(context).resume())

        // The server reached another way (a public address): nothing waits, without the app being opened.
        assertFalse(LocalNetwork.stops(context, account, "https://203.0.113.7"))
        eventually("$waiting is gone") { if (!posted()) true else null }
        val fileServer = context.getSharedPreferences("filex.sync", android.content.Context.MODE_PRIVATE)
        fileServer.edit().putString("s.$ID", "https://203.0.113.7").commit()
        assertFalse("the uploads start", UploadCenter.get(context).resume())
        fileServer.edit().putString("s.$ID", DeviceEnv.server).commit()
        UploadSchedule.cancel(context)

        // An account that leaves the phone takes the notification with it, but not while another one waits.
        assertTrue(LocalNetwork.stops(context, account, DeviceEnv.server))
        assertTrue(LocalNetwork.stops(context, "another", DeviceEnv.server))
        eventually("$waiting is back") { if (posted()) true else null }
        LocalNetwork.forget(context, "another")
        assertTrue("one still waits", posted())
        FolderSync.get(context).forget(account, null)
        eventually("$waiting is gone with the account") { if (!posted()) true else null }

        // Allowed again: what the page shows of a stopped backup is no longer the old reason.
        registry(account)
        context.getSharedPreferences("filex.backup", android.content.Context.MODE_PRIVATE).edit()
            .putString("on|$account", "1").putString("folder|$account", folder.toString()).commit()
        runBlocking { BackupRun(context).run(account) }
        assertTrue(BackupCenter.get(context).state(account).getBoolean("localNetwork"))

        automation.grantRuntimePermission(context.packageName, LocalNetwork.PERMISSION)
        assertFalse(LocalNetwork.blocked(context, DeviceEnv.server))
        assertTrue("what stopped goes on", LocalNetwork.regained(context))
        assertFalse("once", LocalNetwork.regained(context))
        BackupCenter.get(context).goOn()
        assertFalse("the old reason is gone", BackupCenter.get(context).state(account).getBoolean("localNetwork"))
        FolderSync.get(context).forget(account, null)
        eventually("the notification is gone") { if (notifications().activeNotifications.none { it.tag == "local-network" }) true else null }

        // And with it the same work reaches the server.
        val person = Person.create("local")
        try {
            val kept = person.keep(unique("Home"), mapOf("a.txt" to text("a")))
            kept.awaitIdle()
            assertEquals(PinStatus.IDLE, kept.pin()?.status)
            assertTrue(WorkManager.getInstance(context).getWorkInfosForUniqueWork(FolderSchedule.name(kept.accountId, kept.pinId)).get().none { it.state == WorkInfo.State.RUNNING })
            val folderThere = RemotePath(person.storage, unique("Camera"))
            BackupCenter.get(context).set(person.account, DeviceEnv.server, person.token, BackupSettings(enabled = true, folder = folderThere.toString(), wifiOnly = false))
            eventually("the backup is well") { if (!BackupCenter.get(context).state(person.account).getBoolean("localNetwork")) true else null }
        } finally {
            person.forgetHere()
        }
    }

    /** The server in the Files app: its folder says why it is empty, before the system gives up on it, and a save waits. */
    private fun theFilesAppSaysWhyAtOnce() {
        val account = "${DeviceEnv.server}|files@example.org"
        signedInHere(account, "not-a-key")
        val sync = FolderSync.get(context)
        val id = requireNotNull(sync.accountId(account))
        val why = context.getString(sh.brf.filex.R.string.files_local_network)
        val folder = RemotePath("Files", "Held")
        val began = android.os.SystemClock.elapsedRealtime()
        try {
            val root = Docs.roots().single { it.summary == "files@example.org" }
            assertEquals("the storages", why, Docs.error(root.documentId))
            val shown = FolderDocumentsProvider.serverId(id, folder)
            assertEquals("a folder", why, Docs.error(shown))
            val opened = runCatching { Docs.read(FolderDocumentsProvider.serverId(id, folder.child("a.txt"))) }.exceptionOrNull()
            assertTrue("a file: $opened", opened is java.io.FileNotFoundException)
            assertTrue("none of them waited for the network", android.os.SystemClock.elapsedRealtime() - began < 8_000)

            val edit = sync.files.edits.begin(id, folder.child("a.txt"), "1:1", null)
            edit.content.writeText("saved")
            sync.files.edits.close(edit)
            assertFalse("the save waits", runBlocking { sync.files.send() })
            assertNotNull("and is kept", sync.files.edits.latest(id, folder.child("a.txt")))
            eventually("the person is told") { if (notifications().activeNotifications.any { it.tag == "local-network" }) true else null }
        } finally {
            sync.forget(account, null)
        }
        eventually("the notification left with the account") { if (notifications().activeNotifications.none { it.tag == "local-network" }) true else null }
    }

    /** The account's lines in FolderSync's registry, as ensureAccount writes them. */
    private fun registry(account: String) {
        val id = ID
        val digest = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(account.toByteArray(Charsets.UTF_8)))
        context.getSharedPreferences("filex.sync", android.content.Context.MODE_PRIVATE).edit()
            .putString("id.$digest", id).putString("a.$id", account).putString("s.$id", DeviceEnv.server).commit()
    }

    private companion object {
        const val ID = "00000000-0000-4000-8000-000000000017"
    }
}
