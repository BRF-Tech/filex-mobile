package sh.brf.filex.device

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import sh.brf.filex.sync.ServerFiles

/** What becomes of a file that could not be handed to its app, and of saves in the account's list. */
@RunWith(AndroidJUnit4::class)
class SaveHandOverTest {
    @Before
    fun setUp() = DeviceEnv.requireServer()

    @Test
    fun aFileThatCouldNotBeHandedOverIsNoSave() {
        val edits = DeviceEnv.sync.files.edits
        val edit = edits.begin(AccountId("00000000-0000-4000-8000-000000000018"), RemotePath("Files", "never.txt"), "1:1", null)
        assertTrue(edit.content.delete() && edit.content.mkdir())
        assertThrows(IOException::class.java) { DeviceEnv.sync.files.hand(edit, ParcelFileDescriptor.MODE_WRITE_ONLY) }
        assertFalse(edit.content.exists())
    }

    @Test
    fun theAppListsWhatWaitsAndLetsItGo() {
        val person = Person.create("waits")
        try {
            person.signedInHere()
            val sync = DeviceEnv.sync
            val id = requireNotNull(sync.accountId(person.account))
            // The server has a folder of that name.
            val nowhere = RemotePath(person.storage, unique("dt-nowhere")).child("a.txt")
            runBlocking { person.api.mkdir(nowhere.parent()); person.api.mkdir(nowhere) }
            val edit = sync.files.edits.begin(id, nowhere, "1:1", null).also { it.content.writeText("kept") }
            assertTrue(sync.files.edits.close(edit))
            assertTrue("refused is not to be tried again by itself", runBlocking { sync.files.send() })
            val listed = sync.waitingSaves(person.account).getJSONArray("saves")
            assertEquals(1, listed.length())
            assertTrue(listed.getJSONObject(0).getBoolean("refused"))
            assertEquals("a.txt", listed.getJSONObject(0).getString("name"))
            assertEquals("kept", sync.waitingSave(person.account, edit.id)?.readText())

            // Saved again after the no: the newer one takes its place, and goes once the name is free.
            val again = sync.files.edits.begin(id, nowhere, ServerFiles.AFTER + edit.id, null).also { it.content.writeText("newer") }
            sync.files.edits.close(again)
            person.delete(nowhere)
            assertTrue(runBlocking { sync.files.send() })
            assertEquals("newer", person.read(nowhere).toString(Charsets.UTF_8))
            assertEquals("the refused one went with it", 0, sync.waitingSaves(person.account).getJSONArray("saves").length())
        } finally {
            person.forgetHere()
        }
    }
}
