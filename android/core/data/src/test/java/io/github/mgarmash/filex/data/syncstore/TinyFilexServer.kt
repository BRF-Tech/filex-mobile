package io.github.mgarmash.filex.data.syncstore

import io.github.mgarmash.filex.model.RemotePath
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer

/** A small in-memory emulation of the filex manager endpoints used by the sync adapter tests. */
class TinyFilexServer {
    private val server = MockWebServer()
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }
    private val dirs = mutableSetOf("Files://")
    private val files = mutableMapOf<String, FileData>()
    private val sessions = mutableMapOf<String, StagedSessionState>()
    private val listFailures = mutableMapOf<String, Int>()
    private var nextUploadId = 0
    private var nextModMillis = 10_000L
    private var cursor = 0
    private var changed = true
    private var downloads = 0
    private var multipartUploads = 0
    private var stagedBegins = 0
    private val currentListings = AtomicInteger(0)
    private val maxListings = AtomicInteger(0)

    @Volatile
    var listDelayMillis: Long = 0

    @Volatile
    var rejectAuth: Boolean = false

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handle(request)
        }
    }

    fun start() = server.start()
    fun shutdown() = server.shutdown()
    fun url(): String = server.url("/").toString()
    fun downloadCount(): Int = synchronized(lock) { downloads }
    fun multipartUploadCount(): Int = synchronized(lock) { multipartUploads }
    fun stagedBeginCount(): Int = synchronized(lock) { stagedBegins }
    fun maxConcurrentListings(): Int = maxListings.get()

    fun mkdir(path: String) {
        synchronized(lock) { mkdirLocked(normalize(path)) }
    }

    fun putFile(path: String, text: String, modMillis: Long) {
        synchronized(lock) {
            putFileLocked(normalize(path), text.toByteArray(Charsets.UTF_8), modMillis)
            markChangedLocked()
        }
    }

    fun deleteFile(path: String) {
        synchronized(lock) {
            files.remove(normalize(path))
            markChangedLocked()
        }
    }

    fun filePaths(): Set<String> = synchronized(lock) { files.keys.toSet() }

    fun fileBytes(path: String): ByteArray? = synchronized(lock) { files[normalize(path)]?.bytes }

    fun setListFailure(path: String, status: Int) {
        synchronized(lock) { listFailures[normalize(path)] = status }
    }

    fun setChanged(value: Boolean) {
        synchronized(lock) { changed = value }
    }

    private fun handle(request: RecordedRequest): MockResponse {
        if (rejectAuth) return json(401, """{\"error\":\"unauthorized\"}""")
        val path = request.path.orEmpty().substringBefore('?')
        return when {
            path == "/api/files/manager" -> manager(request)
            path == "/api/files/upload/begin" && request.method == "POST" -> stagedBegin(request)
            path.startsWith("/api/files/upload/") && path.endsWith("/commit") -> stagedCommit(request, path)
            path.startsWith("/api/files/upload/") -> stagedSession(request, path)
            path.startsWith("/api/files/ops/") -> json(200, """{"id":1,"kind":"upload","status":"ok","total":1,"done":1,"failed":0}""")
            else -> json(404, """{"error":"no route"}""")
        }
    }

    private fun manager(request: RecordedRequest): MockResponse {
        return when (request.requestUrl?.queryParameter("action")) {
            "index" -> index(request)
            "changes" -> changes()
            "download" -> download(request)
            "upload" -> multipartUpload(request)
            "newfolder" -> newFolder(request)
            "delete" -> delete(request)
            else -> json(400, """{"error":"bad action"}""")
        }
    }

    private fun index(request: RecordedRequest): MockResponse {
        val rawPath = request.requestUrl?.queryParameter("path")
        if (rawPath == null) {
            return json(200, """{"adapter":"Files","storages":["Files"],"files":[]}""")
        }
        val dir = normalize(rawPath)
        val failure = synchronized(lock) { listFailures[dir] }
        if (failure != null) return json(failure, """{"error":"injected listing failure"}""")
        val inFlight = currentListings.incrementAndGet()
        while (true) {
            val max = maxListings.get()
            if (inFlight <= max || maxListings.compareAndSet(max, inFlight)) break
        }
        try {
            if (listDelayMillis > 0) Thread.sleep(listDelayMillis)
            synchronized(lock) {
                if (dir !in dirs) {
                    return json(404, """{"error":"directory not found: $dir"}""")
                }
                return json(200, listingJsonLocked(dir))
            }
        } finally {
            currentListings.decrementAndGet()
        }
    }

    private fun changes(): MockResponse {
        val answer = synchronized(lock) {
            cursor++
            changed to "c$cursor"
        }
        return json(200, """{"changed":${answer.first},"cursor":"${answer.second}"}""")
    }

    private fun download(request: RecordedRequest): MockResponse {
        val path = normalize(request.requestUrl?.queryParameter("path").orEmpty())
        val data = synchronized(lock) {
            downloads++
            files[path]
        } ?: return json(404, """{"error":"file not found"}""")
        val range = request.getHeader("Range").orEmpty()
        val start = Regex("bytes=(\\d+)-").find(range)?.groupValues?.get(1)?.toLong()?.toInt() ?: 0
        if (start > data.bytes.size || start == data.bytes.size) {
            return MockResponse()
                .setResponseCode(416)
                .setHeader("Content-Range", "bytes */${data.bytes.size}")
                .setBody("")
        }
        val body = data.bytes.copyOfRange(start, data.bytes.size)
        return MockResponse()
            .setResponseCode(206)
            .setHeader("Content-Type", "application/octet-stream")
            .setHeader("Content-Range", "bytes $start-${data.bytes.size - 1}/${data.bytes.size}")
            .setBody(Buffer().write(body))
    }

    private fun multipartUpload(request: RecordedRequest): MockResponse {
        synchronized(lock) { multipartUploads++ }
        val bytes = request.body.readByteArray()
        val boundary = request.getHeader("Content-Type")
            ?.substringAfter("boundary=", "")
            ?.takeUnless { it.isEmpty() }
            ?: return json(400, """{"error":"missing multipart boundary"}""")
        val text = String(bytes, Charsets.ISO_8859_1)
        var dir: String? = null
        var expect: String? = null
        var name: String? = null
        var content: ByteArray? = null
        for (part in text.split("--$boundary")) {
            val headerEnd = part.indexOf("\r\n\r\n")
            if (headerEnd < 0) continue
            val headers = part.substring(0, headerEnd)
            var body = part.substring(headerEnd + 4)
            if (body.endsWith("\r\n")) body = body.dropLast(2)
            val partName = Regex("name=\"([^\"]+)\"").find(headers)?.groupValues?.get(1)
            when (partName) {
                "path" -> dir = body
                "expect" -> expect = body
                "file[]" -> {
                    name = Regex("filename=\"([^\"]+)\"").find(headers)?.groupValues?.get(1)
                    content = body.toByteArray(Charsets.ISO_8859_1)
                }
            }
        }
        if (dir == null || name == null || content == null) {
            return json(400, """{"error":"bad multipart upload"}""")
        }
        val parent = normalize(dir.orEmpty())
        val target = join(parent, name.orEmpty())
        synchronized(lock) {
            if (parent !in dirs) return json(404, """{"error":"directory not found: $parent"}""")
            if (!expectMatchesLocked(target, expect)) return preconditionFailed()
            putFileLocked(target, content, nextModLocked())
            markChangedLocked()
            return json(200, listingJsonLocked(parent))
        }
    }

    private fun newFolder(request: RecordedRequest): MockResponse {
        val obj = json.parseToJsonElement(request.body.readUtf8()).jsonObject
        val parent = normalize(obj.getValue("path").jsonPrimitive.content)
        val name = obj.getValue("name").jsonPrimitive.content
        synchronized(lock) {
            if (parent !in dirs) return json(404, """{"error":"directory not found: $parent"}""")
            mkdirLocked(join(parent, name))
            markChangedLocked()
            return json(200, listingJsonLocked(parent))
        }
    }

    private fun delete(request: RecordedRequest): MockResponse {
        val obj = json.parseToJsonElement(request.body.readUtf8()).jsonObject
        val parent = normalize(obj.getValue("path").jsonPrimitive.content)
        val items = obj.getValue("items").jsonArray
        synchronized(lock) {
            for (item in items) {
                val target = normalize(item.jsonObject.getValue("path").jsonPrimitive.content)
                files.remove(target)
                if (target in dirs) {
                    dirs.remove(target)
                    dirs.removeAll { it != target && it.startsWith("$target/") }
                    files.keys.removeAll { it.startsWith("$target/") }
                }
            }
            markChangedLocked()
            return json(200, listingJsonLocked(parent))
        }
    }

    private fun stagedBegin(request: RecordedRequest): MockResponse {
        val obj = json.parseToJsonElement(request.body.readUtf8()).jsonObject
        val dir = normalize(obj.getValue("path").jsonPrimitive.content)
        val name = obj.getValue("name").jsonPrimitive.content
        val size = obj.getValue("size").jsonPrimitive.content.toLong()
        val id = synchronized(lock) {
            stagedBegins++
            nextUploadId++
            val sessionId = "upload-$nextUploadId"
            sessions[sessionId] = StagedSessionState(sessionId, dir, name, size)
            sessionId
        }
        return json(200, """{"id":"$id","chunk_size":$STAGED_CHUNK_SIZE,"offset":0,"total_size":$size,"state":"staging"}""")
    }

    private fun stagedSession(request: RecordedRequest, path: String): MockResponse {
        val id = path.removePrefix("/api/files/upload/")
        val session = synchronized(lock) { sessions[id] } ?: return json(404, """{"error":"upload not found"}""")
        return when (request.method) {
            "GET" -> stagedStatus(session)
            "PUT" -> stagedPut(request, session)
            "DELETE" -> {
                synchronized(lock) { sessions.remove(id) }
                json(200, """{"ok":true}""")
            }
            else -> json(405, """{"error":"method"}""")
        }
    }

    private fun stagedPut(request: RecordedRequest, session: StagedSessionState): MockResponse {
        val range = request.getHeader("Content-Range").orEmpty()
        val match = Regex("bytes (\\d+)-(\\d+)/(\\d+)").find(range)
            ?: return json(400, """{"error":"bad Content-Range"}""")
        val start = match.groupValues[1].toLong()
        val end = match.groupValues[2].toLong()
        val total = match.groupValues[3].toLong()
        val bytes = request.body.readByteArray()
        if (total != session.size || end - start + 1 != bytes.size.toLong() || start % STAGED_CHUNK_SIZE != 0L) {
            return json(400, """{"error":"bad chunk"}""")
        }
        synchronized(lock) {
            session.parts[(start / STAGED_CHUNK_SIZE).toInt() + 1] = bytes
        }
        return stagedStatus(session)
    }

    private fun stagedStatus(session: StagedSessionState): MockResponse {
        val offset = synchronized(lock) { session.offset() }
        val complete = synchronized(lock) { session.complete() }
        return json(
            200,
            """{"id":"${session.id}","offset":$offset,"received":$offset,"total_size":${session.size},""" +
                """"chunk_size":$STAGED_CHUNK_SIZE,"state":"staging","complete":$complete}""",
        )
    }

    private fun stagedCommit(request: RecordedRequest, path: String): MockResponse {
        val id = path.removePrefix("/api/files/upload/").removeSuffix("/commit")
        val expect = request.requestUrl?.queryParameter("expect")
        synchronized(lock) {
            val session = sessions[id] ?: return json(404, """{"error":"upload not found"}""")
            if (!session.complete()) return json(409, """{"error":"upload incomplete"}""")
            val target = join(session.dir, session.name)
            if (!expectMatchesLocked(target, expect)) return preconditionFailed()
            putFileLocked(target, session.assemble(), nextModLocked())
            sessions.remove(id)
            markChangedLocked()
            val body = buildJsonObject {
                put("op_id", 1)
                put("node_id", 99)
                put("path", target)
                put("transfer_state", "staged")
            }.toString()
            return json(202, body)
        }
    }

    private fun listingJsonLocked(dir: String): String {
        val entries = buildJsonArray {
            for (child in directChildrenLocked(dir).sortedBy { it.name }) {
                add(
                    buildJsonObject {
                        put("path", child.path)
                        put("basename", child.name)
                        put("type", if (child.isDir) "dir" else "file")
                        put("size", child.size)
                        put("last_modified", child.modMillis)
                        put("id", 10)
                    },
                )
            }
        }
        return buildJsonObject {
            put("adapter", "Files")
            put("dirname", dir)
            put("read_only", false)
            put("files", entries)
        }.toString()
    }

    private fun directChildrenLocked(dir: String): List<Child> {
        val out = mutableListOf<Child>()
        for (childDir in dirs) {
            if (childDir == dir || !isDirectChild(dir, childDir)) continue
            out += Child(childDir, childDir.substringAfterLast('/'), isDir = true, size = 0, modMillis = 0)
        }
        for ((path, data) in files) {
            if (!isDirectChild(dir, path)) continue
            out += Child(path, path.substringAfterLast('/'), isDir = false, size = data.bytes.size.toLong(), modMillis = data.modMillis)
        }
        return out
    }

    private fun isDirectChild(dir: String, path: String): Boolean {
        val prefix = if (dir.endsWith("://")) dir else "$dir/"
        if (!path.startsWith(prefix)) return false
        val rest = path.removePrefix(prefix)
        return rest.isNotEmpty() && '/' !in rest
    }

    private fun putFileLocked(path: String, bytes: ByteArray, modMillis: Long) {
        mkdirLocked(parentOf(path))
        files[path] = FileData(bytes.copyOf(), modMillis)
    }

    private fun mkdirLocked(path: String) {
        var current = path
        val missing = mutableListOf<String>()
        while (current !in dirs) {
            missing += current
            val parent = parentOf(current)
            if (parent == current) break
            current = parent
        }
        dirs += missing.asReversed()
    }

    private fun parentOf(path: String): String {
        val schemeEnd = path.indexOf("://") + 3
        val rel = path.substring(schemeEnd)
        if (rel.isEmpty()) return path
        val parentRel = rel.substringBeforeLast('/', "")
        return path.substring(0, schemeEnd) + parentRel
    }

    private fun join(dir: String, name: String): String =
        if (dir.endsWith("://")) "$dir$name" else "$dir/$name"

    private fun normalize(path: String): String = RemotePath.parse(path).toString()

    private fun expectMatchesLocked(path: String, expect: String?): Boolean {
        if (expect.isNullOrEmpty()) return true
        val existing = files[path]
        return if (expect == "none") {
            existing == null
        } else {
            existing != null && existing.signature() == expect
        }
    }

    private fun preconditionFailed(): MockResponse =
        json(412, """{"code":"PRECONDITION_FAILED","error":"the file changed on the server since it was listed"}""")

    private fun nextModLocked(): Long {
        nextModMillis += 1_000L
        return nextModMillis
    }

    private fun markChangedLocked() {
        changed = true
    }

    private fun json(code: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private data class FileData(val bytes: ByteArray, val modMillis: Long) {
        fun signature(): String = "${bytes.size}:$modMillis"
    }

    private data class Child(val path: String, val name: String, val isDir: Boolean, val size: Long, val modMillis: Long)

    private data class StagedSessionState(
        val id: String,
        val dir: String,
        val name: String,
        val size: Long,
        val parts: MutableMap<Int, ByteArray> = mutableMapOf(),
    ) {
        fun offset(): Long {
            var offset = 0L
            var part = 1
            while (true) {
                val bytes = parts[part] ?: return offset
                offset += bytes.size
                part++
            }
        }

        fun complete(): Boolean {
            val expected = ((size + STAGED_CHUNK_SIZE - 1) / STAGED_CHUNK_SIZE).toInt()
            return parts.size == expected && offset() == size
        }

        fun assemble(): ByteArray {
            val out = ByteArray(size.toInt())
            for ((part, bytes) in parts.toSortedMap()) {
                System.arraycopy(bytes, 0, out, (part - 1) * STAGED_CHUNK_SIZE.toInt(), bytes.size)
            }
            return out
        }
    }

    private companion object {
        const val STAGED_CHUNK_SIZE = 8L
    }
}
