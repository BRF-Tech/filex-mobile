package io.github.mgarmash.filex.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RemotePathTest {
    @Test
    fun parsesStorageRoot() {
        val path = RemotePath.parse("a://")

        assertEquals("a", path.storage)
        assertEquals("", path.rel)
        assertTrue(path.isRoot)
        assertEquals("", path.name)
        assertEquals("a://", path.toString())
    }

    @Test
    fun trimsSlashesAroundRelativePath() {
        val path = RemotePath.parse("a:///x/")

        assertEquals("x", path.rel)
        assertEquals("x", path.name)
        assertEquals("a://x", path.toString())
        assertFalse(path.isRoot)
    }

    @Test
    fun appliesPathCleanSemantics() {
        assertEquals("a://x/y", RemotePath.parse("a://x/./y").toString())
        assertEquals("a://x/y", RemotePath.parse("a://x//y").toString())
        assertEquals("a://x/y", RemotePath.parse("a:///x//./y/").toString())
    }

    @Test
    fun rejectsParentTraversalBeforeCleaning() {
        assertInvalid("a://x/../y")
        assertInvalid("a://../x")
        assertInvalid("a://x/..")
    }

    @Test
    fun rejectsMissingScheme() {
        assertInvalid("noscheme")
        assertInvalid("://x")
    }

    @Test
    fun supportsUnicodeNames() {
        val path = RemotePath.parse("Files://документы/отчёт 📄.txt")

        assertEquals("документы/отчёт 📄.txt", path.rel)
        assertEquals("отчёт 📄.txt", path.name)
        assertEquals("Files://документы/отчёт 📄.txt", path.toString())
    }

    @Test
    fun parentStopsAtStorageRoot() {
        val root = RemotePath.parse("a://")
        val file = RemotePath.parse("a://one/two.txt")

        assertEquals("a://one", file.parent().toString())
        assertEquals("a://", file.parent().parent().toString())
        assertEquals("a://", root.parent().toString())
    }

    @Test
    fun childAppendsAndCleansOneName() {
        val root = RemotePath.parse("a://")

        assertEquals("a://docs", root.child("docs").toString())
        assertEquals("a://docs/inner.txt", root.child("docs").child("inner.txt").toString())
    }

    @Test
    fun constructorRejectsNonCanonicalTraversal() {
        try {
            RemotePath("a", "x/../y")
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun assertInvalid(raw: String) {
        try {
            RemotePath.parse(raw)
            fail("expected IllegalArgumentException for $raw")
        } catch (_: IllegalArgumentException) {
        }
    }
}
