// Ported from BRF-Tech/filex v0.62.1 backend/internal/cliclient/api.go (MIT)
package io.github.mgarmash.filex.api

import io.github.mgarmash.filex.api.dto.CapabilitiesDto
import io.github.mgarmash.filex.api.dto.ChangesDto
import io.github.mgarmash.filex.api.dto.CreateShareRequest
import io.github.mgarmash.filex.api.dto.CreateShareResponse
import io.github.mgarmash.filex.api.dto.DeleteItem
import io.github.mgarmash.filex.api.dto.DeleteRequest
import io.github.mgarmash.filex.api.dto.DesktopExchangeRequest
import io.github.mgarmash.filex.api.dto.HealthDto
import io.github.mgarmash.filex.api.dto.ListingDto
import io.github.mgarmash.filex.api.dto.MeDto
import io.github.mgarmash.filex.api.dto.MkdirRequest
import io.github.mgarmash.filex.api.dto.MySharesDto
import io.github.mgarmash.filex.api.dto.NotificationPageDto
import io.github.mgarmash.filex.api.dto.NotificationTargetDto
import io.github.mgarmash.filex.api.dto.OkResponse
import io.github.mgarmash.filex.api.dto.OpStatusDto
import io.github.mgarmash.filex.api.dto.PasswordLoginRequest
import io.github.mgarmash.filex.api.dto.PasswordLoginResponse
import io.github.mgarmash.filex.api.dto.PushDeviceDto
import io.github.mgarmash.filex.api.dto.PushKeysDto
import io.github.mgarmash.filex.api.dto.PushStatusDto
import io.github.mgarmash.filex.api.dto.PushSubscribeRequest
import io.github.mgarmash.filex.api.dto.StagedBeginRequest
import io.github.mgarmash.filex.api.dto.StagedCommitDto
import io.github.mgarmash.filex.api.dto.StagedSessionDto
import io.github.mgarmash.filex.api.dto.StagedStatusDto
import io.github.mgarmash.filex.api.dto.TokenResponse
import io.github.mgarmash.filex.api.dto.UnreadCountDto
import io.github.mgarmash.filex.api.dto.filexJson
import io.github.mgarmash.filex.api.upload.OpStatus
import io.github.mgarmash.filex.api.upload.StagedCommit
import io.github.mgarmash.filex.api.upload.StagedSession
import io.github.mgarmash.filex.api.upload.StagedStatus
import io.github.mgarmash.filex.api.upload.UploadResult
import io.github.mgarmash.filex.api.upload.UploadSource
import io.github.mgarmash.filex.api.upload.UploadSourceRequestBody
import io.github.mgarmash.filex.model.Account
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.model.RemoteEntry
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.model.ServerInfo
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody

private const val DEFAULT_CHUNK_SIZE = 8L * 1024L * 1024L
private const val ERROR_BODY_LIMIT = 4096
private const val DOWNLOAD_CHUNK_SIZE = 64 * 1024
private const val SKIP_AUTH_HEADER = "X-Filex-Skip-Auth"
private val JSON_MEDIA_TYPE: MediaType = "application/json; charset=utf-8".toMediaType()

class FilexClient(config: Config) : FilexApi {
    data class Config(
        val baseUrl: String,
        val tokenProvider: () -> String?,
        val userAgent: String,
        val okHttp: OkHttpClient,
        val debugLogging: Boolean = false,
        val logger: (String) -> Unit = {},
        val onUnauthorized: () -> Unit = {},
    ) {
        init {
            require(userAgent.isNotBlank()) { "userAgent must not be blank" }
            normalizeBaseUrl(baseUrl)
        }
    }

    private val baseUrl = normalizeBaseUrl(config.baseUrl)
    private val onUnauthorized = config.onUnauthorized
    private val http: OkHttpClient = config.okHttp.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .addInterceptor(AuthAndUserAgentInterceptor(config.tokenProvider, config.userAgent))
        .apply {
            if (config.debugLogging) {
                addInterceptor(RedactingLoggingInterceptor(config.logger))
            }
        }
        .build()

    override suspend fun health(): Boolean {
        val body = requestJson(newRequest("GET", "/healthz"))
        return decode(body, HealthDto.serializer(), "health").status == "ok"
    }

