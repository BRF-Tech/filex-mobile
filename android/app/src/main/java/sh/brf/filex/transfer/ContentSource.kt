package sh.brf.filex.transfer

import android.content.ContentResolver
import android.net.Uri
import io.github.mgarmash.filex.api.upload.UploadSource
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest

/** The phone no longer has the file, or no longer lets the app read it. */
class SourceGoneException(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)

/** A file behind a content:// or file:// address, read again from any offset (a resumed upload starts in the middle). */
class ContentSource(private val resolver: ContentResolver, private val uri: Uri, override val size: Long) : UploadSource {

    override fun openAt(offset: Long): InputStream {
        require(offset in 0..size) { "offset $offset is outside the file size $size" }
        val input = open(resolver, uri)
        try {
            var left = offset
            while (left > 0) {
                val skipped = input.skip(left)
                if (skipped > 0) {
                    left -= skipped
                } else {
                    if (input.read() < 0) throw EOFException("$uri ended before offset $offset")
                    left--
                }
            }
            return input
        } catch (error: Throwable) {
            input.close()
            throw error
        }
    }

    fun sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        openAt(0).use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** The size as the file itself says it; null when the provider does not (a stream of unknown length). */
        fun sizeOf(resolver: ContentResolver, uri: Uri): Long? = try {
            resolver.openAssetFileDescriptor(uri, "r")?.use { it.length.takeIf { length -> length >= 0 } }
                ?: throw SourceGoneException("nothing behind $uri")
        } catch (error: FileNotFoundException) {
            throw SourceGoneException("no longer there", error)
        } catch (error: SecurityException) {
            throw SourceGoneException("no longer readable", error)
        }

        private fun open(resolver: ContentResolver, uri: Uri): InputStream = try {
            resolver.openAssetFileDescriptor(uri, "r")?.createInputStream() ?: throw SourceGoneException("nothing behind $uri")
        } catch (error: FileNotFoundException) {
            throw SourceGoneException("no longer there", error)
        } catch (error: SecurityException) {
            throw SourceGoneException("no longer readable", error)
        }
    }
}
