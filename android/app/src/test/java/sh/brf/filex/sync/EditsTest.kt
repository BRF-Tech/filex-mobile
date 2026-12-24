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
import sh.brf.filex.transfer.ServerException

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
        val untouched = before.begin(me, doc, "3:1", null)
        assertEquals(listOf(closed.id), after.ready())
        assertTrue(after.anyOpen())
        now += 120_000
        assertEquals("nothing was written into the third", listOf(closed.id, open.id), after.ready())
        assertFalse(after.anyOpen())
        assertNull(after.read(untouched.id))
        assertNull("closed by its app: whole", after.read(closed.id)!!.doubt)
        assertEquals("cut off in the middle", Edits.Doubt.CUT, after.read(open.id)!!.doubt)
        assertNull("half a file is not what the file holds", after.latest(me, RemotePath.parse("Files://b.txt")))
    }

    @Test
    fun anUnfinishedSaveIsKeptApartAndAnEmptyOneNotAtAll() {
        val edits = Edits(home)
        val empty = edits.begin(me, doc, "3:1", null)
        assertFalse(edits.abandon(empty))
        assertNull(edits.read(empty.id))
        val same = edits.begin(me, doc, "3:1", File(home, "from").apply { writeText("abc") })
        assertFalse(edits.abandon(same))
        val half = edits.begin(me, doc, "3:1", null).also { it.content.writeText("ha") }
        assertTrue(edits.abandon(half))
        assertNull(edits.latest(me, doc))
        assertEquals(listOf(half.id), edits.waiting(me).map { it.id })
        val name = ServerFiles.unfinishedName("a (server copy 2026-01-02 03-04).txt", java.time.ZonedDateTime.parse("2026-12-24T18:05:00Z"))
        assertEquals("a (unfinished copy 2026-12-24 18-05).txt", name)
        edits.drop(edits.begin(me, doc, "3:1", null))
        assertEquals("never given to an app: nothing stays", 1, edits.waiting().size)
        assertFalse(edits.anyOpen())
    }

    @Test
    fun nothingWrittenIsNothingSavedUnlessTheAppAskedForAnEmptyFile() {
        val edits = Edits(home)
        val opened = edits.begin(me, doc, "3:1", null, clears = false)
        assertFalse(edits.close(opened))
        assertNull(edits.read(opened.id))
        assertTrue(edits.close(edits.begin(me, doc, "3:1", null, clears = true)))
        val written = edits.begin(me, doc, "3:1", null, clears = false).also { it.content.writeText("x") }
        assertTrue(edits.close(written))
    }

    @Test
    fun whyASaveIsInDoubtAndWhatTheServerHadOfItAreWrittenDown() {
        val edits = Edits(home)
        val handed = edits.begin(me, doc, "3:1", null).also { it.content.writeText("all"); edits.abandon(it, Edits.Doubt.HANDED) }
        val cut = edits.begin(me, doc, "3:1", null).also { it.content.writeText("al"); edits.abandon(it) }
        edits.beside(cut.id, "one")
        edits.landed(cut.id, "2:7")
        val after = Edits(home)
        assertEquals(listOf(Edits.Doubt.HANDED, Edits.Doubt.CUT), listOf(handed, cut).map { after.read(it.id)!!.doubt })
        assertEquals("2:7", after.read(cut.id)!!.landed)
        after.beside(cut.id, "two")
        assertNull("nothing got through under the new name", after.read(cut.id)!!.landed)
    }

    @Test
    fun theCopyBesideAFileIsRemembered() {
        val edits = Edits(home)
        val half = edits.begin(me, doc, "3:1", null).also { it.content.writeText("ha"); edits.abandon(it) }
        edits.beside(half.id, "one")
        edits.sentBeside(Edits.Beside(me, doc, "one", "2:1"))
        edits.sentBeside(Edits.Beside(me, doc, "one", "3:2"))
        val after = Edits(home)
        assertEquals("one", after.read(half.id)!!.beside)
        assertEquals(listOf("3:2"), after.besides(me).map { it.signature })
        assertEquals("it is no save", listOf(half.id), after.ready())
        after.forget(me, null)
        assertTrue(after.besides(me).isEmpty())
    }

    @Test
    fun whatWaitsGoesAlongToTheAccountsNewId() {
        val other = AccountId("1b0e4a54-6d0c-3f2f-9d3e-0a2b1c3d4e5f")
        val edits = Edits(home)
        val save = edits.begin(me, doc, "3:1", null).also { it.content.writeText("x"); edits.close(it) }
        edits.refuse(save.id, 403)
        edits.reassign(me, other)
        val now = Edits(home).waiting(other).single()
        assertEquals(save.id, now.id)
        assertEquals("what is known of it is written down", 403, now.refused)
        assertTrue(edits.waiting(me).isEmpty())
    }

    @Test
    fun onlyWhatMayPassIsTriedAgain() {
        for (status in listOf(401, 403, 404, 409, 413, 507)) assertEquals(status, ServerFiles.refusal(ServerException(status, "")))
        for (status in listOf(408, 412, 423, 429, 500, 502, 503)) assertNull("$status", ServerFiles.refusal(ServerException(status, "")))
        assertNull(ServerFiles.refusal(java.io.IOException("offline")))
        assertEquals(401, ServerFiles.refusal(FolderSyncException("refused", "")))
        assertNull(ServerFiles.refusal(FolderSyncException("unreachable", "")))
    }

    /** The Files app gives a listing 20 s, and every line of it asks what waits. */
    @Test
    fun aLargeFileHoldsUpNobodyElse() {
        val edits = Edits(home)
        val large = File(home, "large").also { file -> java.io.RandomAccessFile(file, "rw").use { it.setLength(1L shl 30) } }
        val began = java.util.concurrent.CountDownLatch(1)
        var longest = 0L
        val app = Thread { began.countDown(); edits.close(edits.begin(me, doc, "3:1", large)) }.apply { start() }
        began.await()
        val from = System.nanoTime()
        while (app.isAlive) {
            val at = System.nanoTime()
            edits.latest(me, doc)
            longest = maxOf(longest, System.nanoTime() - at)
            Thread.sleep(5)
        }
        println("copying and hashing 1 GB took ${(System.nanoTime() - from) / 1_000_000} ms, the longest wait meanwhile ${longest / 1_000_000} ms")
        assertTrue("waited ${longest / 1_000_000} ms", longest < 1_000_000_000)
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

        val mixed = read("""{"files":[{"basename":"mine","perm":"editor"},{"basename":"theirs","perm":"viewer"},{"basename":"no","perm":"none"},{"basename":"as the folder"}],"perm":"viewer"}""")
        assertEquals(listOf(true, false, false, false), mixed.entries.map { it.writable })
        assertFalse(mixed.takes)
        assertTrue("an older server names no level", folder.writable)
    }
}