    override suspend fun capabilities(): ServerInfo {
        val body = requestJson(newRequest("GET", "/api/capabilities"))
        val dto = decode(body, CapabilitiesDto.serializer(), "capabilities")
        return ServerInfo(
            release = dto.release.orEmpty(),
            version = dto.version.orEmpty(),
            chunkSize = dto.chunk_size ?: DEFAULT_CHUNK_SIZE,
            maxUploadSize = dto.max_upload_size ?: 0L,
            shareMaxTtlDays = dto.share_max_ttl_days,
            searchEnabled = dto.search_enabled ?: false,
        )
    }

    override suspend fun me(): Account {
        val body = requestJson(newRequest("GET", "/api/auth/me"))
        val user = decode(body, MeDto.serializer(), "me").user
        return Account(
            userId = user.id,
            email = user.email,
            username = user.username,
            locale = user.locale,
        )
    }

    override suspend fun exchangeDesktopCode(state: String, code: String, verifier: String): String {
        val payload = filexJson.encodeToString(
            DesktopExchangeRequest.serializer(),
            DesktopExchangeRequest(state, code, verifier),
        )
        val body = requestJson(
            newRequest("POST", "/api/auth/desktop/exchange", body = jsonBody(payload), authenticated = false),
        )
        val token = decode(body, TokenResponse.serializer(), "desktop exchange").token
        return token?.takeUnless { it.isEmpty() }
            ?: throw IOException("filex desktop exchange answer did not contain a token")
    }

    override suspend fun passwordLogin(login: String, password: String, totp: String?): String {
        val payload = filexJson.encodeToString(
            PasswordLoginRequest.serializer(),
            PasswordLoginRequest(email = login, password = password, totp = totp),
        )
        val body = requestJson(
            newRequest("POST", "/api/auth/login", body = jsonBody(payload), authenticated = false),
        )
        val dto = decode(body, PasswordLoginResponse.serializer(), "password login")
        if (dto.handoff != null && dto.handoff !is JsonNull) {
            throw FilexApiException(
                status = 200,
                code = "handoff_unsupported",
                message = "this server requires a multi-tenant hand-off; use browser sign-in instead of password sign-in",
                body = body,
            )
        }
        return dto.token?.takeUnless { it.isEmpty() }
            ?: throw IOException("filex password login answer did not contain a token")
    }

    override suspend fun storages(): List<String> {
        val body = requestJson(
            newRequest("GET", MANAGER_PATH, query = listOf("action" to "index")),
        )
        return decode(body, ListingDto.serializer(), "storages").storages
    }

    override suspend fun list(dir: RemotePath): Listing {
        val body = requestJson(
            newRequest(
                "GET",
                MANAGER_PATH,
                query = listOf("action" to "index", "path" to dir.toString()),
            ),
        )
        val dto = decode(body, ListingDto.serializer(), "listing")
        val entries = dto.files.map { file -> file.toRemoteEntry(dir) }
        return Listing(entries = entries, readOnly = dto.read_only)
    }

    override suspend fun changes(dir: RemotePath, since: String?): ChangesResult = withContext(Dispatchers.IO) {
        val query = mutableListOf("action" to "changes", "path" to dir.toString())
        if (since != null) query += "since" to since
        val response = execute(newRequest("GET", MANAGER_PATH, query = query))
        response.use {
            if (it.code == 501) {
                return@withContext ChangesResult.Unsupported
            }
            val body = if (it.isSuccessful) it.body.string() else throw it.toApiException()
            val dto = decode(body, ChangesDto.serializer(), "changes")
            val cursor = dto.cursor?.takeUnless { cursor -> cursor.isEmpty() }
                ?: return@withContext ChangesResult.Unsupported
            if (dto.changed) ChangesResult.Changed(cursor) else ChangesResult.Unchanged(cursor)
        }
    }

    override suspend fun mkdir(path: RemotePath) {
        require(!path.isRoot) { "mkdir needs a folder path below the storage root" }
        val payload = filexJson.encodeToString(
            MkdirRequest.serializer(),
            MkdirRequest(path = path.parent().toString(), name = path.name),
        )
        requestJson(
            newRequest("POST", MANAGER_PATH, query = listOf("action" to "newfolder"), body = jsonBody(payload)),
        )
    }

    override suspend fun delete(path: RemotePath) {
        require(!path.isRoot) { "refusing to delete a storage root" }
        val payload = filexJson.encodeToString(
            DeleteRequest.serializer(),
            DeleteRequest(path = path.parent().toString(), items = listOf(DeleteItem(path.toString()))),
        )
        requestJson(
            newRequest("POST", MANAGER_PATH, query = listOf("action" to "delete"), body = jsonBody(payload)),
        )
    }

