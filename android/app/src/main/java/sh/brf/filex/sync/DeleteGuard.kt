package sh.brf.filex.sync

import io.github.mgarmash.filex.data.db.BaselineRow
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Many deletions at once wait for the person before they reach the server.
 *
 * A kept folder is writable from the Files app, so another app can empty it
 * as easily as the person can. The sync engine already refuses to act when
 * the whole local copy is gone (LOCAL_MISSING), and the server keeps what is
 * deleted in its trash; this holds the case in between: most of the folder,
 * or a great many files, gone from this phone in one go. Nothing is deleted
 * on the server until the person says so in the app (or brings the files
 * back from the server).
 */
object DeleteGuard {
    /** This many missing files are always held. */
    const val ALWAYS_HELD = 25

    /** From this many, they are held when they are half the folder or more. */
    const val HELD_FROM = 5

    /** The rows of the last agreed state whose copy on this phone is gone. */
    fun missing(rows: List<BaselineRow>, root: File): List<BaselineRow> =
        rows.filter { row -> !Files.exists(File(root, row.rel).toPath(), LinkOption.NOFOLLOW_LINKS) }

    fun holds(missingFiles: Int, trackedFiles: Int): Boolean =
        missingFiles >= ALWAYS_HELD || (missingFiles >= HELD_FROM && missingFiles * 2 >= trackedFiles)

    /** How many files (not folders) a pass would delete on the server; 0 when they would not be held. */
    fun heldCount(rows: List<BaselineRow>, root: File): Int {
        val files = rows.filter { !it.isDir }
        if (files.size < HELD_FROM) return 0
        val gone = missing(files, root).size
        return if (holds(gone, files.size)) gone else 0
    }
}
