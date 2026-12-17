package io.github.mgarmash.filex.data.repo

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.TransferDirection
import io.github.mgarmash.filex.data.db.TransferPurpose
import io.github.mgarmash.filex.data.db.TransferRow
import io.github.mgarmash.filex.data.db.TransferState
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemoteEntry
import io.github.mgarmash.filex.model.RemotePath
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** App-side enqueue/cancel operations implemented by the WorkManager facade in `:app`. */
interface TransferScheduler {
    /** Returns the durable work id attached to the transfer row. */
    fun enqueueTransfer(accountId: AccountId, id: Long, wifiOnly: Boolean): String
    fun cancelTransfer(accountId: AccountId, id: Long)
    fun enqueueCacheSweep()
}

enum class UploadCollisionDecision { REPLACE, KEEP_BOTH, CANCEL }

/**
 * Offline-first user transfer queue. Rows are the durable state; WorkManager only executes them.
 */
class TransferRepository(
    private val context: Context,
    private val db: FilexDatabase,
    private val settingsStore: SettingsStore,
    private val scheduler: TransferScheduler,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dao = db.transferDao()
    private val appContext = context.applicationContext

    /** Active transfers first in FIFO order, then at most 50 recently finished rows. */
    fun observeQueue(): Flow<List<TransferRow>> = dao.observeQueue().map { rows ->
        val active = rows.filter { it.state == TransferState.QUEUED || it.state == TransferState.RUNNING }
            .sortedWith(compareBy(TransferRow::createdAt, TransferRow::id))
        val finished = rows.filter { it.state == TransferState.DONE || it.state == TransferState.FAILED || it.state == TransferState.CANCELLED }
            .sortedWith(compareByDescending(TransferRow::updatedAt).thenByDescending(TransferRow::id))
            .take(FINISHED_HISTORY_LIMIT)
        active + finished
    }

    /**
     * Enqueues a download. [destinationUri] is required for [TransferPurpose.SAVE_AS];
     * OPEN, OPEN_EXTERNAL, SHARE and USER downloads are stored in the managed view cache.
     */
    suspend fun enqueueDownload(
        accountId: AccountId,
        entry: RemoteEntry,
        purpose: TransferPurpose,
        destinationUri: String? = null,
    ): Long = withContext(Dispatchers.IO) {
        require(entry.type == io.github.mgarmash.filex.model.EntryType.FILE) { "only files can be downloaded" }
        val localUri = when (purpose) {
            TransferPurpose.SAVE_AS -> {
                require(!destinationUri.isNullOrBlank()) { "SAVE_AS needs the SAF destination URI" }
                destinationUri
            }
            TransferPurpose.OPEN,
            TransferPurpose.OPEN_EXTERNAL,
            TransferPurpose.SHARE,
            TransferPurpose.USER,
            -> viewCacheFile(accountId, entry.path, entry.path.name).absolutePath
        }
        val now = clock()
        val id = dao.insert(
            TransferRow(
                accountId = accountId,
                direction = TransferDirection.DOWN,
                remotePath = entry.path.toString(),
                localUri = localUri,
                displayName = entry.path.name,
                size = entry.size,
                bytesDone = 0,
                state = TransferState.QUEUED,
                error = null,
                createdAt = now,
                updatedAt = now,
                workId = null,
                purpose = purpose,
                mime = entry.mimeType,
                remoteSig = remoteSignature(entry.size, entry.lastModified),
            ),
        )
        schedule(accountId, id)
        id
    }

    /**
     * Enqueues a content URI upload. [decision] is the answer to the collision prompt gathered
     * by the caller; [replacedSignature] is the listed server signature for REPLACE.
     */
    suspend fun enqueueUpload(
        accountId: AccountId,
        dir: RemotePath,
        uri: Uri,
        displayName: String,
        decision: UploadCollisionDecision = UploadCollisionDecision.CANCEL,
        replacedSignature: String? = null,
    ): Long? = withContext(Dispatchers.IO) {
        require(!dir.isRoot || dir.storage.isNotBlank()) { "upload dir must be a storage path" }
        require(displayName.isNotBlank()) { "display name must not be blank" }
        require(!displayName.contains('/')) { "display name must be one path segment" }
        require(displayName != "." && displayName != "..") { "display name must be one path segment" }
        if (decision == UploadCollisionDecision.CANCEL) return@withContext null

        val metadata = queryContentMetadata(uri)
        val size = metadata?.first ?: 0L
        val mime = metadata?.second ?: appContext.contentResolver.getType(uri)
        val now = clock()
        val id = dao.insert(
            TransferRow(
                accountId = accountId,
                direction = TransferDirection.UP,
                remotePath = dir.child(displayName).toString(),
                localUri = uri.toString(),
                displayName = displayName,
                size = size,
                bytesDone = 0,
                state = TransferState.QUEUED,
                error = null,
                createdAt = now,
                updatedAt = now,
                workId = null,
                purpose = TransferPurpose.USER,
                mime = mime,
                expect = when (decision) {
                    UploadCollisionDecision.REPLACE -> replacedSignature
                    UploadCollisionDecision.KEEP_BOTH -> "none"
                    UploadCollisionDecision.CANCEL -> null
                },
            ),
        )
        schedule(accountId, id)
        id
    }

    suspend fun cancel(accountId: AccountId, id: Long) {
        val now = clock()
        if (dao.markCancelled(accountId, id, now) > 0) {
            scheduler.cancelTransfer(accountId, id)
        }
    }

    suspend fun retry(accountId: AccountId, id: Long) {
        val now = clock()
        if (dao.requeueFinished(accountId, id, now) > 0) {
            schedule(accountId, id)
        }
    }

    suspend fun clearFinished(accountId: AccountId) {
        dao.clearFinished(accountId)
    }

    /** Leaves a worker-owned RUNNING row queued when Android stops the worker for retry. */
    suspend fun requeueRunning(accountId: AccountId, id: Long) {
        dao.requeueRunning(accountId, id, clock())
    }

    suspend fun get(accountId: AccountId, id: Long): TransferRow? = dao.get(accountId, id)

    private suspend fun schedule(accountId: AccountId, id: Long) {
        val workId = scheduler.enqueueTransfer(accountId, id, settingsStore.wifiOnly.first())
        dao.attachWork(accountId, id, workId, clock())
    }

    private fun queryContentMetadata(uri: Uri): Pair<Long, String?>? {
        val projection = arrayOf(OpenableColumns.SIZE, OpenableColumns.DISPLAY_NAME)
        return runCatching {
            appContext.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else 0L
                size to appContext.contentResolver.getType(uri)
            }
        }.getOrNull()
    }

    companion object {
        const val FINISHED_HISTORY_LIMIT = 50
        private const val MAX_REMOTE_NAME_BYTES = 255

        fun remoteSignature(size: Long, lastModified: Long): String = "$size:$lastModified"

        fun viewCacheFile(cacheDir: File, accountId: AccountId, path: RemotePath, name: String): File {
            val digest = MessageDigest.getInstance("SHA-1")
                .digest(path.toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return File(File(File(cacheDir, "open"), accountId.value).resolve(digest), name)
        }

        fun numberedCopyName(name: String, index: Int): String {
            require(index >= 2) { "numbered copies start at 2" }
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val extension = if (dot > 0) name.substring(dot) else ""
            val tail = " ($index)$extension"
            var fittedStem = stem
            while ((fittedStem + tail).toByteArray(Charsets.UTF_8).size > MAX_REMOTE_NAME_BYTES && fittedStem.isNotEmpty()) {
                fittedStem = fittedStem.substring(0, fittedStem.offsetByCodePoints(fittedStem.length, -1))
            }
            return fittedStem + tail
        }
    }

    private fun viewCacheFile(accountId: AccountId, path: RemotePath, name: String): File =
        viewCacheFile(appContext.cacheDir, accountId, path, name)
}