    override suspend fun download(
        path: RemotePath,
        expectedSize: Long,
        offset: Long,
        sink: (InputStream) -> Unit,
    ): DownloadResult = withContext(Dispatchers.IO) {
        require(!path.isRoot) { "download needs a file path, not a storage root" }
        require(offset >= 0) { "offset must not be negative" }
        val request = newRequest(
            "GET",
            MANAGER_PATH,
            query = listOf("action" to "download", "path" to path.toString()),
        ).newBuilder()
            .header("Range", "bytes=$offset-")
            .build()
        val response = execute(request)
        response.use {
            var declaredTotal: Long? = null
            when (it.code) {
                200 -> {
                    if (offset != 0L) {
                        throw IOException("$path: the server answered a resumed download with 200 instead of 206; nothing was written")
                    }
                    declaredTotal = it.body.contentLength().takeUnless { length -> length < 0L }
                }
                206 -> {
                    val range = parseContentRange(it.header("Content-Range"))
                        ?: throw IOException("$path: the server answered bytes=$offset- with ${it.header("Content-Range") ?: "no Content-Range"}; nothing was written")
                    if (range.start != offset || range.end != range.total - 1 || range.total <= 0) {
                        throw IOException("$path: the server answered bytes=$offset- with \"${it.header("Content-Range")}\" instead of the requested file window; nothing was written")
                    }
                    declaredTotal = range.total
                }
                416 -> {
                    val total = parseUnsatisfiedRangeTotal(it.header("Content-Range"))
                    if (total == 0L && expectedSize <= 0L) {
                        sink(ByteArrayInputStream(ByteArray(0)))
                        return@withContext DownloadResult(bytesWritten = 0)
                    }
                    throw it.toApiException()
                }
                else -> throw it.toApiException()
            }

            if (expectedSize >= 0 && declaredTotal != null && declaredTotal != expectedSize) {
                throw SizeMismatchException(path.toString(), expectedSize, declaredTotal)
            }
            val expectedBodyBytes = when {
                expectedSize >= 0 -> expectedSize - offset
                declaredTotal != null -> declaredTotal - offset
                else -> null
            }
            if (expectedBodyBytes != null && expectedBodyBytes < 0) {
                throw IOException("$path: resume offset $offset is beyond the file size")
            }

            val input = CountingChunkedInputStream(it.body.byteStream())
            sink(input)
            val written = input.count
            if (expectedBodyBytes != null && written != expectedBodyBytes) {
                val expectedTotal = if (expectedSize >= 0) expectedSize else declaredTotal ?: expectedBodyBytes
                throw SizeMismatchException(path.toString(), expectedTotal, offset + written)
            }
            DownloadResult(bytesWritten = written)
        }
    }

    override suspend fun uploadMultipart(
        dir: RemotePath,
        name: String,
        source: UploadSource,
        expect: String?,
        progress: (Long) -> Unit,
    ): UploadResult {
        require(name.isNotBlank()) { "upload name must not be blank" }
        val fileBody = UploadSourceRequestBody(source, offset = 0, length = source.size, progress = progress)
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("path", dir.toString())
            .apply {
                if (!expect.isNullOrEmpty()) addFormDataPart("expect", expect)
            }
            .addFormDataPart("file[]", name, fileBody)
            .build()
        val body = requestJson(
            newRequest("POST", MANAGER_PATH, query = listOf("action" to "upload"), body = multipart),
        )
        val dto = decode(body, ListingDto.serializer(), "upload listing")
        val entry = dto.files.firstOrNull { it.basename == name }?.toRemoteEntry(dir)
        return UploadResult(path = dir.child(name), entry = entry, nodeId = entry?.nodeId ?: 0L)
    }

    override suspend fun stagedBegin(dir: RemotePath, name: String, size: Long, sha256Hex: String): StagedSession {
        require(size >= 0) { "size must not be negative" }
        val payload = filexJson.encodeToString(
            StagedBeginRequest.serializer(),
            StagedBeginRequest(path = dir.toString(), name = name, size = size, hash = "sha256:$sha256Hex"),
        )
        val body = requestJson(newRequest("POST", "/api/files/upload/begin", body = jsonBody(payload)))
        val dto = decode(body, StagedSessionDto.serializer(), "staged upload begin")
        return StagedSession(
            id = dto.id,
            chunkSize = dto.chunk_size,
            offset = dto.offset,
            totalSize = dto.total_size,
            state = dto.state,
        )
    }

