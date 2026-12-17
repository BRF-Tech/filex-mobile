package io.github.mgarmash.filex.sync.fake

import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.ChangesAnswer
import io.github.mgarmash.filex.sync.PreconditionFailed
import io.github.mgarmash.filex.sync.RemoteFs
import io.github.mgarmash.filex.sync.RemoteRootMissing
import io.github.mgarmash.filex.sync.plan.Node
import io.github.mgarmash.filex.sync.plan.Snapshot
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * In-memory [RemoteFs] used by sync tests.
 *
 * Named points passed to [onNamedPoint] are:
 * `download-start:<rel>`, `download-chunk:<rel>:<n>`, `download-complete:<rel>`,
 * `upload-chunk:<rel>:<n>` and `upload-complete:<rel>`.
 */
class FakeRemoteFs : RemoteFs {
    enum class Operation { WALK, CHANGES, MKDIR, DELETE, DOWNLOAD, UPLOAD, LIST }

    private data class FileData(val bytes: ByteArray, val modMillis: Long)

    private val lock = Any()
    private val dirs = hashSetOf("")
    private val files = HashMap<String, FileData>()
    private val partialUploads = HashMap<String, ByteArray>()
    private val operationCalls = HashMap<Operation, Int>()
    private val failures = HashMap<Operation, MutableMap<Int, Throwable>>()

    var serverNowMillis = 1_700_000_000_000L
        private set
    var chunkSize = 64 * 1024
    var changesAnswer: ChangesAnswer = ChangesAnswer.Changed("cursor-1")
    var changesHandler: (suspend (RemotePath, String?) -> ChangesAnswer)? = null
    var listError: Throwable? = null
    var cutDownloadAfterBytes: Long? = null
    var omitUploadEcho = false
    var beforeUpload: (suspend (String) -> Unit)? = null
    var uploadError: ((String) -> Throwable?)? = null
    var onNamedPoint: (suspend (String) -> Unit)? = null
    var operationDelayMillis: (Operation, String) -> Long = { _, _ -> 0 }

    val servedBodies = HashMap<String, ByteArray>()
    var completedDownloads = 0
        private set
    var completedUploads = 0
        private set
    var resumedUploads = 0
        private set

    fun failOnCall(operation: Operation, call: Int, error: Throwable) = synchronized(lock) {
        failures.getOrPut(operation) { HashMap() }[call] = error
    }

    fun calls(operation: Operation): Int = synchronized(lock) { operationCalls[operation] ?: 0 }

    fun putFile(rel: String, bytes: ByteArray, modMillis: Long? = null) = synchronized(lock) {
        val clean = cleanRel(rel)
        createParents(clean)
        val mod = modMillis ?: tickLocked()
        files[clean] = FileData(bytes.copyOf(), mod)
    }

    fun putFile(rel: String, body: String, modMillis: Long? = null) {
        putFile(rel, body.toByteArray(Charsets.UTF_8), modMillis)
    }

    fun putDir(rel: String) = synchronized(lock) {
        val clean = cleanRel(rel)
        createParents(clean)
        if (clean.isNotEmpty()) dirs += clean
    }

    fun deleteFile(rel: String) = synchronized(lock) {
        val clean = cleanRel(rel)
        files.remove(clean)
        partialUploads.remove(clean)
    }

    fun removeTree(rel: String) = synchronized(lock) {
        val clean = cleanRel(rel)
        files.keys.removeIf { it == clean || it.startsWith("$clean/") }
        dirs.removeIf { it == clean || it.startsWith("$clean/") }
        partialUploads.keys.removeIf { it == clean || it.startsWith("$clean/") }
    }

    fun fileBytes(rel: String): ByteArray? = synchronized(lock) { files[cleanRel(rel)]?.bytes?.copyOf() }

    fun fileSignature(rel: String): String? = synchronized(lock) {
        files[cleanRel(rel)]?.let { "${it.bytes.size}:${it.modMillis}" }
    }

    fun hasFile(rel: String): Boolean = synchronized(lock) { files.containsKey(cleanRel(rel)) }

    fun hasDir(rel: String): Boolean = synchronized(lock) { dirs.contains(cleanRel(rel)) }

    fun partialUploadSize(rel: String): Int = synchronized(lock) { partialUploads[cleanRel(rel)]?.size ?: 0 }

