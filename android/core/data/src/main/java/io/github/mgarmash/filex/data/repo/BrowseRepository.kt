package io.github.mgarmash.filex.data.repo

import io.github.mgarmash.filex.api.FilexApi
import io.github.mgarmash.filex.api.FilexApiException
import io.github.mgarmash.filex.api.NotFoundException
import io.github.mgarmash.filex.api.UnauthorizedException
import io.github.mgarmash.filex.data.db.RemoteEntryDao
import io.github.mgarmash.filex.data.db.RemoteEntryRow
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemoteEntry
import io.github.mgarmash.filex.model.RemotePath
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

enum class RefreshError {
    OFFLINE,
    NOT_FOUND,
    FORBIDDEN,
    SERVER,
}

sealed interface RefreshResult {
    data object Success : RefreshResult
    data class Failure(val error: RefreshError) : RefreshResult
}

data class FolderState(
    val entries: List<RemoteEntry>,
    val fetchedAt: Long?,
    val readOnly: Boolean,
    val refreshError: RefreshError?,
) {
    val hasCache: Boolean
        get() = fetchedAt != null
}

class BrowseRepository(
    private val remoteEntryDaoProvider: () -> RemoteEntryDao,
    private val apiProvider: suspend (AccountId) -> FilexApi?,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val refreshErrors = MutableStateFlow<Map<FolderKey, RefreshError>>(emptyMap())

    fun observeFolder(accountId: AccountId, path: String): Flow<FolderState> {
        val parent = canonicalFolderPath(path)
        return combine(
            remoteEntryDaoProvider().observeChildren(accountId, parent),
            remoteEntryDaoProvider().observeFolderFetch(accountId, parent),
            refreshErrors,
        ) { rows, fetch, errors ->
            FolderState(
                entries = rows.mapNotNull(::toRemoteEntry),
                fetchedAt = fetch?.fetchedAt,
                readOnly = fetch?.readOnly == true,
                refreshError = errors[FolderKey(accountId, parent)],
            )
        }.flowOn(Dispatchers.Default)
    }

    suspend fun refresh(accountId: AccountId, path: String): RefreshResult = withContext(workDispatcher) {
        val parent = canonicalFolderPath(path)
        val api = apiProvider(accountId) ?: return@withContext recordFailure(accountId, parent, RefreshError.OFFLINE)
        try {
            if (parent == STORAGES_PARENT) {
                refreshStorages(accountId, api)
            } else {
                refreshRemoteFolder(accountId, api, parent)
            }
            clearFailure(accountId, parent)
            RefreshResult.Success
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            recordFailure(accountId, parent, classifyRefreshError(error))
        } catch (error: IllegalArgumentException) {
            recordFailure(accountId, parent, RefreshError.NOT_FOUND)
        }
    }

    suspend fun createFolder(accountId: AccountId, parentPath: String, name: String): RefreshResult {
        require(isValidNewFolderName(name)) { "invalid folder name" }
        val parent = try {
            RemotePath.parse(parentPath)
        } catch (error: IllegalArgumentException) {
            return RefreshResult.Failure(RefreshError.NOT_FOUND)
        }
        return mutateAndRefresh(accountId, parent.toString()) { api ->
            api.mkdir(parent.child(name))
        }
    }

    suspend fun delete(accountId: AccountId, path: String): RefreshResult {
        val remote = try {
            RemotePath.parse(path)
        } catch (error: IllegalArgumentException) {
            return RefreshResult.Failure(RefreshError.NOT_FOUND)
        }
        if (remote.isRoot) return RefreshResult.Failure(RefreshError.FORBIDDEN)
        return mutateAndRefresh(accountId, remote.parent().toString()) { api ->
            api.delete(remote)
        }
    }

    private suspend fun mutateAndRefresh(
        accountId: AccountId,
        parentPath: String,
        mutation: suspend (FilexApi) -> Unit,
    ): RefreshResult = withContext(workDispatcher) {
        val parent = canonicalFolderPath(parentPath)
        val api = apiProvider(accountId) ?: return@withContext recordFailure(accountId, parent, RefreshError.OFFLINE)
        try {
            mutation(api)
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            return@withContext recordFailure(accountId, parent, classifyRefreshError(error))
        }
        refresh(accountId, parent)
    }

    private suspend fun refreshStorages(accountId: AccountId, api: FilexApi) {
        val fetchedAt = nowMillis()
        val rows = storageRows(api.storages(), fetchedAt, accountId)
        remoteEntryDaoProvider().replaceChildren(
            accountId = accountId,
            parent = STORAGES_PARENT,
            rows = rows,
            fetchedAt = fetchedAt,
            readOnly = true,
        )
    }

    private suspend fun refreshRemoteFolder(accountId: AccountId, api: FilexApi, parent: String) {
        val dir = RemotePath.parse(parent)
        val listing = api.list(dir)
        val fetchedAt = nowMillis()
        remoteEntryDaoProvider().replaceChildren(
            accountId = accountId,
            parent = parent,
            rows = entriesToRows(parent, listing.entries, fetchedAt, accountId),
            fetchedAt = fetchedAt,
            readOnly = listing.readOnly,
        )
    }

    private fun recordFailure(accountId: AccountId, path: String, error: RefreshError): RefreshResult {
        refreshErrors.update { current -> current + (FolderKey(accountId, path) to error) }
        return RefreshResult.Failure(error)
    }

    private fun clearFailure(accountId: AccountId, path: String) {
        refreshErrors.update { current ->
            val key = FolderKey(accountId, path)
            if (key in current) current - key else current
        }
    }

    private data class FolderKey(val accountId: AccountId, val path: String)

    private fun classifyRefreshError(error: IOException): RefreshError = when {
        error is NotFoundException -> RefreshError.NOT_FOUND
        error is UnauthorizedException -> RefreshError.FORBIDDEN
        error is FilexApiException && error.status == 403 -> RefreshError.FORBIDDEN
        error is FilexApiException -> RefreshError.SERVER
        else -> RefreshError.OFFLINE
    }

    private fun toRemoteEntry(row: RemoteEntryRow): RemoteEntry? = runCatching {
        RemoteEntry(
            path = RemotePath.parse(row.path),
            type = row.type,
            size = row.size,
            lastModified = row.lastModified,
            nodeId = row.nodeId,
            mimeType = row.mime,
            thumbUrl = row.thumbUrl,
        )
    }.getOrNull()

    private fun canonicalFolderPath(path: String): String {
        if (path == STORAGES_PARENT) return STORAGES_PARENT
        return runCatching { RemotePath.parse(path).toString() }.getOrDefault(path)
    }

    companion object {
        const val STORAGES_PARENT = ""

        fun isValidNewFolderName(name: String): Boolean =
            name.isNotEmpty() && '/' !in name && name != "." && name != ".."
    }
}

internal fun storageRows(storages: List<String>, fetchedAt: Long, accountId: AccountId): List<RemoteEntryRow> =
    storages.map { storage ->
        RemoteEntryRow(
            accountId = accountId,
            path = "$storage://",
            parent = BrowseRepository.STORAGES_PARENT,
            name = storage,
            type = EntryType.DIR,
            size = 0L,
            lastModified = 0L,
            nodeId = 0L,
            mime = null,
            thumbUrl = null,
            fetchedAt = fetchedAt,
        )
    }

internal fun entriesToRows(
    parent: String,
    entries: List<RemoteEntry>,
    fetchedAt: Long,
    accountId: AccountId,
): List<RemoteEntryRow> = entries.map { entry ->
    val path = entry.path.toString()
    RemoteEntryRow(
        accountId = accountId,
        path = path,
        parent = parent,
        name = entry.path.name.ifEmpty { path.substringAfterLast('/') },
        type = entry.type,
        size = entry.size,
        lastModified = entry.lastModified,
        nodeId = entry.nodeId,
        mime = entry.mimeType,
        thumbUrl = entry.thumbUrl,
        fetchedAt = fetchedAt,
    )
}