    override suspend fun stagedStatus(id: String): StagedStatus {
        val body = requestJson(newRequest("GET", "/api/files/upload/$id"))
        return decode(body, StagedStatusDto.serializer(), "staged upload status").toStagedStatus()
    }

    override suspend fun stagedPut(
        id: String,
        source: UploadSource,
        offset: Long,
        length: Long,
        total: Long,
        progress: (Long) -> Unit,
    ): StagedStatus {
        require(offset >= 0) { "offset must not be negative" }
        require(length > 0) { "length must be positive" }
        require(offset + length <= total) { "chunk range is beyond the total size" }
        val body = UploadSourceRequestBody(source, offset, length, progress)
        val request = newRequest("PUT", "/api/files/upload/$id", body = body)
            .newBuilder()
            .header("Content-Type", "application/octet-stream")
            .header("Content-Range", "bytes $offset-${offset + length - 1}/$total")
            .build()
        val responseBody = requestJson(request)
        return decode(responseBody, StagedStatusDto.serializer(), "staged upload chunk").toStagedStatus()
    }

    override suspend fun stagedCommit(id: String, expect: String?): StagedCommit {
        val query = if (expect.isNullOrEmpty()) emptyList() else listOf("expect" to expect)
        val body = requestJson(
            newRequest("POST", "/api/files/upload/$id/commit", query = query, body = emptyBody()),
        )
        val dto = decode(body, StagedCommitDto.serializer(), "staged upload commit")
        return StagedCommit(
            opId = dto.op_id,
            nodeId = dto.node_id,
            path = dto.path,
            transferState = dto.transfer_state,
        )
    }

    override suspend fun stagedAbort(id: String) {
        requestJson(newRequest("DELETE", "/api/files/upload/$id"))
    }

    override suspend fun op(id: Long): OpStatus {
        val body = requestJson(newRequest("GET", "/api/files/ops/$id"))
        val dto = decode(body, OpStatusDto.serializer(), "operation status")
        return OpStatus(
            id = dto.id,
            kind = dto.kind,
            status = dto.status,
            total = dto.total,
            done = dto.done,
            failed = dto.failed,
            error = dto.error,
        )
    }

    override suspend fun createShare(
        path: RemotePath,
        pin: Boolean,
        expiresAt: Instant?,
        maxDownloads: Int?,
    ): CreatedShare {
        require(!path.isRoot) { "share needs a file or folder path, not a storage root" }
        val payload = filexJson.encodeToString(
            CreateShareRequest.serializer(),
            CreateShareRequest(
                path = path.toString(),
                password = if (pin) true else null,
                expires_at = expiresAt?.toString(),
                max_downloads = maxDownloads,
            ),
        )
        val body = requestJson(newRequest("POST", "/api/files/share", body = jsonBody(payload)))
        val dto = decode(body, CreateShareResponse.serializer(), "share creation")
        val share = dto.share
        return CreatedShare(
            id = share.id,
            token = share.token,
            url = share.url,
            kind = share.kind,
            hasPin = share.has_pin,
            passwordPin = share.password_pin,
            expiresAt = parseInstant(share.expires_at),
            maxDownloads = share.max_downloads,
            expiryClamped = dto.expiry_clamped || share.expiry_clamped,
        )
    }

    override suspend fun myShares(activeOnly: Boolean, limit: Int, offset: Int): SharePage {
        val query = mutableListOf("limit" to limit.toString(), "offset" to offset.toString())
        if (activeOnly) query += "active" to "true"
        val body = requestJson(newRequest("GET", "/api/shares", query = query))
        val dto = decode(body, MySharesDto.serializer(), "my shares")
        return SharePage(
            items = dto.items.map { item ->
                val share = item.share
                MyShare(
                    id = share.id,
                    token = share.token,
                    url = item.url,
                    kind = share.kind,
                    nodePath = item.node_path,
                    storageName = item.storage_name,
                    hasPin = share.has_pin,
                    expiresAt = parseInstant(share.expires_at),
                    maxDownloads = share.max_downloads,
                    downloadCount = share.download_count,
                    state = share.state,
                    createdAt = parseInstant(share.created_at),
                )
            },
            total = dto.total,
        )
    }

