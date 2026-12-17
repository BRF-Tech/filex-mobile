package io.github.mgarmash.filex.api

import io.github.mgarmash.filex.api.upload.OpStatus
import io.github.mgarmash.filex.api.upload.StagedCommit
import io.github.mgarmash.filex.api.upload.StagedSession
import io.github.mgarmash.filex.api.upload.StagedStatus
import io.github.mgarmash.filex.api.upload.UploadResult
import io.github.mgarmash.filex.api.upload.UploadSource
import io.github.mgarmash.filex.model.Account
import io.github.mgarmash.filex.model.RemoteEntry
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.model.ServerInfo
import java.io.InputStream
import java.time.Instant

/** One folder listing returned by the files manager. */
data class Listing(
    val entries: List<RemoteEntry>,
    val readOnly: Boolean,
)

sealed interface ChangesResult {
    data class Changed(val cursor: String) : ChangesResult
    data class Unchanged(val cursor: String) : ChangesResult
    data object Unsupported : ChangesResult
}

/** [bytesWritten] counts the bytes of this response body, not an earlier resumed prefix. */
data class DownloadResult(val bytesWritten: Long)

interface FilexApi {
    suspend fun health(): Boolean
    suspend fun capabilities(): ServerInfo
    suspend fun me(): Account
    suspend fun exchangeDesktopCode(state: String, code: String, verifier: String): String
    suspend fun passwordLogin(login: String, password: String, totp: String?): String

    suspend fun storages(): List<String>
    suspend fun list(dir: RemotePath): Listing
    suspend fun changes(dir: RemotePath, since: String?): ChangesResult
    suspend fun mkdir(path: RemotePath)
    suspend fun delete(path: RemotePath)

    suspend fun download(
        path: RemotePath,
        expectedSize: Long,
        offset: Long,
        sink: (InputStream) -> Unit,
    ): DownloadResult

    suspend fun uploadMultipart(
        dir: RemotePath,
        name: String,
        source: UploadSource,
        expect: String?,
        progress: (Long) -> Unit,
    ): UploadResult

    suspend fun stagedBegin(dir: RemotePath, name: String, size: Long, sha256Hex: String): StagedSession
    suspend fun stagedStatus(id: String): StagedStatus
    suspend fun stagedPut(
        id: String,
        source: UploadSource,
        offset: Long,
        length: Long,
        total: Long,
        progress: (Long) -> Unit,
    ): StagedStatus

    suspend fun stagedCommit(id: String, expect: String?): StagedCommit
    suspend fun stagedAbort(id: String)
    suspend fun op(id: Long): OpStatus

    suspend fun createShare(path: RemotePath, pin: Boolean, expiresAt: Instant?, maxDownloads: Int?): CreatedShare
    suspend fun myShares(activeOnly: Boolean, limit: Int, offset: Int): SharePage
    suspend fun revokeShare(id: Long)

    suspend fun notifications(unreadOnly: Boolean, limit: Int, offset: Int): NotificationPage
    suspend fun unreadCount(): Int
    suspend fun markRead(id: Long)
    suspend fun markAllRead()
    suspend fun pushStatus(session: String): PushStatus
    suspend fun pushSubscribe(session: String, endpoint: String, p256dh: String, auth: String, label: String): Long
}
