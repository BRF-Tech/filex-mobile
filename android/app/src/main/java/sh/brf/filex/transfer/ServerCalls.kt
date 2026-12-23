package sh.brf.filex.transfer

import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.model.RemotePath
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** The server answered, and not with what was asked. */
class ServerException(val status: Int, message: String) : IOException(message)

/** A file or folder already in a server folder; [sha256] where the server knows it. */
data class Existing(val dir: Boolean, val size: Long, val sha256: String?)

/** What an upload needs to know about the folder it goes to. */
data class FolderView(
    val readOnly: Boolean,
    /** End-to-end encrypted, or inside a vault: only the page can write there, it holds the key. */
    val encrypted: Boolean,
    val entries: Map<String, Existing>,
)

/** The few JSON calls of the background uploads, the backup and push that android/core's client does not have. */
class ServerCalls(private val http: OkHttpClient, private val userAgent: String) {

    /** The answer's object (empty for none). Throws [ServerException] for a status outside 2xx, IOException when unreachable. */
    fun json(
        method: String,
        server: String,
        path: String,
        token: String,
        body: JsonObject? = null,
        query: Map<String, String> = emptyMap(),
    ): JsonObject {
        val url = (server.trimEnd('/') + "/" + path).toHttpUrl().newBuilder()
        for ((name, value) in query) url.addQueryParameter(name, value)
        val payload = when {
            body != null -> body.toString().toRequestBody(JSON)
            method == "POST" || method == "PUT" || method == "PATCH" -> ByteArray(0).toRequestBody(null)
            else -> null
        }
        val request = Request.Builder()
            .url(url.build())
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("User-Agent", userAgent)
            .method(method, payload)
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) throw ServerException(response.code, "$method $path: HTTP ${response.code}")
            if (text.isBlank()) return JsonObject(emptyMap())
            return runCatching { Json.parseToJsonElement(text) as JsonObject }
                .getOrElse { throw IOException("$method $path: unreadable answer") }
        }
    }

    fun folder(server: String, token: String, folder: RemotePath): FolderView =
        parseFolder(json("GET", server, "api/files/manager", token, query = mapOf("action" to "index", "path" to folder.toString())))

    /**
     * Makes the folder, and the ones above it that are missing, with [client].
     * A parent this key cannot list is taken as there: the server answers for
     * the folder itself when it is made.
     */
    suspend fun ensureFolder(client: FilexClient, server: String, token: String, folder: RemotePath) {
        var at = RemotePath(folder.storage, "")
        var missing = false
        for (segment in folder.rel.split('/').filter { it.isNotEmpty() }) {
            val next = at.child(segment)
            if (!missing) {
                val there = try {
                    folder(server, token, at).entries[segment]
                } catch (error: ServerException) {
                    if (error.status == 401 || error.status >= 500) throw error
                    Existing(dir = true, size = 0, sha256 = null)
                }
                if (there != null && !there.dir) throw ServerException(409, "$next is a file")
                missing = there == null
            }
            if (missing) client.mkdir(next)
            at = next
        }
    }

    /**
     * The folder as the file view names it: `Files://Docs`; with several
     * storages also `Files/Docs`; with one, `Docs` alone. Null for a place
     * that holds no files of its own (the list of storages, the trash).
     */
    suspend fun resolve(client: FilexClient, shown: String): RemotePath? {
        val raw = shown.trim()
        val path = if (raw.contains("://")) {
            runCatching { RemotePath.parse(raw) }.getOrNull()
        } else {
            place(raw, client.storages())
        }
        return path?.takeIf { it.rel.split('/').none { segment -> segment in VIRTUAL } }
    }

    companion object {
        private val VIRTUAL = setOf(".trash", ".recent", ".starred", ".shared", ".home")

        fun place(raw: String, storages: List<String>): RemotePath? {
            val clean = raw.trim('/')
            if (storages.size == 1) return runCatching { RemotePath.parse("${storages[0]}://$clean") }.getOrNull()
            val storage = clean.substringBefore('/')
            if (storage !in storages) return null
            return runCatching { RemotePath.parse("$storage://${clean.substringAfter('/', "")}") }.getOrNull()
        }

        private val JSON = "application/json".toMediaType()

        fun parseFolder(answer: JsonObject): FolderView {
            fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
            val entries = (answer["files"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { row ->
                val name = row.text("basename") ?: return@mapNotNull null
                name to Existing(
                    dir = row.text("type") == "dir",
                    size = (row["size"] as? JsonPrimitive)?.longOrNull ?: 0L,
                    sha256 = row.text("sha256")?.lowercase()?.takeIf { it.isNotEmpty() },
                )
            }.toMap()
            return FolderView(
                readOnly = (answer["read_only"] as? JsonPrimitive)?.booleanOrNull ?: false,
                encrypted = !answer.text("e2e_root").isNullOrEmpty() || !answer.text("e2e_vault_root").isNullOrEmpty(),
                entries = entries,
            )
        }
    }
}
