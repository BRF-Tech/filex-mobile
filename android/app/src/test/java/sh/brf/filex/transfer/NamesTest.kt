package sh.brf.filex.transfer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mgarmash.filex.model.RemotePath
import sh.brf.filex.sync.FolderCredentials

/** Which name an upload takes, and what a folder's listing says about it. */
class NamesTest {
    private fun file(size: Long, sha: String? = null) = Existing(dir = false, size = size, sha256 = sha)
    private val never: () -> String = { throw AssertionError("hashed for nothing") }

    @Test
    fun aFreeNameIsUsedAndNothingIsHashed() {
        assertEquals(Names.Choice.Use("a.jpg"), Names.choose("a.jpg", 5, mapOf("b.jpg" to file(5, "x")), sha256 = never))
    }

    @Test
    fun anotherFileOfTheNameIsNeverOverwritten() {
        val there = mapOf("a.jpg" to file(7, "x"), "a (1).jpg" to file(5, "other"))
        assertEquals(Names.Choice.Use("a (2).jpg"), Names.choose("a.jpg", 5, there) { "mine" })
        // Some storages do not tell A from a.
        assertEquals(Names.Choice.Use("A (1).JPG"), Names.choose("A.JPG", 5, mapOf("a.jpg" to file(7)), sha256 = never))
        // A folder of the name counts as taken too.
        assertEquals(Names.Choice.Use("a (1).jpg"), Names.choose("a.jpg", 5, mapOf("a.jpg" to Existing(true, 0, null)), sha256 = never))
    }

    @Test
    fun theSameBytesAreNotSentTwice() {
        assertEquals(Names.Choice.There("a.jpg"), Names.choose("a.jpg", 5, mapOf("a.jpg" to file(5, "MINE"))) { "mine" })
        assertEquals(
            Names.Choice.There("a (1).jpg"),
            Names.choose("a.jpg", 5, mapOf("a.jpg" to file(7, "x"), "a (1).jpg" to file(5, "mine"))) { "mine" },
        )
    }

    @Test
    fun withoutAHashOnlyTheBackupTrustsTheSize() {
        val there = mapOf("a.jpg" to file(5))
        assertEquals(Names.Choice.Use("a (1).jpg"), Names.choose("a.jpg", 5, there, sha256 = never))
        assertEquals(Names.Choice.There("a.jpg"), Names.choose("a.jpg", 5, there, trustSize = true, sha256 = never))
        // Sent in this very pass ("" is no file's hash): a different photo of the same size.
        assertEquals(Names.Choice.Use("a (1).jpg"), Names.choose("a.jpg", 5, mapOf("a.jpg" to file(5, "")), trustSize = true) { "mine" })
    }

    @Test
    fun numbersGoBeforeTheExtension() {
        assertEquals("a.tar (1).gz", Names.numbered("a.tar.gz", 1))
        assertEquals("README (2)", Names.numbered("README", 2))
        assertEquals(".env (1)", Names.numbered(".env", 1))
        assertEquals("x.jpg", Names.clean("../up/x.jpg", "f"))
        assertEquals("f", Names.clean("..", "f"))
        assertEquals("f", Names.clean(null, "f"))
    }

    @Test
    fun aListingSaysWhatIsThere() {
        fun parse(json: String) = ServerCalls.parseFolder(Json.parseToJsonElement(json) as JsonObject)
        val view = parse("""{"read_only":false,"files":[{"basename":"a.jpg","type":"file","size":5,"sha256":"AB"},{"basename":"d","type":"dir"}]}""")
        assertEquals(mapOf("a.jpg" to file(5, "ab"), "d" to Existing(true, 0, null)), view.entries)
        assertFalse(view.encrypted)
        assertTrue(parse("""{"files":null,"e2e_root":"Files://Secret"}""").encrypted)
        assertTrue(parse("""{"files":[],"e2e_vault_root":"Files://V.fxvault","read_only":true}""").let { it.encrypted && it.readOnly })
    }

    @Test
    fun theFolderOnScreenBecomesAPath() {
        assertEquals("Files://Docs/a", ServerCalls.place("Docs/a", listOf("Files")).toString())
        assertEquals("Files://", ServerCalls.place("", listOf("Files")).toString())
        assertEquals("Team://Docs", ServerCalls.place("Team/Docs", listOf("Files", "Team")).toString())
        assertEquals("Team://", ServerCalls.place("Team", listOf("Files", "Team")).toString())
        // The list of storages is no folder.
        assertEquals(null, ServerCalls.place("", listOf("Files", "Team")))
        assertEquals(null, ServerCalls.place("Docs", listOf("Files", "Team")))
    }

    @Test
    fun anUploadKeyCannotDelete() {
        assertEquals("read,write,root:Files://Camera/Pixel 8", FolderCredentials.uploadScopes(RemotePath.parse("Files://Camera/Pixel 8")))
    }
}
