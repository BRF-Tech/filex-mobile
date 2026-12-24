package sh.brf.filex.sync

import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Saves made through the Files app that wait for the server, and its listing. */
class EditsTest {
    private lateinit var home: File
    private val me = AccountId("0b0e4a54-6d0c-3f2f-9d3e-0a2b1c3d4e5f")
    private val doc = RemotePath.parse("Files://Docs/a: b.txt")

    @Before fun setUp() { home = Files.createTempDirectory("edits").toFile() }
    @After fun tearDown() { home.deleteRecursively() }

    @Test
    fun aSaveWaitsInOrderAndTheNextReplacesTheVersionItMade() {
        val edits = Edits(home)
        val first = edits.begin(me, doc, "3:1", null)
        assertNull("still being written", edits.latest(me, doc))
        assertTrue(edits.ready().isEmpty())
        first.content.writeText("one")
        assertTrue(edits.close(first))
        assertEquals("one", edits.latest(me, doc)!!.content.readText())

        val second = edits.begin(me, doc, "after:${first.id}", edits.latest(me, doc)!!.content)
        second.content.appendText(", two")
        assertTrue(edits.close(second))
        assertEquals(listOf(first.id, second.id), edits.ready())
        assertEquals("one, two", edits.latest(me, doc)!!.content.readText())

        edits.done(edits.read(first.id)!!, "3:99")
        assertEquals("3:99", edits.read(second.id)!!.base)
        assertEquals(listOf(second.id), edits.ready())
    }

    @Test
    fun aFileOpenedAndClosedUnchangedIsNotSent() {
        val edits = Edits(home)
        val same = edits.begin(me, doc, "3:1", File(home, "from").apply { writeText("abc") })
        assertFalse(edits.close(same))
        assertNull(edits.read(same.id))
    }

    @Test
    fun aSaveOutlivesItsProcess() {
        var now = System.currentTimeMillis()
        val before = Edits(home) { now }
        val closed = before.begin(me, doc, "3:1", null).also { it.content.writeText("closed"); before.close(it) }
        val open = before.begin(me, RemotePath.parse("Files://b.txt"), "3:1", null).also { it.content.writeText("half") }
        val after = Edits(home) { now }
        assertEquals(listOf(closed.id), after.ready())
        assertTrue(after.anyOpen())
        now += 120_000
        assertEquals(listOf(closed.id, open.id), after.ready())
        assertFalse(after.anyOpen())
    }

    @Test
    fun aRenameTakesItsSavesAndADeletionLetsThemGo() {
        val edits = Edits(home)
        val edit = edits.begin(me, doc, "3:1", null).also { edits.close(it) }
        edits.moved(me, RemotePath.parse("Files://Docs"), RemotePath.parse("Files://Papers"))
        assertEquals("Files://Papers/a: b.txt", edits.read(edit.id)!!.path.toString())
        edits.forget(me, RemotePath.parse("Files://Pap"))
        assertTrue("another folder of the same beginning", edits.any())
        edits.forget(me, RemotePath.parse("Files://Papers"))
        assertFalse(edits.any())
    }

    @Test
    fun aListingIsReadWithoutItsBadNames() {
        fun read(json: String) = ServerFolder.parse(RemotePath.parse("Files://Docs"), Json.parseToJsonElement(json) as JsonObject)
        val folder = read(
            """{"files":[{"basename":"a.pdf","type":"file","size":5,"last_modified":77,"mime_type":"application/pdf"},
              {"basename":"sub","type":"dir","size":9},{"basename":"..","type":"dir"},{"basename":"x/y","type":"file"}],"read_only":true}""",
        )
        assertEquals(listOf("Files://Docs/a.pdf", "Files://Docs/sub"), folder.entries.map { it.path.toString() })
        assertEquals("5:77", folder.entries[0].signature)
        assertTrue(folder.readOnly)
        assertFalse(folder.encrypted)
        assertTrue(read("""{"files":[],"e2e_vault_root":"Files://Docs"}""").encrypted)
    }
}
