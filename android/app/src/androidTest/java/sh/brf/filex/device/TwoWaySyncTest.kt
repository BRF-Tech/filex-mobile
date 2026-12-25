package sh.brf.filex.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A kept folder syncs both ways with a real filex server. What another app
 * does in the Files app (new file, rename, delete) reaches the server by
 * itself; what changes on the server reaches the phone at "Sync now". The
 * folder is listed for the page with its state.
 */
@RunWith(AndroidJUnit4::class)
class TwoWaySyncTest {
    @Before
    fun setUp() = DeviceEnv.requireServer()

    @Test
    fun changesGoBothWays() {
        val person = Person.create("twoway")
        try {
            val kept = person.keep(
                unique("dt-twoway"),
                mapOf("a.txt" to text("A"), "b.txt" to text("B"), "c.txt" to text("C"), "changed.txt" to text("old")),
            )
            kept.awaitIdle()

            // The page's list: the folder, its state, its last sync.
            val row = DeviceEnv.sync.list(person.account).getJSONArray("folders").getJSONObject(0)
            assertEquals(kept.pinId, row.getLong("pinId"))
            assertEquals(kept.name, row.getString("name"))
            assertEquals("idle", row.getString("status"))
            assertTrue("a last sync time", row.has("lastSync"))
            assertTrue("the folder has its own key", row.getBoolean("hasKey"))

            // Phone to server, through the Files app's calls.
            val folder = Docs.folder(kept)
            Docs.create(folder, "from-phone.txt", "text/plain", text("written in the Files app"))
            Docs.rename(requireNotNull(Docs.child(folder, "a.txt")), "a-renamed.txt")
            Docs.delete(requireNotNull(Docs.child(folder, "b.txt")))
            eventually("the phone's changes on the server", 150) {
                val names = person.names(kept.folder)
                val done = "from-phone.txt" in names && "a-renamed.txt" in names && "a.txt" !in names && "b.txt" !in names
                if (done) names else null
            }
            assertArrayEquals(text("written in the Files app"), person.read(kept.child("from-phone.txt")))
            assertArrayEquals(text("A"), person.read(kept.child("a-renamed.txt")))
            kept.awaitIdle()

            // Server to phone: a new file, a deleted one, one with new contents.
            person.upload(kept.folder, "from-server.txt", text("made on the server"))
            person.delete(kept.child("c.txt"))
            person.delete(kept.child("changed.txt"))
            person.upload(kept.folder, "changed.txt", text("new contents from the server"))
            kept.syncNow()
            eventually("the server's changes in the Files app", 150) {
                val listed = Docs.children(folder.documentId).associateBy { it.name }
                val fromServer = listed["from-server.txt"] ?: return@eventually null
                val changed = listed["changed.txt"] ?: return@eventually null
                val ok = "c.txt" !in listed &&
                    Docs.read(fromServer.documentId).contentEquals(text("made on the server")) &&
                    Docs.read(changed.documentId).contentEquals(text("new contents from the server"))
                if (ok) true else null
            }
        } finally {
            person.forgetHere()
        }
    }

    /** The folder around a kept one is kept too: what changed on one side since the last sync is not a conflict. */
    @Test
    fun aFolderTakenIntoAnotherKeepsWhatItKnew() {
        val person = Person.create("into")
        try {
            val outer = person.folder(unique("dt-into"), emptyMap())
            val kept = person.keep(
                "${outer.name}/inner",
                mapOf("here.txt" to text("old"), "gone.txt" to text("old"), "there.txt" to text("old")),
            )
            kept.awaitIdle()
            val copy = kept.local("here.txt").parentFile!!
            File(copy, "here.txt").writeText("edited on the phone")
            assertTrue(File(copy, "gone.txt").delete())
            person.delete(kept.child("there.txt"))
            person.upload(kept.folder, "there.txt", text("edited on the server"))

            val result = DeviceEnv.sync.keep(person.account, DeviceEnv.server, person.token, outer.toString(), "Device test")
            assertEquals("kept", result.getString("outcome"))
            val whole = Kept(person, outer, result.getLong("pinId"))
            whole.awaitLocal("the first sync of $outer", mapOf("inner/there.txt" to text("edited on the server")), gone = setOf("inner/gone.txt"))
            whole.awaitIdle()

            assertEquals("no copies, and nothing came back", setOf("here.txt", "there.txt"), person.names(kept.folder))
            assertArrayEquals(text("edited on the phone"), person.read(kept.child("here.txt")))
            assertArrayEquals(text("edited on the server"), person.read(kept.child("there.txt")))
        } finally {
            person.forgetHere()
        }
    }
}
