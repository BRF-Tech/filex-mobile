// Ported from BRF-Tech/filex v0.62.1 backend/internal/cliclient/staged.go (MIT)
package io.github.mgarmash.filex.api.upload

import java.io.EOFException
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink

private const val UPLOAD_IO_CHUNK_SIZE = 64 * 1024

/** Replayable exactly-sized section of an [UploadSource], streamed in 64 KiB reads. */
internal class UploadSourceRequestBody(
    private val source: UploadSource,
    private val offset: Long,
    private val length: Long,
    private val progress: (Long) -> Unit,
) : RequestBody() {
    init {
        require(offset >= 0) { "offset must not be negative" }
        require(length >= 0) { "length must not be negative" }
        require(offset + length <= source.size) { "upload section is beyond the source size" }
    }

    override fun contentType() = "application/octet-stream".toMediaType()

    override fun contentLength(): Long = length

    override fun isOneShot(): Boolean = false

    override fun writeTo(sink: BufferedSink) {
        source.openAt(offset).use { input ->
            val buffer = ByteArray(UPLOAD_IO_CHUNK_SIZE)
            var remaining = length
            var written = 0L
            while (remaining > 0) {
                val wanted = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, wanted)
                if (read < 0) {
                    throw EOFException("upload source ended after $written of $length bytes in this section")
                }
                if (read == 0) throw IOException("upload source made no progress")
                sink.write(buffer, 0, read)
                sink.flush()
                remaining -= read
                written += read
                progress(written)
            }
        }
    }
}
