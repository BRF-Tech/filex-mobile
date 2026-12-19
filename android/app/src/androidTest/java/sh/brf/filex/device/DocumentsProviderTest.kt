package sh.brf.filex.device

import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import sh.brf.filex.MainActivity

/** A kept folder is a root in the Files app, and its files open from there. */
@RunWith(AndroidJUnit4::class)
class DocumentsProviderTest {
    @Before
    fun setUp() = DeviceEnv.requireServer()

    @Test
    fun theFolderIsARootOfTheFilesAppAndItsFilesOpen() {
        val person = Person.create("docs")
        try {
            val hello = text("hello from the server\n")
            val kept = person.keep(unique("dt-docs"), mapOf("hello.txt" to hello))

            val root = eventually("the account's root") { Docs.root(person) }
            val host = requireNotNull(Uri.parse(DeviceEnv.server).host)
            assertTrue("root title ${root.title}", root.title.startsWith("filex") && root.title.contains(host))

            val folder = Docs.folder(kept)
            assertTrue("the kept folder is a folder", folder.isDir)
            val file = requireNotNull(Docs.child(folder, "hello.txt")) { "hello.txt is not listed" }
            assertEquals("text/plain", file.mime)
            assertEquals(hello.size.toLong(), file.size)
            assertArrayEquals(hello, Docs.read(file.documentId))
        } finally {
            person.forgetHere()
        }
    }

    /**
     * The system's own file picker (the Files app's UI): the account's root in
     * its list of places, the folder, the file; the app that asked gets a
     * document it can read.
     */
    @Test
    fun theSystemPickerShowsTheRootAndOpensAFile() {
        val person = Person.create("picker")
        try {
            val bytes = text("opened through the system picker\n")
            val kept = person.keep(unique("dt-picker"), mapOf("picked.txt" to bytes))
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            val picked = ArrayBlockingQueue<Uri>(1)
            val host = requireNotNull(Uri.parse(DeviceEnv.server).host)
            val rootTitle = By.text(Pattern.compile("filex .*" + Pattern.quote(host) + ".*"))

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.activityResultRegistry
                        .register("device-test-pick", ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) picked.offer(uri) }
                        .launch(arrayOf("*/*"))
                }
                // A person's way through the picker, whichever screen it opens on.
                eventually("picked.txt chosen in the system picker", 60, 700) {
                    if (picked.isNotEmpty()) return@eventually true
                    // The file, else its folder, else the account's root, else the list of places.
                    val next: UiObject2? = listOf(By.text("picked.txt"), By.text(kept.name), By.text(person.email), rootTitle, By.desc("Show roots"))
                        .firstNotNullOfOrNull { device.findObject(it) }
                    next?.click()
                    null
                }
                val uri = picked.poll(30, TimeUnit.SECONDS) ?: throw AssertionError("the picker gave no document")
                assertEquals(Docs.authority, uri.authority)
                val read = requireNotNull(DeviceEnv.context.contentResolver.openInputStream(uri)).use { it.readBytes() }
                assertArrayEquals(bytes, read)
            }
        } finally {
            person.forgetHere()
        }
    }
}
