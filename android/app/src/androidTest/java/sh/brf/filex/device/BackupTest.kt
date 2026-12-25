package sh.brf.filex.device

import android.Manifest
import android.content.ContentValues
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.getcapacitor.JSObject
import io.github.mgarmash.filex.model.RemotePath
import java.security.SecureRandom
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import sh.brf.filex.backup.BackupCenter
import sh.brf.filex.backup.BackupSettings
import sh.brf.filex.sync.FolderSyncException
import sh.brf.filex.sync.Revocation
import sh.brf.filex.transfer.BackgroundStore

/**
 * The camera backup: what is in DCIM, and each new photo, goes to one folder
 * on the server in the background, also while the account is locked, and
 * never over a file that is there.
 */
@RunWith(AndroidJUnit4::class)
class BackupTest {
    private val center get() = BackupCenter.get(DeviceEnv.context)
    private val taken = ArrayList<Uri>()

    @Before
    fun setUp() {
        DeviceEnv.requireServer()
        grantNotifications()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val wanted = if (Build.VERSION.SDK_INT >= 33) {
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION)
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        for (permission in wanted) automation.grantRuntimePermission(DeviceEnv.context.packageName, permission)
    }

    @After
    fun tearDown() {
        for (uri in taken) runCatching { DeviceEnv.context.contentResolver.delete(uri, null, null) }
        shell("dumpsys battery reset")
    }