    override suspend fun revokeShare(id: Long) {
        require(id > 0) { "bad share id $id" }
        val body = requestJson(newRequest("DELETE", "/api/files/share/$id"))
        if (!decode(body, OkResponse.serializer(), "share revocation").ok) {
            throw IOException("share revocation answer did not confirm success")
        }
    }

    override suspend fun notifications(unreadOnly: Boolean, limit: Int, offset: Int): NotificationPage {
        val query = listOf(
            "unread" to unreadOnly.toString(),
            "limit" to limit.toString(),
            "offset" to offset.toString(),
        )
        val body = requestJson(newRequest("GET", "/api/notifications", query = query))
        val dto = decode(body, NotificationPageDto.serializer(), "notifications")
        return NotificationPage(
            items = dto.items.map { item ->
                BellNotification(
                    id = item.id,
                    event = item.event,
                    severity = item.severity,
                    title = item.title,
                    body = item.body,
                    meta = item.meta,
                    target = item.target.toNotificationTarget(),
                    opens = item.opens ?: false,
                    createdAt = parseInstant(item.created_at),
                    readAt = parseInstant(item.read_at),
                )
            },
            total = dto.total,
        )
    }

    override suspend fun unreadCount(): Int {
        val body = requestJson(newRequest("GET", "/api/notifications/unread-count"))
        return decode(body, UnreadCountDto.serializer(), "unread notification count").count
    }

    override suspend fun markRead(id: Long) {
        require(id > 0) { "bad notification id $id" }
        requestJson(newRequest("POST", "/api/notifications/$id/read", body = emptyBody()))
    }

    override suspend fun markAllRead() {
        requestJson(newRequest("POST", "/api/notifications/read-all", body = emptyBody()))
    }

    override suspend fun pushStatus(session: String): PushStatus {
        val body = requestJson(withSession(newRequest("GET", "/api/notifications/push"), session))
        val dto = decode(body, PushStatusDto.serializer(), "push status")
        return PushStatus(
            available = dto.available,
            reason = dto.reason,
            publicKey = dto.public_key,
            devices = dto.devices.map(PushDeviceDto::toPushDevice),
        )
    }

    override suspend fun pushSubscribe(
        session: String,
        endpoint: String,
        p256dh: String,
        auth: String,
        label: String,
    ): Long {
        val payload = filexJson.encodeToString(
            PushSubscribeRequest.serializer(),
            PushSubscribeRequest(endpoint = endpoint, keys = PushKeysDto(p256dh = p256dh, auth = auth), label = label),
        )
        val body = requestJson(
            withSession(newRequest("POST", "/api/notifications/push/subscriptions", body = jsonBody(payload)), session),
        )
        val id = decode(body, PushDeviceDto.serializer(), "push subscription").id
        if (id <= 0) throw IOException("push subscription answer carried no device id")
        return id
    }

    private fun newRequest(
        method: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        body: RequestBody? = null,
        authenticated: Boolean = true,
    ): Request {
        val base = (baseUrl + path).toHttpUrlOrNull()
            ?: throw IllegalArgumentException("invalid filex endpoint URL for $path")
        val urlBuilder = base.newBuilder()
        for ((name, value) in query) {
            urlBuilder.addQueryParameter(name, value)
        }
        val builder = Request.Builder()
            .url(urlBuilder.build())
            .method(method, body)
        if (!authenticated) {
            builder.header(SKIP_AUTH_HEADER, "1")
        }
        return builder.build()
    }

