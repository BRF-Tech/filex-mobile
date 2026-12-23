package sh.brf.filex.backup

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import sh.brf.filex.transfer.Names

/** One photo or video the camera took. [stamp] changes when its bytes do. */
data class Shot(val media: String, val uri: Uri, val name: String, val size: Long, val modified: Long) {
    val stamp: String get() = "$size:$modified"
}

/** The phone's camera folder (DCIM) through MediaStore: what the backup may read, and what is in it. */
class CameraRoll(private val context: Context) {
    enum class Access { ALL, SOME, NONE }

    private fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** SOME: Android 14's "select photos": only the chosen ones can be backed up. */
    @SuppressLint("InlinedApi")
    fun access(): Access = when {
        Build.VERSION.SDK_INT < 33 ->
            if (granted(Manifest.permission.READ_EXTERNAL_STORAGE)) Access.ALL else Access.NONE
        granted(Manifest.permission.READ_MEDIA_IMAGES) -> Access.ALL
        Build.VERSION.SDK_INT >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> Access.SOME
        else -> Access.NONE
    }

    /** Oldest first. */
    fun shots(videos: Boolean): List<Shot> {
        if (access() == Access.NONE) return emptyList()
        val found = read(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "img", "IMG")
        return if (videos) (found + read(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "vid", "VID")).sortedBy { it.modified } else found
    }

    @Suppress("DEPRECATION")
    private fun read(collection: Uri, kind: String, prefix: String): List<Shot> {
        val where = if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
        val like = if (Build.VERSION.SDK_INT >= 29) "DCIM/%" else "%/DCIM/%"
        val columns = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED,
        )
        val out = ArrayList<Shot>()
        val cursor = try {
            context.contentResolver.query(collection, columns, "$where LIKE ?", arrayOf(like), "${MediaStore.MediaColumns.DATE_MODIFIED} ASC")
        } catch (refused: SecurityException) {
            // Videos were not granted: the photos still are.
            null
        }
        cursor?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val size = c.getLong(2)
                // A file MediaStore has not measured yet comes with the next pass.
                if (size <= 0) continue
                out.add(
                    Shot(
                        media = "$kind:$id",
                        uri = ContentUris.withAppendedId(collection, id),
                        name = Names.clean(c.getString(1), "${prefix}_$id"),
                        size = size,
                        modified = c.getLong(3) * 1000,
                    ),
                )
            }
        }
        return out
    }

    /** The file as the camera wrote it: without this Android blanks the place in a photo's EXIF. */
    fun original(uri: Uri): Uri =
        if (Build.VERSION.SDK_INT >= 29 && granted(Manifest.permission.ACCESS_MEDIA_LOCATION)) MediaStore.setRequireOriginal(uri) else uri
}
