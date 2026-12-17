package io.github.mgarmash.filex.data.repo

import io.github.mgarmash.filex.api.CreatedShare
import io.github.mgarmash.filex.api.FilexApi
import io.github.mgarmash.filex.api.FilexApiException
import io.github.mgarmash.filex.api.MyShare
import io.github.mgarmash.filex.api.NotFoundException
import io.github.mgarmash.filex.api.UnauthorizedException
import io.github.mgarmash.filex.data.db.ShareCacheRow
import io.github.mgarmash.filex.data.db.ShareCacheState
import io.github.mgarmash.filex.data.db.ShareDao
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

data class ShareLinkOptions(
    val pin: Boolean = false,
    val expiresAt: Instant? = null,
    val maxDownloads: Int? = null,
)

data class ShareLink(
    val id: Long,
    val token: String,
    val url: String,
    val remotePath: String,
    val hasPin: Boolean,
    val expiresAt: Long?,
    val maxDownloads: Int?,
    val downloadCount: Int,
    val state: ShareCacheState,
    val createdAt: Long,
)

enum class ShareError {
    OFFLINE,
    NOT_FOUND,
    FORBIDDEN,
    SERVER,
}

sealed interface ShareCreateResult {
    data class Success(val share: CreatedShare) : ShareCreateResult
    data class Failure(val error: ShareError) : ShareCreateResult
}

sealed interface ShareOperationResult {
    data object Success : ShareOperationResult
    data class Failure(val error: ShareError) : ShareOperationResult
}

class ShareRepository(
    private val shareDaoProvider: () -> ShareDao,
    private val apiProvider: suspend (AccountId) -> FilexApi?,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun create(accountId: AccountId, path: RemotePath, options: ShareLinkOptions): ShareCreateResult {
        require(options.maxDownloads == null || options.maxDownloads in 1..MAX_DOWNLOADS) {
            "maxDownloads must be empty or in 1..$MAX_DOWNLOADS"
        }
        return withContext(workDispatcher) {
            val api = apiProvider(accountId) ?: return@withContext ShareCreateResult.Failure(ShareError.OFFLINE)
            try {
                ShareCreateResult.Success(
                    api.createShare(
                        path = path,
                        pin = options.pin,
                        expiresAt = options.expiresAt,
                        maxDownloads = options.maxDownloads,
                    ),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: IOException) {
                ShareCreateResult.Failure(classifyShareError(error))
            }
        }
    }

    suspend fun refreshMine(accountId: AccountId): ShareOperationResult = withContext(workDispatcher) {
        val api = apiProvider(accountId) ?: return@withContext ShareOperationResult.Failure(ShareError.OFFLINE)
        try {
            val shares = mutableListOf<MyShare>()
            var offset = 0
            while (true) {
                val page = api.myShares(activeOnly = false, limit = PAGE_SIZE, offset = offset)
                shares += page.items
                offset += page.items.size
                if (page.items.isEmpty() || offset >= page.total || page.items.size < PAGE_SIZE) break
            }
            shareDaoProvider().replaceAll(accountId, shares.map { share -> toRow(accountId, share) })
            ShareOperationResult.Success
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            ShareOperationResult.Failure(classifyShareError(error))
        }
    }

    fun observeMine(accountId: AccountId): Flow<List<ShareLink>> =
        shareDaoProvider().observeMine(accountId).map { rows -> rows.map(::toShareLink) }

    suspend fun revoke(accountId: AccountId, id: Long): ShareOperationResult = withContext(workDispatcher) {
        val api = apiProvider(accountId) ?: return@withContext ShareOperationResult.Failure(ShareError.OFFLINE)
        try {
            api.revokeShare(id)
            shareDaoProvider().delete(accountId, id)
            ShareOperationResult.Success
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            ShareOperationResult.Failure(classifyShareError(error))
        }
    }

    private fun toRow(accountId: AccountId, share: MyShare): ShareCacheRow = ShareCacheRow(
        accountId = accountId,
        id = share.id,
        token = share.token,
        url = share.url,
        remotePath = canonicalSharePath(share),
        hasPin = share.hasPin,
        expiresAt = share.expiresAt?.toEpochMilli(),
        maxDownloads = share.maxDownloads,
        downloadCount = share.downloadCount,
        state = shareCacheState(share),
        createdAt = share.createdAt?.toEpochMilli() ?: 0L,
    )

    private fun shareCacheState(share: MyShare): ShareCacheState = when (share.state.lowercase()) {
        "active" -> ShareCacheState.ACTIVE
        "expired" -> ShareCacheState.EXPIRED
        "exhausted" -> ShareCacheState.EXHAUSTED
        "revoked" -> ShareCacheState.REVOKED
        else -> fallbackShareState(share)
    }

    private fun fallbackShareState(share: MyShare): ShareCacheState {
        val expiresAt = share.expiresAt?.toEpochMilli()
        if (expiresAt != null && expiresAt <= nowMillis()) return ShareCacheState.EXPIRED
        val maxDownloads = share.maxDownloads
        if (maxDownloads != null && share.downloadCount >= maxDownloads) return ShareCacheState.EXHAUSTED
        return if (share.state.isBlank()) ShareCacheState.ACTIVE else ShareCacheState.UNKNOWN
    }

    private fun canonicalSharePath(share: MyShare): String {
        if (share.nodePath.contains("://")) {
            return runCatching { RemotePath.parse(share.nodePath).toString() }.getOrDefault(share.nodePath)
        }
        if (share.storageName.isBlank()) return share.nodePath
        val rel = share.nodePath.trim('/')
        return runCatching { RemotePath(share.storageName, rel).toString() }
            .getOrDefault(if (rel.isEmpty()) "${share.storageName}://" else "${share.storageName}://$rel")
    }

    private fun toShareLink(row: ShareCacheRow): ShareLink = ShareLink(
        id = row.id,
        token = row.token,
        url = row.url,
        remotePath = row.remotePath,
        hasPin = row.hasPin,
        expiresAt = row.expiresAt,
        maxDownloads = row.maxDownloads,
        downloadCount = row.downloadCount,
        state = row.state,
        createdAt = row.createdAt,
    )

    private fun classifyShareError(error: IOException): ShareError = when {
        error is NotFoundException -> ShareError.NOT_FOUND
        error is UnauthorizedException -> ShareError.FORBIDDEN
        error is FilexApiException && error.status == 403 -> ShareError.FORBIDDEN
        error is FilexApiException -> ShareError.SERVER
        else -> ShareError.OFFLINE
    }

    companion object {
        const val PAGE_SIZE = 50
        const val MAX_DOWNLOADS = 9_999
    }
}