    private suspend fun execute(request: Request): Response = withContext(Dispatchers.IO) {
        val call = http.newCall(request)
        val completion = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause is kotlinx.coroutines.CancellationException) call.cancel()
        }
        try {
            call.execute().also { response ->
                if (response.code == 401) onUnauthorized()
            }
        } finally {
            completion.dispose()
        }
    }

    private suspend fun requestJson(request: Request): String = withContext(Dispatchers.IO) {
        val response = execute(request)
        response.use {
            if (!it.isSuccessful) throw it.toApiException()
            it.body.string()
        }
    }

    private fun <T> decode(body: String, serializer: KSerializer<T>, what: String): T {
        try {
            return filexJson.decodeFromString(serializer, body)
        } catch (error: SerializationException) {
            throw IOException("parse $what: ${error.message}", error)
        }
    }

    private fun jsonBody(payload: String): RequestBody = payload.toRequestBody(JSON_MEDIA_TYPE)

    private fun emptyBody(): RequestBody = ByteArray(0).toRequestBody(null)

    private fun withSession(request: Request, session: String): Request {
        require(session.isNotBlank()) { "push session must not be blank" }
        return request.newBuilder()
            .header("Authorization", "Bearer $session")
            .build()
    }

    private class AuthAndUserAgentInterceptor(
        private val tokenProvider: () -> String?,
        private val userAgent: String,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val original = chain.request()
            val authenticated = original.header(SKIP_AUTH_HEADER) == null
            val builder = original.newBuilder()
                .removeHeader(SKIP_AUTH_HEADER)
                .header("User-Agent", userAgent)
            if (authenticated && original.header("Authorization") == null) {
                tokenProvider()?.takeUnless { it.isEmpty() }?.let { token ->
                    builder.header("Authorization", "Bearer $token")
                }
            }
            return chain.proceed(builder.build())
        }
    }

    companion object {
        private const val MANAGER_PATH = "/api/files/manager"

        /** Normalises a server URL: adds https://, requires http(s), keeps a path prefix, drops trailing slashes. */
        fun normalizeBaseUrl(raw: String): String {
            var value = raw.trim()
            require(value.isNotEmpty()) { "server URL must not be empty" }
            if (!value.contains("://")) value = "https://$value"
            val parsed = value.toHttpUrlOrNull() ?: throw IllegalArgumentException("invalid server URL: $raw")
            require(parsed.scheme == "http" || parsed.scheme == "https") { "server URL must use http or https" }
            require(parsed.query == null) { "server URL must not contain a query" }
            require(parsed.fragment == null) { "server URL must not contain a fragment" }
            val path = parsed.encodedPath.trimEnd('/').ifEmpty { "/" }
            var normalized = parsed.newBuilder()
                .encodedPath(path)
                .build()
                .toString()
            while (normalized.endsWith('/')) normalized = normalized.dropLast(1)
            return normalized
        }
    }
}

private fun io.github.mgarmash.filex.api.dto.FileNodeDto.toRemoteEntry(fallbackDir: RemotePath): RemoteEntry {
    val entryPath = if (path.isNotEmpty()) RemotePath.parse(path) else fallbackDir.child(basename)
    return RemoteEntry(
        path = entryPath,
        type = when (type) {
            "file" -> EntryType.FILE
            "dir" -> EntryType.DIR
            else -> throw IOException("listing entry $basename has unknown type \"$type\"")
        },
        size = size,
        lastModified = last_modified,
        nodeId = id,
        mimeType = mime_type?.takeUnless { it.isEmpty() },
        thumbUrl = thumb_url?.takeUnless { it.isEmpty() },
    )
}

private fun StagedStatusDto.toStagedStatus(): StagedStatus =
    StagedStatus(
        id = id,
        offset = offset,
        received = received,
        totalSize = total_size,
        chunkSize = chunk_size,
        state = state,
        complete = complete,
        error = error,
        opId = op_id,
        nodeId = node_id,
    )

private fun NotificationTargetDto?.toNotificationTarget(): NotificationTarget {
    val kind = when (this?.kind) {
        "file" -> NotificationTargetKind.FILE
        "dir" -> NotificationTargetKind.DIR
        "share" -> NotificationTargetKind.SHARE
        "trash" -> NotificationTargetKind.TRASH
        "app" -> NotificationTargetKind.APP
        else -> NotificationTargetKind.NONE
    }
    return NotificationTarget(
        kind = kind,
        storage = this?.storage?.takeUnless { it.isEmpty() },
        path = this?.path?.takeUnless { it.isEmpty() },
        id = this?.id?.takeUnless { it.isEmpty() },
    )
}

private fun PushDeviceDto.toPushDevice(): PushDevice =
    PushDevice(
        id = id,
        endpointHash = endpoint_hash,
        label = label,
        service = service,
        createdAt = parseInstant(created_at),
        lastOkAt = parseInstant(last_ok_at),
    )

private fun parseInstant(value: String?): Instant? {
    val text = value?.takeUnless { it.isBlank() } ?: return null
    return runCatching { OffsetDateTime.parse(text).toInstant() }.getOrNull()
}

private data class ContentRange(val start: Long, val end: Long, val total: Long)