    /** A photo in the camera's folder. The bytes are what counts here, not that they decode. */
    private fun shoot(name: String, bytes: ByteArray) {
        val resolver = DeviceEnv.context.contentResolver
        val row = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, row)) { "no row for $name" }
        taken.add(uri)
        resolver.openOutputStream(uri)!!.use { it.write(bytes) }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }

    private fun photo(size: Int = 40_000): ByteArray =
        ByteArray(size).also { SecureRandom().nextBytes(it) }.also { byteArrayOf(-1, -40, -1, -32).copyInto(it) }

    private fun turnOn(person: Person, folder: RemotePath, settings: BackupSettings = BackupSettings()) =
        center.set(person.account, DeviceEnv.server, person.token, settings.copy(enabled = true, folder = folder.toString()))

    private fun state(person: Person): JSObject = center.state(person.account)

    private fun Person.awaitPhoto(folder: RemotePath, name: String, bytes: ByteArray, seconds: Int = 240) {
        eventually("$name in $folder", seconds, step = 2000) { if (name in names(folder)) true else null }
        // The server lists a large file once it has all of it, a moment before it is in its
        // place: read then, it ends early. The phone waits for that before it calls it sent.
        eventually("$name sent, as the phone sees it", 60) { if (state(this).getInt("pending") == 0) true else null }
        assertArrayEquals("$name is the photo's own bytes", bytes, read(folder.child(name)))
    }

    @Test
    fun theCameraRollAndEachNewPhotoAreBackedUpAlsoWhileLocked() {
        val person = Person.create("backup")
        try {
            val stem = unique("IMG")
            val first = photo()
            // Over 8 MB: in pieces.
            val large = photo(9 * 1024 * 1024)
            shoot("$stem-a.jpg", first)
            shoot("$stem-big.jpg", large)
            val folder = RemotePath(person.storage, unique("Camera")).child("Test phone")
            turnOn(person, folder, BackupSettings(wifiOnly = false))
            person.awaitPhoto(folder, "$stem-a.jpg", first)
            person.awaitPhoto(folder, "$stem-big.jpg", large)
            eventually("the pass is told as finished") {
                val now = state(person)
                if (now.getString("state") == "idle" && now.getInt("pending") == 0 && now.getInt("uploaded") >= 2) now else null
            }
            assertNotNull(state(person).get("lastRun"))

            // Its key opens the backup's folder only, and cannot delete there.
            val id = requireNotNull(DeviceEnv.sync.accountId(person.account))
            val key = requireNotNull(DeviceEnv.sync.keys.read(id.value, BackupCenter.KEY_SLOT, DeviceEnv.server))
            val confined = DeviceEnv.api.client(key.token)
            val refused = runCatching { kotlinx.coroutines.runBlocking { confined.delete(folder.child("$stem-a.jpg")) } }
            assertTrue("the backup key deleted a photo", refused.isFailure)
            assertTrue("$stem-a.jpg" in person.names(folder))

            // Locked: a new photo wakes the backup by itself.
            markLocked(person)
            val second = photo()
            shoot("$stem-b.jpg", second)
            person.awaitPhoto(folder, "$stem-b.jpg", second, seconds = 420)

            // The app's memory lost (a new install): nothing is sent twice.
            val before = person.names(folder)
            BackgroundStore.get(DeviceEnv.context).forgetBackup(person.account)
            assertTrue(state(person).getInt("pending") >= 3)
            assertTrue(center.now(person.account))
            eventually("a pass over what is there already", 180) { if (state(person).getInt("pending") == 0) true else null }
            assertEquals(before, person.names(folder))
        } finally {
            person.forgetHere()
        }
        // Signed out: no longer on, and the key is gone.
        assertEquals("off", state(person).getString("state"))
    }

    /** The server ended the backup's key: saving the same folder again gets a new one. */
    @Test
    fun savingTheSameFolderAgainGetsANewKey() {
        val person = Person.create("backupkey")
        try {
            val folder = RemotePath(person.storage, unique("Camera"))
            turnOn(person, folder)
            val sync = DeviceEnv.sync
            val id = requireNotNull(sync.accountId(person.account))
            fun key() = requireNotNull(sync.keys.read(id.value, BackupCenter.KEY_SLOT, DeviceEnv.server))
            val first = key()
            turnOn(person, folder)
            assertEquals("one that works stays", first, key())
            assertEquals(Revocation.REVOKED, sync.credentials.revoke(DeviceEnv.server, first.token, first.serverId, person.token))
            turnOn(person, folder)
            assertNotEquals(first.token, key().token)
            assertFalse(sync.credentials.isRefused(DeviceEnv.server, key().token))
        } finally {
            person.forgetHere()
        }
    }

    @Test
    fun anotherFileOfThatNameStays() {
        val person = Person.create("taken")
        try {
            val name = unique("IMG") + ".jpg"
            val folder = RemotePath(person.storage, unique("Camera"))
            kotlinx.coroutines.runBlocking { person.api.mkdir(folder) }
            person.upload(folder, name, text("somebody else's"))
            val mine = photo()
            shoot(name, mine)
            turnOn(person, folder, BackupSettings(wifiOnly = false))
            person.awaitPhoto(folder, name.replace(".jpg", " (1).jpg"), mine)
            assertArrayEquals(text("somebody else's"), person.read(folder.child(name)))
        } finally {
            person.forgetHere()
        }
    }

    @Test
    fun onlyWhileChargingWaitsForTheCharger() {
        val person = Person.create("charger")
        try {
            shell("dumpsys battery unplug")
            val name = unique("IMG") + ".jpg"
            val bytes = photo()
            shoot(name, bytes)
            val folder = RemotePath(person.storage, unique("Camera"))
            turnOn(person, folder, BackupSettings(wifiOnly = false, chargingOnly = true))
            eventually("told as waiting", 30) { if (state(person).getString("state") == "waiting") true else null }
            Thread.sleep(20_000)
            assertEquals("nothing sent on battery", emptySet<String>(), person.names(folder))
            // "Back up now" does not wait: the person asked.
            assertTrue(center.now(person.account))
            person.awaitPhoto(folder, name, bytes)
        } finally {
            person.forgetHere()
        }
    }

    @Test
    fun onlyOnWifiWaitsForANetworkThatIsNotMetered() {
        val person = Person.create("metered")
        val network = DeviceEnv.context.getSystemService(ConnectivityManager::class.java)
        val ssid = Regex("\"([^\"]+)\"").find(shell("cmd wifi status"))?.groupValues?.get(1)
        assertNotNull("the emulator's Wi-Fi", ssid)
        try {
            shell("cmd netpolicy set metered-network $ssid true")
            eventually("the Wi-Fi counts as metered", 60) { if (network.isActiveNetworkMetered) true else null }
            val name = unique("IMG") + ".jpg"
            val bytes = photo()
            shoot(name, bytes)
            val folder = RemotePath(person.storage, unique("Camera"))
            // The backup itself may use any network: the choice for everything holds it back.
            DeviceEnv.sync.setWifiOnly(true)
            turnOn(person, folder, BackupSettings(wifiOnly = false))
            eventually("told as waiting", 30) { if (state(person).getString("state") == "waiting") true else null }
            Thread.sleep(20_000)
            assertEquals("nothing sent on a metered network", emptySet<String>(), person.names(folder))
            // Allowed again: what waited goes by itself.
            DeviceEnv.sync.setWifiOnly(false)
            person.awaitPhoto(folder, name, bytes)
        } finally {
            DeviceEnv.sync.setWifiOnly(false)
            shell("cmd netpolicy set metered-network $ssid false")
            person.forgetHere()
        }
    }

    @Test
    fun aFolderThatIsAFileIsRefusedAndNothingIsTurnedOn() {
        val person = Person.create("nofolder")
        try {
            person.upload(RemotePath(person.storage, ""), "plain.txt", text("x"))
            val refused = runCatching { turnOn(person, RemotePath(person.storage, "plain.txt")) }.exceptionOrNull()
            assertTrue("$refused", refused is FolderSyncException)
            assertEquals("off", state(person).getString("state"))
        } finally {
            person.forgetHere()
        }
    }
}
