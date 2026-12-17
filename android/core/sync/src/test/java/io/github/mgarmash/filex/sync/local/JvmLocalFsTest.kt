package io.github.mgarmash.filex.sync.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JvmLocalFsTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `walk tracks regular files and dirs and skips partial files`() {
        val root = temporary.newFolder("root")
        File(root, "dir").mkdirs()
        File(root, "dir/a.txt").writeText("a")
        File(root, ".filex-part-123").writeText("partial")
        File(root, "dir/.filex-part-456").writeText("partial")
        Files.createSymbolicLink(File(root, "link").toPath(), File(root, "dir/a.txt").toPath())

        val snapshot = JvmLocalFs(root).walk()

        assertEquals(setOf("dir", "dir/a.txt"), snapshot.keys)
        assertEquals("dir", snapshot.getValue("dir").signature)
    }

    @Test
    fun `install moves atomically and stamps the remote mtime`() {
        val root = temporary.newFolder("root")
        val fs = JvmLocalFs(root)
        File(root, "dir").mkdirs()
        val tmp = fs.tempFileIn("dir")
        tmp.writeText("payload")

        fs.install(tmp, "dir/file.txt", 1_700_000_123_000)

        val installed = File(root, "dir/file.txt")
        assertTrue(installed.isFile)
        assertFalse(tmp.exists())
        assertEquals("payload", installed.readText())
        assertEquals(1_700_000_123_000, installed.lastModified())
    }

    @Test
    fun `relative paths cannot escape the root`() {
        val fs = JvmLocalFs(temporary.newFolder("root"))
        for (rel in listOf("../x", "a/../x", "/absolute")) {
            try {
                fs.file(rel)
                fail("accepted $rel")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `delete refuses a directory that still has tracked entries`() {
        val root = temporary.newFolder("root")
        File(root, "dir").mkdirs()
        File(root, "dir/kept.txt").writeText("kept")
        val fs = JvmLocalFs(root)

        try {
            fs.delete("dir")
            fail("deleted a non-empty tracked directory")
        } catch (_: java.io.IOException) {
        }
        assertTrue(File(root, "dir/kept.txt").isFile)

        File(root, "dir/kept.txt").delete()
        fs.delete("dir")
        assertFalse(File(root, "dir").exists())
    }

    @Test
    fun `sameContent compares bytes in chunks`() {
        val root = temporary.newFolder("root")
        val a = File(root, "a.bin")
        val b = File(root, "b.bin")
        val bytes = ByteArray(150_000) { (it % 251).toByte() }
        a.writeBytes(bytes)
        b.writeBytes(bytes)

        assertTrue(JvmLocalFs(root).sameContent(a, b))
        b.writeBytes(bytes.copyOf(bytes.size - 1))
        assertFalse(JvmLocalFs(root).sameContent(a, b))
    }
}
