package io.github.mgarmash.filex.api.upload

import io.github.mgarmash.filex.model.RemoteEntry
import io.github.mgarmash.filex.model.RemotePath
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * A seekable upload payload. Every [openAt] call returns a new, independent stream;
 * the caller closes it. Implementations must never buffer the whole payload.
 */
interface UploadSource {
    val size: Long
    fun openAt(offset: Long): InputStream
}

/** [UploadSource] backed by a regular local file. */
class FileUploadSource(
    private val file: File,
) : UploadSource {
    init {
        require(file.isFile) { "$file is not a regular file" }
    }

    override val size: Long
        get() = file.length()

    override fun openAt(offset: Long): InputStream {
        require(offset >= 0) { "offset must not be negative" }
        require(offset <= size) { "offset $offset is beyond the file size $size" }
        val input = FileInputStream(file)
        try {
            var remaining = offset
            while (remaining > 0) {
                var skipped = input.skip(remaining)
                if (skipped <= 0L) {
                    if (input.read() < 0) throw EOFException("$file ended before offset $offset")
                    skipped = 1L
                }
                remaining -= skipped
            }
            return input
        } catch (error: Throwable) {
            input.close()
            throw error
        }
    }
}

/** Result of one completed upload. [entry] is present only when the server returned it in a listing. */
data class UploadResult(
    val path: RemotePath,
    val entry: RemoteEntry?,
    val nodeId: Long = entry?.nodeId ?: 0L,
)

data class StagedSession(
    val id: String,
    val chunkSize: Long,
    val offset: Long,
    val totalSize: Long,
    val state: String,
)

/** The server-side resume oracle for one staged upload. */
data class StagedStatus(
    val id: String,
    val offset: Long,
    val received: Long,
    val totalSize: Long,
    val chunkSize: Long,
    val state: String,
    val complete: Boolean,
    val error: String?,
    val opId: Long,
    val nodeId: Long,
)

data class StagedCommit(
    val opId: Long,
    val nodeId: Long,
    val path: String,
    val transferState: String,
)

data class OpStatus(
    val id: Long,
    val kind: String,
    val status: String,
    val total: Long,
    val done: Long,
    val failed: Long,
    val error: String?,
)

/** Durable hint for resuming one staged upload; the server's status remains the only resume oracle. */
data class UploadBookmark(
    val key: String,
    val id: String,
    val remote: String,
    val localPath: String,
    val size: Long,
    val mtime: Long,
    val chunkSize: Long,
    val offset: Long,
    val hash: String,
)

interface UploadBookmarkStore {
    suspend fun find(key: String): UploadBookmark?
    suspend fun save(bookmark: UploadBookmark)
    suspend fun delete(key: String)
}

/** The staged bytes were accepted, but the server-side transfer into storage failed. */
class StagedTransferException(
    val uploadId: String,
    val opId: Long,
    val opStatus: String,
    reason: String?,
) : IOException(
    "upload $uploadId staged but not stored: ${reason ?: "transfer failed"} (commit can be retried without re-uploading)",
)
