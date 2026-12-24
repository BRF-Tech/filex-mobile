// Ported from BRF-Tech/filex v0.62.1 backend/internal/cliclient/staged.go (MIT)
// Ported from BRF-Tech/filex v0.62.1 backend/internal/cliclient/api.go (MIT)
package io.github.mgarmash.filex.api.upload

import io.github.mgarmash.filex.api.FilexApi
import io.github.mgarmash.filex.api.FilexApiException
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.model.RemotePath
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** High-level upload entry point: multipart below the staged threshold, resumable staged upload above it. */
class Uploader(
    private val api: FilexApi,
    baseUrl: String,
    private val stagedThreshold: Long = DEFAULT_STAGED_THRESHOLD,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
) {
    private val baseUrl = FilexClient.normalizeBaseUrl(baseUrl)

    /** Whether a file of [size] bytes goes in stages: the server lists it at once, and stores it afterwards. */
    fun inStages(size: Long): Boolean = size >= stagedThreshold

    /** Uploads a local [File], pinning its bookmark key to the absolute file path. */
    suspend fun upload(
        dir: RemotePath,
        name: String,
        file: File,
        expect: String?,
        bookmarks: UploadBookmarkStore,
        progress: (Long) -> Unit = {},
    ): UploadResult = upload(
        dir = dir,
        name = name,
        source = FileUploadSource(file),
        localId = file.absolutePath,
        mtime = file.lastModified(),
        expect = expect,
        bookmarks = bookmarks,
        progress = progress,
    )

    /**
     * Uploads [source] as [dir]/[name]. [localId] is the stable local identity used in the
     * bookmark key (a file path or a content URI string); [mtime] is the caller's modification
     * timestamp in milliseconds and only has to be stable for an unchanged source.
     */
    suspend fun upload(
        dir: RemotePath,
        name: String,
        source: UploadSource,
        localId: String,
        mtime: Long,
        expect: String?,
        bookmarks: UploadBookmarkStore,
        progress: (Long) -> Unit = {},
    ): UploadResult {
        require(name.isNotBlank()) { "upload name must not be blank" }
        require(!name.contains('/')) { "upload name must be one path segment" }
        val size = source.size
        require(size >= 0) { "upload source size must not be negative" }
        if (!inStages(size)) {
            return api.uploadMultipart(dir, name, source, expect, progress)
        }

        val sha256Hex = sha256Hex(source)
        val declaredHash = "sha256:$sha256Hex"
        val remote = dir.child(name).toString()
        val key = uploadKey(remote, localId)
        var bookmark = resumeOrBegin(dir, name, localId, mtime, size, declaredHash, remote, key, bookmarks)
            ?: return api.uploadMultipart(dir, name, source, expect, progress)

        var offset = bookmark.offset
        if (offset < 0 || offset > size) {
            bookmarks.delete(key)
            throw IOException("upload ${bookmark.id}: the server offset $offset is outside the file size $size")
        }
        val reported = AtomicLong(0)
        fun report(value: Long) {
            while (true) {
                val current = reported.get()
                if (value <= current) return
                if (reported.compareAndSet(current, value)) {
                    progress(value)
                    return
                }
            }
        }
        report(offset)

        while (offset < size) {
            val length = minOf(bookmark.chunkSize, size - offset)
            val next = putChunkWithRetry(bookmark.id, source, offset, length, size, ::report)
            if (next <= offset) {
                throw IOException("upload ${bookmark.id} stalled at offset $offset")
            }
            offset = next
            bookmark = bookmark.copy(offset = offset)
            bookmarks.save(bookmark)
            report(offset)
        }

        val commit = api.stagedCommit(bookmark.id, expect)
        if (commit.opId > 0) {
            waitForTransfer(bookmark.id, commit.opId)
        }
        bookmarks.delete(key)
        val committedPath = runCatching { RemotePath.parse(commit.path) }.getOrNull()
        return UploadResult(
            path = committedPath ?: dir.child(name),
            entry = null,
            nodeId = commit.nodeId,
        )
    }

    /** Returns the session to continue, or null when staged upload is unsupported and multipart must be used. */
    private suspend fun resumeOrBegin(
        dir: RemotePath,
        name: String,
        localId: String,
        mtime: Long,
        size: Long,
        declaredHash: String,
        remote: String,
        key: String,
        bookmarks: UploadBookmarkStore,
    ): UploadBookmark? {
        val existing = bookmarks.find(key)
        if (existing != null) {
            if (existing.size == size && existing.mtime == mtime) {
                val status = try {
                    api.stagedStatus(existing.id)
                } catch (error: IOException) {
                    null
                }
                if (status != null && status.totalSize == size && (status.state.isEmpty() || status.state == "staging")) {
                    val chunkSize = if (status.chunkSize > 0) status.chunkSize else existing.chunkSize
                    if (chunkSize > 0) {
                        return existing.copy(
                            chunkSize = chunkSize,
                            offset = status.offset,
                            hash = declaredHash,
                        ).also { bookmarks.save(it) }
                    }
                }
                bookmarks.delete(key)
            } else {
                bookmarks.delete(key)
            }
        }

        val begun = try {
            api.stagedBegin(dir, name, size, declaredHash.removePrefix("sha256:"))
        } catch (error: FilexApiException) {
            if (error.status == 404 || error.status == 501) return null
            throw error
        }
        if (begun.id.isEmpty() || begun.chunkSize <= 0) {
            throw IOException("staged upload begin answer carried no usable upload id or chunk size")
        }
        val bookmark = UploadBookmark(
            key = key,
            id = begun.id,
            remote = remote,
            localPath = localId,
            size = size,
            mtime = mtime,
            chunkSize = begun.chunkSize,
            offset = begun.offset,
            hash = declaredHash,
        )
        bookmarks.save(bookmark)
        return bookmark
    }

    /** Sends one grid chunk; before every retry asks the server which bytes it really has. */
    private suspend fun putChunkWithRetry(
        id: String,
        source: UploadSource,
        offset: Long,
        length: Long,
        total: Long,
        progress: (Long) -> Unit,
    ): Long {
        var chunkOffset = offset
        var chunkLength = length
        val chunkEnd = offset + length
        var lastError: IOException? = null
        for (attempt in 0 until MAX_CHUNK_ATTEMPTS) {
            if (attempt > 0) {
                sleeper(attempt * RETRY_DELAY_MS)
                val status = try {
                    api.stagedStatus(id)
                } catch (error: IOException) {
                    null
                }
                if (status != null) {
                    if (status.offset >= chunkEnd) return status.offset
                    if (status.offset != chunkOffset) {
                        if (status.offset < chunkOffset) {
                            throw IOException("upload $id moved backwards from $chunkOffset to ${status.offset}")
                        }
                        chunkOffset = status.offset
                        chunkLength = chunkEnd - chunkOffset
                        if (chunkLength <= 0) return status.offset
                    }
                }
            }
            try {
                return api.stagedPut(id, source, chunkOffset, chunkLength, total) { written ->
                    progress(chunkOffset + written)
                }.offset
            } catch (error: IOException) {
                if (!currentCoroutineContext().isActive) throw error
                lastError = error
                val apiError = error as? FilexApiException
                if (apiError != null && apiError.status in 400..499 &&
                    apiError.status != 400 && apiError.status != 408 && apiError.status != 409
                ) {
                    throw error
                }
            }
        }
        throw IOException("chunk at offset $offset failed after $MAX_CHUNK_ATTEMPTS attempts", lastError)
    }

    /** Polls the operations tray until the staged bytes are stored or the transfer fails. */
    private suspend fun waitForTransfer(uploadId: String, opId: Long) {
        var delayMs = INITIAL_OP_POLL_MS
        while (true) {
            val op = try {
                api.op(opId)
            } catch (error: IOException) {
                if (!currentCoroutineContext().isActive) throw error
                null
            }
            if (op != null) {
                when (op.status) {
                    "ok" -> return
                    "failed", "partial" -> throw StagedTransferException(uploadId, opId, op.status, op.error)
                }
            }
            sleeper(delayMs)
            if (delayMs < MAX_OP_POLL_MS) delayMs = minOf(delayMs * 2, MAX_OP_POLL_MS)
        }
    }

    private fun uploadKey(remote: String, localId: String): String =
        sha256Bytes(("$baseUrl|$remote|$localId").toByteArray(Charsets.UTF_8)).toHex()

    companion object {
        const val DEFAULT_STAGED_THRESHOLD = 8L * 1024L * 1024L
        private const val MAX_CHUNK_ATTEMPTS = 5
        private const val RETRY_DELAY_MS = 300L
        private const val INITIAL_OP_POLL_MS = 100L
        private const val MAX_OP_POLL_MS = 2_000L
    }
}

private const val HASH_IO_CHUNK_SIZE = 64 * 1024

private fun sha256Hex(source: UploadSource): String {
    val digest = MessageDigest.getInstance("SHA-256")
    source.openAt(0).use { input ->
        val buffer = ByteArray(HASH_IO_CHUNK_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) throw EOFException("upload source made no progress while hashing")
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().toHex()
}

private fun sha256Bytes(bytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(bytes)

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
