package io.github.mgarmash.filex.data.integration

import io.github.mgarmash.filex.api.FilexApi
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.api.NotFoundException
import io.github.mgarmash.filex.api.upload.UploadBookmark
import io.github.mgarmash.filex.api.upload.UploadBookmarkStore
import io.github.mgarmash.filex.api.upload.UploadSource
import io.github.mgarmash.filex.api.upload.Uploader
import io.github.mgarmash.filex.data.syncstore.ApiRemoteFs
import io.github.mgarmash.filex.model.RemoteEntry
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.RemoteFs
import io.github.mgarmash.filex.sync.SyncStateStore
import io.github.mgarmash.filex.sync.engine.SyncEngine
import io.github.mgarmash.filex.sync.fake.InMemoryStateStore
import io.github.mgarmash.filex.sync.local.JvmLocalFs
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.AssumptionViolatedException

class IntegrationServer private constructor(
    val baseUrl: String,
    val token: String,
) {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    val containerName: String

    init {
        val parsed = baseUrl.toHttpUrlOrNull() ?: throw IllegalStateException("FILEX_IT_URL is not a valid HTTP URL")
        containerName = "filex-it-${parsed.port}"
    }

    fun client(token: String = this.token): FilexClient = FilexClient(
        FilexClient.Config(
            baseUrl = baseUrl,
            tokenProvider = { token },
            userAgent = "filex-android/sync-integration-test (Android integration)",
            okHttp = http,
        ),
    )

    fun postJson(path: String, json: String, bearer: String = token): Pair<Int, String> {
        val request = Request.Builder()
            .url(baseUrl + path)
            .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Authorization", "Bearer $bearer")
            .build()
        http.newCall(request).execute().use { response ->
            return response.code to response.body.string()
        }
    }

    fun docker(vararg args: String): String {
        val command = listOf("docker") + args
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        val finished = process.waitFor(30, TimeUnit.SECONDS)
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        if (!finished) {
            process.destroyForcibly()
            throw IllegalStateException("docker ${args.joinToString(" ")} timed out")
        }
        if (process.exitValue() != 0) {
            throw IllegalStateException("docker ${args.joinToString(" ")} failed with ${process.exitValue()}: $output")
        }
        return output
    }

    fun stopContainer() {
        docker("stop", containerName)
    }

    fun startContainer() {
        docker("start", containerName)
    }

    suspend fun waitHealthy(api: FilexApi) {
        repeat(75) {
            if (runCatching { api.health() }.getOrDefault(false)) return
            delay(200)
        }
        throw IllegalStateException("the disposable filex container did not become healthy after restart")
    }

    companion object {
        private val LOCAL_HOSTS = setOf("127.0.0.1", "localhost")

        fun require(envPrefix: String = "FILEX_IT"): IntegrationServer {
            val urlName = "${envPrefix}_URL"
            val tokenName = "${envPrefix}_TOKEN"
            val baseUrl = System.getenv(urlName)
                ?: throw AssumptionViolatedException("$urlName is not set; start scripts/filex-test-server.sh")
            val parsed = baseUrl.toHttpUrlOrNull()
                ?: throw IllegalStateException("$urlName is not a valid HTTP URL")
            if (parsed.host !in LOCAL_HOSTS) {
                throw IllegalStateException("refusing to run integration tests against a non-local filex server")
            }
            val token = System.getenv(tokenName)
                ?: throw IllegalStateException("$tokenName is not set; the disposable-server environment is incomplete")
            return IntegrationServer(baseUrl, token)
        }
    }
}

class BytesUploadSource(
    private val bytes: ByteArray,
) : UploadSource {
    override val size: Long
        get() = bytes.size.toLong()

    override fun openAt(offset: Long): InputStream {
        require(offset in 0..bytes.size.toLong())
        return ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
    }
}

open class InMemoryUploadBookmarkStore : UploadBookmarkStore {
    private val lock = Any()
    private val rows = mutableMapOf<String, UploadBookmark>()

    override suspend fun find(key: String): UploadBookmark? = synchronized(lock) { rows[key] }

    override suspend fun save(bookmark: UploadBookmark) {
        synchronized(lock) { rows[bookmark.key] = bookmark }
    }

    override suspend fun delete(key: String) {
        synchronized(lock) { rows.remove(key) }
    }

    fun all(): List<UploadBookmark> = synchronized(lock) { rows.values.toList() }
}

class SyncIntegrationFixture(
    val server: IntegrationServer,
    val api: FilexApi,
    val root: RemotePath,
) {
    val zone = ZoneOffset.UTC
    val clock: Clock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), zone)

    fun engine(
        localRoot: File,
        store: SyncStateStore,
        bookmarks: UploadBookmarkStore,
        wrapRemote: (RemoteFs) -> RemoteFs = { it },
        api: FilexApi = this.api,
    ): SyncEngine {
        val uploader = Uploader(api, server.baseUrl, sleeper = {})
        val remote = wrapRemote(ApiRemoteFs(api, uploader, bookmarks))
        return SyncEngine(
            remote = remote,
            local = JvmLocalFs(localRoot),
            store = store,
            clock = clock,
            zone = zone,
            transfers = 2,
        )
    }

    suspend fun remoteEntry(path: RemotePath): RemoteEntry? {
        val parent = try {
            api.list(path.parent())
        } catch (_: NotFoundException) {
            return null
        }
        return parent.entries.firstOrNull { it.path.name == path.name }
    }

    suspend fun putRemoteFile(path: RemotePath, bytes: ByteArray) {
        val existing = remoteEntry(path)
        val expect = existing?.let { "${it.size}:${it.lastModified}" } ?: "none"
        api.uploadMultipart(path.parent(), path.name, BytesUploadSource(bytes), expect) {}
    }

    suspend fun readRemoteFile(path: RemotePath): ByteArray {
        val entry = requireNotNull(remoteEntry(path)) { "$path is missing on the server" }
        val output = ByteArrayOutputStream()
        val result = api.download(path, entry.size, 0) { input -> input.copyTo(output) }
        assertEquals(output.size().toLong(), result.bytesWritten)
        return output.toByteArray()
    }

    suspend fun remoteExists(path: RemotePath): Boolean = remoteEntry(path) != null

    fun renameRemote(path: RemotePath, newName: String) {
        val payload = "{\"path\":\"${path.parent()}\",\"item\":\"${path.name}\",\"name\":\"$newName\"}"
        val (status, body) = server.postJson("/api/files/manager?action=rename", payload)
        assertTrue("rename failed with $status: $body", status in 200..299)
    }
}