    fun filesRecursive(): Map<String, ByteArray> = synchronized(lock) {
        files.mapValues { it.value.bytes.copyOf() }.toSortedMap()
    }

    fun directoriesRecursive(): Set<String> = synchronized(lock) { dirs.toSet() }

    override suspend fun walk(root: RemotePath, concurrency: Int, progress: (dirs: Int, items: Int) -> Unit): Snapshot {
        recordOperation(Operation.WALK)
        val rootRel = cleanRel(root.rel)
        val out = LinkedHashMap<String, Node>()
        val queue = ArrayDeque<String>()
        queue.add(rootRel)
        var dirsListed = 0
        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val current = queue.removeFirst()
            val children = list(RemotePath(root.storage, current))
            dirsListed++
            for ((name, node) in children.toSortedMap()) {
                val absolute = if (current.isEmpty()) name else "$current/$name"
                val relative = if (rootRel.isEmpty()) absolute else absolute.substring(rootRel.length + 1)
                out[relative] = node.copy(rel = relative)
                if (node.isDir) queue.add(absolute)
            }
            progress(dirsListed, out.size)
        }
        return out
    }

    override suspend fun changes(root: RemotePath, since: String?): ChangesAnswer {
        recordOperation(Operation.CHANGES)
        latency(Operation.CHANGES, cleanRel(root.rel))
        val handler = changesHandler
        return if (handler != null) handler(root, since) else changesAnswer
    }

    override suspend fun mkdir(path: RemotePath) {
        recordOperation(Operation.MKDIR)
        latency(Operation.MKDIR, cleanRel(path.rel))
        synchronized(lock) {
            val rel = cleanRel(path.rel)
            if (files.containsKey(rel)) throw IOException("refusing to write a folder onto the file $rel")
            createParents(rel)
            if (rel.isNotEmpty()) dirs += rel
        }
    }

    override suspend fun delete(path: RemotePath) {
        recordOperation(Operation.DELETE)
        latency(Operation.DELETE, cleanRel(path.rel))
        synchronized(lock) {
            val rel = cleanRel(path.rel)
            if (files.remove(rel) != null) {
                partialUploads.remove(rel)
                return
            }
            if (!dirs.contains(rel)) throw IOException("no such path: $rel")
            val nonEmpty = files.keys.any { it.startsWith("$rel/") } || dirs.any { it != rel && it.startsWith("$rel/") }
            if (nonEmpty) throw IOException("directory not empty: $rel")
            dirs.remove(rel)
        }
    }

    override suspend fun download(path: RemotePath, size: Long, dest: File, resumeFrom: Long, progress: (Long) -> Unit) {
        recordOperation(Operation.DOWNLOAD)
        val rel = cleanRel(path.rel)
        latency(Operation.DOWNLOAD, rel)
        val original = synchronized(lock) {
            val data = files[rel] ?: throw IOException("no such file: $rel")
            servedBodies[rel]?.copyOf() ?: data.bytes.copyOf()
        }
        point("download-start:$rel")
        if (resumeFrom < 0 || resumeFrom > original.size) throw IOException("bad resume offset $resumeFrom")
        val cut = cutDownloadAfterBytes
        val effectiveSize = if (cut == null) original.size.toLong() else minOf(original.size.toLong(), cut)
        FileOutputStream(dest, resumeFrom > 0).use { output ->
            var written = resumeFrom
            var chunk = 0
            while (written < effectiveSize) {
                currentCoroutineContext().ensureActive()
                val end = minOf((written + chunkSize).toInt(), effectiveSize.toInt())
                output.write(original, written.toInt(), end - written.toInt())
                written = end.toLong()
                chunk++
                progress(written)
                point("download-chunk:$rel:$chunk")
            }
        }
        if (cut != null && cut < original.size) {
            throw IOException("download cut after $cut bytes")
        }
        synchronized(lock) { completedDownloads++ }
        point("download-complete:$rel")
    }

    override suspend fun upload(local: File, path: RemotePath, expect: String, progress: (Long) -> Unit): Node? {
        recordOperation(Operation.UPLOAD)
        val rel = cleanRel(path.rel)
        latency(Operation.UPLOAD, rel)
        beforeUpload?.invoke(rel)
        synchronized(lock) {
            val existing = files[rel]
            val currentSignature = existing?.let { "${it.bytes.size}:${it.modMillis}" }
            val mismatch = when (expect) {
                "none" -> existing != null
                else -> currentSignature != expect
            }
            if (mismatch) throw PreconditionFailed()
            uploadError?.invoke(rel)?.let { throw it }
            val parent = rel.substringBeforeLast('/', "")
            if (parent.isNotEmpty() && !dirs.contains(parent)) throw IOException("remote parent does not exist: $parent")
        }

        val initial = synchronized(lock) { partialUploads[rel]?.copyOf() }
        if (initial != null && initial.isNotEmpty()) {
            synchronized(lock) { resumedUploads++ }
        }
        val assembled = java.io.ByteArrayOutputStream()
        if (initial != null) assembled.write(initial)
        local.inputStream().buffered().use { input ->
            if (initial != null) {
                var remaining = initial.size.toLong()
                while (remaining > 0) {
                    val skipped = input.skip(remaining)
                    if (skipped <= 0) break
                    remaining -= skipped
                }
            }
            val buffer = ByteArray(chunkSize)
            var chunk = if (initial == null) 0 else (initial.size + chunkSize - 1) / chunkSize
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                assembled.write(buffer, 0, read)
                chunk++
                synchronized(lock) { partialUploads[rel] = assembled.toByteArray() }
                progress(assembled.size().toLong())
                point("upload-chunk:$rel:$chunk")
            }
        }
        val bytes = assembled.toByteArray()
        val node = synchronized(lock) {
            val mod = tickLocked()
            files[rel] = FileData(bytes.copyOf(), mod)
            partialUploads.remove(rel)
            completedUploads++
            Node(rel = rel.substringAfterLast('/'), isDir = false, size = bytes.size.toLong(), modMillis = mod)
        }
        point("upload-complete:$rel")
        return if (omitUploadEcho) null else node
    }

    override suspend fun list(dir: RemotePath): Snapshot {
        recordOperation(Operation.LIST)
        latency(Operation.LIST, cleanRel(dir.rel))
        listError?.let { throw it }
        val rel = cleanRel(dir.rel)
        val out = linkedMapOf<String, Node>()
        synchronized(lock) {
            if (!dirs.contains(rel)) throw RemoteRootMissing("remote folder not found: $rel")
            for (dirPath in dirs) {
                val name = directChild(rel, dirPath) ?: continue
                if (!out.containsKey(name)) {
                    out[name] = Node(rel = name, isDir = true, size = 0, modMillis = 0)
                }
            }
            for ((filePath, data) in files) {
                val name = directChild(rel, filePath) ?: continue
                out[name] = Node(rel = name, isDir = false, size = data.bytes.size.toLong(), modMillis = data.modMillis)
            }
        }
        return out.toSortedMap()
    }

    private suspend fun latency(operation: Operation, rel: String) {
        val millis = operationDelayMillis(operation, rel)
        if (millis > 0) delay(millis)
    }

    private fun recordOperation(operation: Operation) {
        val error = synchronized(lock) {
            val call = (operationCalls[operation] ?: 0) + 1
            operationCalls[operation] = call
            failures[operation]?.remove(call)
        }
        if (error != null) throw error
    }

    private suspend fun point(name: String) {
        onNamedPoint?.invoke(name)
        currentCoroutineContext().ensureActive()
    }

    private fun directChild(parent: String, path: String): String? {
        if (path.isEmpty() || path == parent) return null
        val rest = when {
            parent.isEmpty() -> path
            path.startsWith("$parent/") -> path.substring(parent.length + 1)
            else -> return null
        }
        return if (rest.isEmpty() || rest.contains('/')) null else rest
    }

    private fun createParents(rel: String) {
        if (rel.isEmpty()) return
        val parts = rel.split('/')
        var current = ""
        for (index in 0 until parts.lastIndex) {
            current = if (current.isEmpty()) parts[index] else "$current/${parts[index]}"
            dirs += current
        }
    }

    private fun tickLocked(): Long {
        serverNowMillis += 1_000
        return serverNowMillis
    }

    private fun cleanRel(rel: String): String {
        val clean = rel.trim('/')
        require(clean.split('/').none { it == ".." }) { "parent traversal is not allowed" }
        return clean
    }
}