private fun parseContentRange(value: String?): ContentRange? {
    val spec = value?.trim()?.takeIf { it.startsWith("bytes ") }?.substringAfter("bytes ") ?: return null
    val span = spec.substringBefore('/', missingDelimiterValue = "")
    val totalText = spec.substringAfter('/', missingDelimiterValue = "")
    if (span.isEmpty() || totalText.isEmpty()) return null
    val startText = span.substringBefore('-', missingDelimiterValue = "")
    val endText = span.substringAfter('-', missingDelimiterValue = "")
    val start = startText.trim().toLongOrNull() ?: return null
    val end = endText.trim().toLongOrNull() ?: return null
    val total = totalText.trim().toLongOrNull() ?: return null
    return ContentRange(start, end, total)
}

private fun parseUnsatisfiedRangeTotal(value: String?): Long? {
    val total = value?.trim()?.takeIf { it.startsWith("bytes */") }?.substringAfter("bytes */") ?: return null
    return total.trim().toLongOrNull()?.takeUnless { it < 0 }
}

internal class CountingChunkedInputStream(
    private val delegate: InputStream,
) : InputStream() {
    var count: Long = 0
        private set

    override fun read(): Int {
        val value = delegate.read()
        if (value >= 0) count++
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = delegate.read(buffer, offset, minOf(length, DOWNLOAD_CHUNK_SIZE))
        if (read > 0) count += read
        return read
    }

    override fun close() {
        delegate.close()
    }
}

private data class ErrorDetails(val code: String, val message: String, val totpRequired: Boolean, val captchaRequired: Boolean, val reason: String)

private fun parseErrorDetails(body: String): ErrorDetails {
    val json = runCatching { filexJson.parseToJsonElement(body) }.getOrNull() as? JsonObject
    val error = stringField(json?.get("error"))
    val codeField = stringField(json?.get("code"))
    val messageField = stringField(json?.get("message"))
    val clippedBody = body.trim().let { if (it.length > 200) it.substring(0, 200) else it }
    return ErrorDetails(
        code = error ?: codeField ?: "",
        message = messageField ?: error ?: clippedBody,
        totpRequired = (json?.get("totp_required") as? JsonPrimitive)?.booleanOrNull == true,
        captchaRequired = hasNonEmptyCaptcha(json?.get("captcha")),
        reason = stringField(json?.get("reason")).orEmpty(),
    )
}

private fun stringField(element: JsonElement?): String? =
    (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeUnless { it.isEmpty() }

private fun hasNonEmptyCaptcha(element: JsonElement?): Boolean = when (element) {
    null, JsonNull -> false
    is JsonPrimitive -> element.content.isNotEmpty()
    is JsonObject -> element.isNotEmpty()
    is JsonArray -> element.isNotEmpty()
}

private fun apiException(status: Int, body: String): FilexApiException {
    val details = parseErrorDetails(body)
    return when {
        details.code == "push_endpoint_refused" -> PushEndpointRefusedException(status, details.code, details.message, body)
        details.code == "push_keys_invalid" -> PushKeysInvalidException(status, details.code, details.message, body)
        details.code == "push_unavailable" -> PushUnavailableException(status, details.code, details.message, body, details.reason)
        details.totpRequired -> TotpRequiredException(status, details.code, details.message, body)
        details.captchaRequired -> CaptchaRequiredException(status, details.code, details.message, body)
        status == 401 -> UnauthorizedException(status, details.code, details.message, body)
        status == 404 -> NotFoundException(status, details.code, details.message, body)
        status == 412 -> PreconditionFailedException(status, details.code, details.message, body)
        else -> FilexApiException(status, details.code, details.message, body)
    }
}

private fun Response.toApiException(): FilexApiException {
    val body = body.readBoundedString(ERROR_BODY_LIMIT)
    val base = apiException(code, body)
    if (code != 202) return base
    return FilexApiException(
        status = base.status,
        code = base.code,
        message = "the server is still preparing this file and sent a status report instead of it (${base.message}); nothing was written",
        body = base.body,
    )
}

private fun ResponseBody.readBoundedString(limit: Int): String {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(1024)
    while (output.size() <= limit) {
        val remaining = limit + 1 - output.size()
        if (remaining <= 0) break
        val read = byteStream().read(buffer, 0, minOf(buffer.size, remaining))
        if (read < 0) break
        output.write(buffer, 0, read)
    }
    val bytes = output.toByteArray().copyOfRange(0, minOf(output.size(), limit))
    return String(bytes, contentType()?.charset() ?: Charsets.UTF_8)
}
