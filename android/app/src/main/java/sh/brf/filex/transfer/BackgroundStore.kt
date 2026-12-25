package sh.brf.filex.transfer

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** One upload a person started: [source] is a content:// or file:// address, [slot] its key in SyncKeys. */
data class UploadRow(
    val id: Long,
    val account: String,
    val folder: String,
    val name: String,
    val source: String,
    val size: Long,
    val modified: Long,
    val tries: Int,
    val slot: Long,
)

/**
 * What the background work remembers between processes: the uploads a person
 * started and has not seen finished, and which photos the backup has sent.
 * Names and addresses only, in the app's private storage; no key is in it.
 */
class BackgroundStore private constructor(context: Context) : SQLiteOpenHelper(context, "filex.background", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE uploads (id INTEGER PRIMARY KEY AUTOINCREMENT, account TEXT NOT NULL, folder TEXT NOT NULL, " +
                "name TEXT NOT NULL, source TEXT NOT NULL, size INTEGER NOT NULL, modified INTEGER NOT NULL, " +
                "tries INTEGER NOT NULL DEFAULT 0, slot INTEGER NOT NULL)",
        )
        db.execSQL(
            "CREATE TABLE backup (account TEXT NOT NULL, folder TEXT NOT NULL, media TEXT NOT NULL, stamp TEXT NOT NULL, " +
                "done INTEGER NOT NULL, tries INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (account, folder, media))",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    // --- uploads ----------------------------------------------------------

    fun addUpload(account: String, folder: String, name: String, source: String, size: Long, modified: Long, slot: Long): Long =
        writableDatabase.insertOrThrow(
            "uploads", null,
            ContentValues().apply {
                put("account", account)
                put("folder", folder)
                put("name", name)
                put("source", source)
                put("size", size)
                put("modified", modified)
                put("slot", slot)
            },
        )

    fun uploads(): List<UploadRow> =
        readableDatabase.query("uploads", null, null, null, null, null, "id").use { c -> c.map { row(it) } }

    fun uploadsOf(account: String): List<UploadRow> = uploads().filter { it.account == account }

    fun slotInUse(account: String, slot: Long): Boolean = uploads().any { it.account == account && it.slot == slot }

    fun removeUpload(id: Long) {
        writableDatabase.delete("uploads", "id = ?", arrayOf(id.toString()))
    }

    fun triedUpload(id: Long) {
        writableDatabase.execSQL("UPDATE uploads SET tries = tries + 1 WHERE id = ?", arrayOf<Any>(id))
    }

    // --- the backup's photos ------------------------------------------------

    /** media → stamp, for the ones on the server. */
    fun sent(account: String, folder: String): Map<String, String> = marks(account, folder, done = true)

    /** media → stamp, for the ones that could not be sent [MAX_TRIES] times. */
    fun givenUp(account: String, folder: String): Map<String, String> = marks(account, folder, done = false)

    private fun marks(account: String, folder: String, done: Boolean): Map<String, String> =
        readableDatabase.query(
            "backup", arrayOf("media", "stamp"),
            if (done) "account = ? AND folder = ? AND done = 1" else "account = ? AND folder = ? AND done = 0 AND tries >= $MAX_TRIES",
            arrayOf(account, folder), null, null, null,
        ).use { c -> c.map { it.getString(0) to it.getString(1) }.toMap() }

    fun markSent(account: String, folder: String, media: String, stamp: String) = mark(account, folder, media, stamp, done = true, tries = 0)

    fun markFailed(account: String, folder: String, media: String, stamp: String) {
        val tries = readableDatabase.query(
            "backup", arrayOf("tries"), "account = ? AND folder = ? AND media = ? AND stamp = ?",
            arrayOf(account, folder, media, stamp), null, null, null,
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        mark(account, folder, media, stamp, done = false, tries = tries + 1)
    }

    /** "Back up now" tries again what was given up. */
    fun forgetFailures(account: String) {
        writableDatabase.delete("backup", "account = ? AND done = 0", arrayOf(account))
    }

    private fun mark(account: String, folder: String, media: String, stamp: String, done: Boolean, tries: Int) {
        writableDatabase.insertWithOnConflict(
            "backup", null,
            ContentValues().apply {
                put("account", account)
                put("folder", folder)
                put("media", media)
                put("stamp", stamp)
                put("done", if (done) 1 else 0)
                put("tries", tries)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    /** Sign-out: what the camera backup sent. ⚠ Not the uploads: each has a file to let go of, or stays (UploadCenter.forget). */
    fun forgetBackup(account: String) {
        writableDatabase.delete("backup", "account = ?", arrayOf(account))
    }

    private fun row(c: Cursor) = UploadRow(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        account = c.getString(c.getColumnIndexOrThrow("account")),
        folder = c.getString(c.getColumnIndexOrThrow("folder")),
        name = c.getString(c.getColumnIndexOrThrow("name")),
        source = c.getString(c.getColumnIndexOrThrow("source")),
        size = c.getLong(c.getColumnIndexOrThrow("size")),
        modified = c.getLong(c.getColumnIndexOrThrow("modified")),
        tries = c.getInt(c.getColumnIndexOrThrow("tries")),
        slot = c.getLong(c.getColumnIndexOrThrow("slot")),
    )

    private fun <T> Cursor.map(read: (Cursor) -> T): List<T> {
        val out = ArrayList<T>(count)
        while (moveToNext()) out.add(read(this))
        return out
    }

    companion object {
        const val MAX_TRIES = 5

        @Volatile
        private var instance: BackgroundStore? = null

        fun get(context: Context): BackgroundStore = instance ?: synchronized(this) {
            instance ?: BackgroundStore(context.applicationContext).also { instance = it }
        }
    }
}
