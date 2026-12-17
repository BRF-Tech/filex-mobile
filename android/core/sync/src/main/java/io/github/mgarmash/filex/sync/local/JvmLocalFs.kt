// Ported from BRF-Tech/filex v0.62.1 backend/internal/filesync/snapshot.go and engine.go (MIT).
package io.github.mgarmash.filex.sync.local

import io.github.mgarmash.filex.sync.LocalFs
import io.github.mgarmash.filex.sync.plan.Node
import io.github.mgarmash.filex.sync.plan.Snapshot
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

class JvmLocalFs(private val root: File) : LocalFs {
    override fun walk(): Snapshot {
        if (!root.exists()) return emptyMap()
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("local sync root $root is not a directory")
        }
        val out = LinkedHashMap<String, Node>()
        walkDir(root, "", out)
        return out
    }

    private fun walkDir(dir: File, relDir: String, out: MutableMap<String, Node>) {
        val children = dir.listFiles()?.sortedBy { it.name } ?: throw IOException("cannot read directory $dir")
        for (child in children) {
            if (child.name.startsWith(PARTIAL_PREFIX)) continue
            val rel = if (relDir.isEmpty()) child.name else "$relDir/${child.name}"
            val path = child.toPath()
            when {
                Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> {
                    out[rel] = Node(rel = rel, isDir = true, size = 0, modMillis = 0)
                    walkDir(child, rel, out)
                }
                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> {
                    out[rel] = Node(rel = rel, isDir = false, size = child.length(), modMillis = child.lastModified())
                }
            }
        }
    }

    override fun signature(rel: String): String {
        val file = file(rel)
        if (!file.exists()) return ""
        val path = file.toPath()
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return "dir"
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return ""
        return "${file.length()}:${file.lastModified()}"
    }

    override fun file(rel: String): File {
        checkRel(rel)
        return if (rel.isEmpty()) root else File(root, rel)
    }

    override fun tempFileIn(relDir: String): File {
        val dir = file(relDir)
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("cannot create directory $dir")
        }
        return File.createTempFile(PARTIAL_PREFIX, "", dir)
    }

    override fun install(tmp: File, rel: String, remoteMod: Long) {
        val dest = file(rel)
        val parent = dest.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw IOException("cannot create directory $parent")
        }
        try {
            RandomAccessFile(tmp, "rw").channel.use { it.force(true) }
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            if (remoteMod > 0 && !dest.setLastModified(remoteMod)) {
                throw IOException("cannot set modification time on $dest")
            }
        } finally {
            if (tmp.exists() && !tmp.delete()) {
                tmp.deleteOnExit()
            }
        }
    }

    override fun mkdirs(rel: String) {
        val dir = file(rel)
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("cannot create directory $dir")
        }
    }

    override fun delete(rel: String) {
        val target = file(rel)
        if (!target.exists()) return
        if (target.isDirectory) {
            val tracked = target.listFiles()?.any { trackedEntry(it) } == true
            if (tracked) throw IOException("directory $target is not empty of tracked entries")
            if (!target.deleteRecursively()) throw IOException("cannot delete directory $target")
        } else if (!target.delete()) {
            throw IOException("cannot delete file $target")
        }
    }

    override fun exists(): Boolean = root.exists()

    override fun sameContent(a: File, b: File): Boolean {
        if (a.length() != b.length()) return false
        a.inputStream().use { inputA ->
            b.inputStream().use { inputB ->
                val bufferA = ByteArray(COMPARE_BUFFER_SIZE)
                val bufferB = ByteArray(COMPARE_BUFFER_SIZE)
                while (true) {
                    val readA = inputA.readNBytes(bufferA, 0, bufferA.size)
                    val readB = inputB.readNBytes(bufferB, 0, bufferB.size)
                    if (readA != readB) return false
                    if (readA == 0) return true
                    if (!bufferA.copyOf(readA).contentEquals(bufferB.copyOf(readB))) return false
                    if (readA < bufferA.size) return true
                }
            }
        }
    }

    companion object {
        const val PARTIAL_PREFIX = ".filex-part-"
        private const val COMPARE_BUFFER_SIZE = 64 * 1024

        fun checkRel(rel: String) {
            require(!rel.startsWith("/")) { "relative path must not start with '/'" }
            require(rel.split('/').none { it == ".." }) { "parent traversal is not allowed" }
        }

        fun trackedEntry(file: File): Boolean {
            if (file.name.startsWith(PARTIAL_PREFIX)) return false
            val path = file.toPath()
            return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
        }
    }
}
