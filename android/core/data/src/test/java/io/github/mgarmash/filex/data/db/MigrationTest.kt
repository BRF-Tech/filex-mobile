package io.github.mgarmash.filex.data.db

import android.content.ContentValues
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import java.io.File
import java.lang.reflect.Proxy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MigrationTest {
    @Test
    fun migration1To2AddsTransferResumeMetadata() {
        val sqlite = SQLiteDatabase.create(null)
        sqlite.execSQL(
            """
            CREATE TABLE transfers (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                direction TEXT NOT NULL,
                remote_path TEXT NOT NULL,
                local_uri TEXT NOT NULL,
                display_name TEXT NOT NULL,
                size INTEGER NOT NULL,
                bytes_done INTEGER NOT NULL,
                state TEXT NOT NULL,
                error TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                work_id TEXT,
                purpose TEXT NOT NULL
            )
            """.trimIndent(),
        )
        val support = sqlite.asSupportDatabase()

        FilexMigrations.MIGRATION_1_2.migrate(support)

        val columns = mutableSetOf<String>()
        support.query("PRAGMA table_info(transfers)").use { cursor ->
            while (cursor.moveToNext()) columns += cursor.getString(1)
        }
        assertTrue("mime" in columns)
        assertTrue("remote_sig" in columns)
        assertTrue("expect" in columns)
        sqlite.close()
    }

    @Test
    fun migration2To3RebuildsRealV2DataUnderLegacyAccountAndPreservesKeys() {
        val sqlite = SQLiteDatabase.create(null)
        sqlite.createSchemaFromExportedJson(2)
        populateV2(sqlite)

        FilexMigrations.MIGRATION_2_3.migrate(sqlite.asSupportDatabase())

        val legacy = LEGACY_ACCOUNT_ID.value
        assertEquals(1, sqlite.count("SELECT COUNT(*) FROM accounts WHERE id = '$legacy'"))
        assertEquals(0, sqlite.count("SELECT COUNT(*) FROM push_registrations"))

        assertEquals(
            1,
            sqlite.count(
                "SELECT COUNT(*) FROM remote_entries WHERE account_id = '$legacy' " +
                    "AND path = 'Files://docs/a.txt' AND parent = 'Files://docs' AND name = 'a.txt' " +
                    "AND type = 'FILE' AND size = 123 AND last_modified = 1001 AND node_id = 111 " +
                    "AND mime = 'text/plain' AND fetched_at = 5001",
            ),
        )
        assertEquals(
            1,
            sqlite.count(
                "SELECT COUNT(*) FROM folder_fetches WHERE account_id = '$legacy' " +
                    "AND parent = 'Files://docs' AND fetched_at = 5000 AND read_only = 1",
            ),
        )

        assertEquals(
            1,
            sqlite.count(
                "SELECT COUNT(*) FROM pins WHERE account_id = '$legacy' AND id = 11 " +
                    "AND remote_path = 'Files://docs' AND kind = 'DIR' AND created_at = 100 " +
                    "AND status = 'IDLE' AND last_success_at = 200 AND last_run_json = '{\"planned\":2}' " +
                    "AND cursor = 'cursor-parent' AND last_full_walk_at = 300 AND holding = 1 " +
                    "AND held_count = 2 AND local_bytes = 4096 AND has_baseline = 1",
            ),
        )
        assertEquals(
            1,
            sqlite.count(
                "SELECT COUNT(*) FROM pins WHERE account_id = '$legacy' AND id = 12 " +
                    "AND remote_path = 'Files://docs/child' AND cursor = 'cursor-child'",
            ),
        )
        assertEquals(
            1,
            sqlite.count(
                "SELECT COUNT(*) FROM baseline WHERE account_id = '$legacy' AND pin_id = 11 " +
                    "AND rel = 'child/file.txt' AND local_sig = '10:1000' AND remote_sig = '10:1000' AND is_dir = 0",
            ),
        )
        assertEquals(
            1,
            sqlite.count(
                "SELECT COUNT(*) FROM baseline WHERE account_id = '$legacy' AND pin_id = 12 " +
                    "AND rel = 'file.txt' AND is_dir = 0",
            ),
        )
        assertEquals(
            1,
            sqlite.count(
                "SELECT COUNT(*) FROM sync_issues WHERE account_id = '$legacy' AND id = 31 AND pin_id = 11 " +
                    "AND rel = 'conflict.txt' AND kind = 'CONFLICT_COPY' AND detail = 'copy created' AND created_at = 400",
            ),
        )
        assertEquals(
            1,
            sqlite.count(
                "SELECT COUNT(*) FROM sync_issues WHERE account_id = '$legacy' AND id = 32 AND pin_id = 12",
            ),
        )

        for ((id, state) in listOf(21 to "QUEUED", 22 to "RUNNING", 23 to "DONE", 24 to "FAILED", 25 to "CANCELLED")) {
            assertEquals(
                "transfer $id/$state",
                1,
                sqlite.count(
                    "SELECT COUNT(*) FROM transfers WHERE account_id = '$legacy' AND id = $id " +
                        "AND state = '$state' AND created_at = ${1000 + id} AND updated_at = ${2000 + id} " +
                        "AND work_id = 'work-$id' AND purpose = 'OPEN' AND mime = 'text/plain' " +
                        "AND remote_sig = '10:20' AND expect = 'if-none'",
                ),
            )
        }
        assertEquals(
            1,
            sqlite.count(
                "SELECT COUNT(*) FROM upload_bookmarks WHERE account_id = '$legacy' AND key = 'digest-v1' " +
                    "AND upload_id = 'upload-1' AND remote = 'Files://docs/upload.bin' " +
                    "AND local_path = '/tmp/upload.bin' AND size = 1000 AND mtime = 6000 " +
                    "AND chunk_size = 64 AND offset = 128 AND hash = 'sha256:abc' AND created_at = 7000",
            ),
        )
        assertEquals(
            1,
            sqlite.count(
                "SELECT COUNT(*) FROM shares_cache WHERE account_id = '$legacy' AND id = 51 " +
                    "AND token = 'share-token' AND url = 'https://server/s/share-token' " +
                    "AND remote_path = 'Files://docs/a.txt' AND has_pin = 1 AND expires_at = 8000 " +
                    "AND max_downloads = 5 AND download_count = 2 AND state = 'ACTIVE' AND created_at = 9000",
            ),
        )
        assertEquals(
            1,
            sqlite.count(
                "SELECT COUNT(*) FROM notif_state WHERE account_id = '$legacy' " +
                    "AND last_seen_id = 77 AND last_poll_at = 8800",
            ),
        )
        assertEquals(1, sqlite.count("SELECT COUNT(*) FROM shown_notifications WHERE account_id = '$legacy' AND id = 77 AND shown_at = 8700"))
        assertEquals(1, sqlite.count("SELECT COUNT(*) FROM shown_notifications WHERE account_id = '$legacy' AND id = 78 AND shown_at = 8701"))
        assertEquals(1, sqlite.count("SELECT COUNT(*) FROM log_events WHERE id = 61 AND message = 'kept global'"))
        assertEquals(0, sqlite.count("SELECT COUNT(*) FROM sqlite_master WHERE name LIKE 'legacy_backup_%'"))
        sqlite.close()
    }

    @Test
    fun migration2To3CompositeKeysAllowSamePathsAndServerIdsOnlyAcrossAccounts() {
        val sqlite = SQLiteDatabase.create(null)
        sqlite.createSchemaFromExportedJson(2)
        populateV2(sqlite)
        FilexMigrations.MIGRATION_2_3.migrate(sqlite.asSupportDatabase())

        val other = "00000000-0000-4000-8000-000000000002"
        sqlite.insertAccount(other, "https://other.example", 8)
        sqlite.insertPin(other, 91, "Files://docs")
        sqlite.insertRemoteEntry(other, "Files://docs/a.txt")
        sqlite.insertShare(other, 51)
        sqlite.insertBookmark(other, "digest-v1")
        sqlite.insertShownNotification(other, 77)

        assertEquals(2, sqlite.count("SELECT COUNT(*) FROM pins WHERE remote_path = 'Files://docs'"))
        assertEquals(2, sqlite.count("SELECT COUNT(*) FROM remote_entries WHERE path = 'Files://docs/a.txt'"))
        assertEquals(2, sqlite.count("SELECT COUNT(*) FROM shares_cache WHERE id = 51"))
        assertEquals(2, sqlite.count("SELECT COUNT(*) FROM upload_bookmarks WHERE key = 'digest-v1'"))
        assertEquals(2, sqlite.count("SELECT COUNT(*) FROM shown_notifications WHERE id = 77"))

        assertConstraint { sqlite.insertPin(LEGACY_ACCOUNT_ID.value, 92, "Files://docs") }
        assertConstraint { sqlite.insertRemoteEntry(LEGACY_ACCOUNT_ID.value, "Files://docs/a.txt") }
        assertConstraint { sqlite.insertShare(LEGACY_ACCOUNT_ID.value, 51) }
        assertConstraint { sqlite.insertBookmark(LEGACY_ACCOUNT_ID.value, "digest-v1") }
        assertConstraint { sqlite.insertShownNotification(LEGACY_ACCOUNT_ID.value, 77) }
        sqlite.close()
    }

    @Test
    fun migration3To4IsIdempotentAndPreservesOfflinePinStateAndMirror() {
        val sqlite = SQLiteDatabase.create(null)
        sqlite.createSchemaFromExportedJson(3)
        val legacy = LEGACY_ACCOUNT_ID.value
        sqlite.insertAccount(legacy, "https://server.example", 1)
        sqlite.insertPin(legacy, 11, "Files://docs")
        sqlite.execSQL(
            "UPDATE pins SET status = 'QUEUED', last_success_at = 123, last_run_json = 'run-json', " +
                "cursor = 'cursor-1', last_full_walk_at = 456, holding = 1, held_count = 2, " +
                "local_bytes = 4096, has_baseline = 1 WHERE account_id = '" + legacy + "' AND id = 11",
        )
        sqlite.put(
            "baseline",
            "account_id" to legacy, "pin_id" to 11L, "rel" to "file.txt",
            "local_sig" to "10:1000", "remote_sig" to "10:1000", "is_dir" to 0,
        )
        val mirrorRoot = java.nio.file.Files.createTempDirectory("favorite-migration").toFile()
        val mirrorFile = File(mirrorRoot, "pins/$legacy/Files/docs/file.txt").apply {
            parentFile?.mkdirs()
            writeText("preserved mirror bytes")
        }

        try {
            FilexMigrations.MIGRATION_3_4.migrate(sqlite.asSupportDatabase())
            FilexMigrations.MIGRATION_3_4.migrate(sqlite.asSupportDatabase())

            assertEquals("preserved mirror bytes", mirrorFile.readText())
            assertEquals(
                1,
                sqlite.count(
                    "SELECT COUNT(*) FROM pins WHERE account_id = '$legacy' AND id = 11 " +
                        "AND remote_path = 'Files://docs' AND offline_enabled = 1 " +
                        "AND status = 'QUEUED' AND last_success_at = 123 AND last_run_json = 'run-json' " +
                        "AND cursor = 'cursor-1' AND last_full_walk_at = 456 AND holding = 1 " +
                        "AND held_count = 2 AND local_bytes = 4096 AND has_baseline = 1",
                ),
            )
            assertEquals(
                1,
                sqlite.count(
                    "SELECT COUNT(*) FROM baseline WHERE account_id = '$legacy' AND pin_id = 11 " +
                        "AND rel = 'file.txt' AND local_sig = '10:1000' AND remote_sig = '10:1000'",
                ),
            )
        } finally {
            sqlite.close()
            mirrorRoot.deleteRecursively()
        }
    }

    private fun populateV2(sqlite: SQLiteDatabase) {
        sqlite.put(
            "remote_entries",
            "path" to "Files://docs", "parent" to "Files://", "name" to "docs", "type" to "DIR",
            "size" to 0L, "last_modified" to 1000L, "node_id" to 110L, "mime" to null, "thumb_url" to null, "fetched_at" to 5000L,
        )
        sqlite.put(
            "remote_entries",
            "path" to "Files://docs/a.txt", "parent" to "Files://docs", "name" to "a.txt", "type" to "FILE",
            "size" to 123L, "last_modified" to 1001L, "node_id" to 111L, "mime" to "text/plain", "thumb_url" to null, "fetched_at" to 5001L,
        )
        sqlite.put("folder_fetches", "parent" to "Files://docs", "fetched_at" to 5000L, "read_only" to 1)
        insertV2Pin(sqlite, 11, "Files://docs", "cursor-parent")
        insertV2Pin(sqlite, 12, "Files://docs/child", "cursor-child")
        sqlite.put("baseline", "pin_id" to 11L, "rel" to "child/file.txt", "local_sig" to "10:1000", "remote_sig" to "10:1000", "is_dir" to 0)
        sqlite.put("baseline", "pin_id" to 12L, "rel" to "file.txt", "local_sig" to "11:1000", "remote_sig" to "11:1000", "is_dir" to 0)
        sqlite.put("sync_issues", "id" to 31L, "pin_id" to 11L, "rel" to "conflict.txt", "kind" to "CONFLICT_COPY", "detail" to "copy created", "created_at" to 400L)
        sqlite.put("sync_issues", "id" to 32L, "pin_id" to 12L, "rel" to "failed.txt", "kind" to "FAILED", "detail" to "write failed", "created_at" to 401L)
        listOf(21 to "QUEUED", 22 to "RUNNING", 23 to "DONE", 24 to "FAILED", 25 to "CANCELLED").forEach { (id, state) ->
            sqlite.put(
                "transfers",
                "id" to id.toLong(), "direction" to "DOWN", "remote_path" to "Files://docs/$id.bin",
                "local_uri" to "/cache/$id.bin", "display_name" to "$id.bin", "size" to 100L,
                "bytes_done" to 10L, "state" to state, "error" to if (state == "FAILED") "error" else null,
                "created_at" to (1000L + id), "updated_at" to (2000L + id), "work_id" to "work-$id",
                "purpose" to "OPEN", "mime" to "text/plain", "remote_sig" to "10:20", "expect" to "if-none",
            )
        }
        sqlite.put(
            "upload_bookmarks",
            "key" to "digest-v1", "upload_id" to "upload-1", "remote" to "Files://docs/upload.bin",
            "local_path" to "/tmp/upload.bin", "size" to 1000L, "mtime" to 6000L,
            "chunk_size" to 64L, "offset" to 128L, "hash" to "sha256:abc", "created_at" to 7000L,
        )
        sqlite.put(
            "shares_cache",
            "id" to 51L, "token" to "share-token", "url" to "https://server/s/share-token",
            "remote_path" to "Files://docs/a.txt", "has_pin" to 1, "expires_at" to 8000L,
            "max_downloads" to 5L, "download_count" to 2L, "state" to "ACTIVE", "created_at" to 9000L,
        )
        sqlite.put("notif_state", "id" to 1L, "last_seen_id" to 77L, "last_poll_at" to 8800L)
        sqlite.put("shown_notifications", "id" to 77L, "shown_at" to 8700L)
        sqlite.put("shown_notifications", "id" to 78L, "shown_at" to 8701L)
        sqlite.put("log_events", "id" to 61L, "at" to 8600L, "level" to "INFO", "tag" to "test", "message" to "kept global")
    }

    private fun insertV2Pin(sqlite: SQLiteDatabase, id: Long, path: String, cursor: String) {
        sqlite.put(
            "pins",
            "id" to id, "remote_path" to path, "kind" to "DIR", "created_at" to 100L,
            "status" to "IDLE", "status_detail" to null, "last_success_at" to 200L,
            "last_run_json" to "{\"planned\":2}", "cursor" to cursor, "last_full_walk_at" to 300L,
            "holding" to 1, "held_count" to 2, "local_bytes" to 4096L, "has_baseline" to 1,
        )
    }

    private fun SQLiteDatabase.createSchemaFromExportedJson(version: Int) {
        val schemaFile = sequenceOf(
            File("schemas/io.github.mgarmash.filex.data.db.FilexDatabase/$version.json"),
            File("core/data/schemas/io.github.mgarmash.filex.data.db.FilexDatabase/$version.json"),
        ).first { it.isFile }
        val database = Json.parseToJsonElement(schemaFile.readText()).jsonObject.getValue("database").jsonObject
        for (entityJson in database.getValue("entities").jsonArray) {
            val entity = entityJson.jsonObject
            val table = entity.getValue("tableName").jsonPrimitive.content
            execSQL(entity.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
            entity["indices"]?.jsonArray?.forEach { index ->
                execSQL(index.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
            }
        }
    }

    private fun SQLiteDatabase.insertAccount(accountId: String, serverUrl: String, userId: Long) = put(
        "accounts",
        "id" to accountId, "server_url" to serverUrl, "user_id" to userId, "email" to "u$accountId@example.com",
        "username" to "user", "locale" to null, "display_name" to null, "server_info_json" to null,
        "server_info_fetched_at" to null, "created_at" to 1L, "last_used_at" to 1L,
    )

    private fun SQLiteDatabase.insertPin(accountId: String, id: Long, path: String) = put(
        "pins",
        "id" to id, "account_id" to accountId, "remote_path" to path, "kind" to "DIR",
        "created_at" to 1L, "status" to "IDLE", "status_detail" to null, "last_success_at" to null,
        "last_run_json" to null, "cursor" to null, "last_full_walk_at" to null, "holding" to 0,
        "held_count" to 0, "local_bytes" to 0L, "has_baseline" to 0,
    )

    private fun SQLiteDatabase.insertRemoteEntry(accountId: String, path: String) = put(
        "remote_entries",
        "account_id" to accountId, "path" to path, "parent" to "Files://docs", "name" to "a.txt",
        "type" to "FILE", "size" to 1L, "last_modified" to 1L, "node_id" to 1L,
        "mime" to null, "thumb_url" to null, "fetched_at" to 1L,
    )

    private fun SQLiteDatabase.insertShare(accountId: String, id: Long) = put(
        "shares_cache",
        "account_id" to accountId, "id" to id, "token" to "t$id", "url" to "https://s/$id",
        "remote_path" to "Files://docs/a.txt", "has_pin" to 0, "expires_at" to null,
        "max_downloads" to null, "download_count" to 0L, "state" to "ACTIVE", "created_at" to 1L,
    )

    private fun SQLiteDatabase.insertBookmark(accountId: String, key: String) = put(
        "upload_bookmarks",
        "account_id" to accountId, "key" to key, "upload_id" to "u", "remote" to "Files://docs/a.txt",
        "local_path" to "/tmp/a", "size" to 1L, "mtime" to 1L, "chunk_size" to 1L,
        "offset" to 0L, "hash" to "h", "created_at" to 1L,
    )

    private fun SQLiteDatabase.insertShownNotification(accountId: String, id: Long) =
        put("shown_notifications", "account_id" to accountId, "id" to id, "shown_at" to 1L)

    private fun assertConstraint(block: () -> Unit) {
        try {
            block()
            fail("expected SQLiteConstraintException")
        } catch (_: SQLiteConstraintException) {
        }
    }

    private fun SQLiteDatabase.put(table: String, vararg values: Pair<String, Any?>) {
        val content = ContentValues()
        for ((key, value) in values) {
            when (value) {
                null -> content.putNull(key)
                is String -> content.put(key, value)
                is Long -> content.put(key, value)
                is Int -> content.put(key, value)
                is Boolean -> content.put(key, value)
                else -> error("unsupported value $value")
            }
        }
        insertOrThrow(table, null, content)
    }

    private fun SQLiteDatabase.count(sql: String): Int = rawQuery(sql, null).use { cursor ->
        cursor.moveToFirst()
        cursor.getInt(0)
    }

    /** Small dynamic adapter: migrations only need execSQL, while assertions only need query/close. */
    private fun SQLiteDatabase.asSupportDatabase(): SupportSQLiteDatabase = Proxy.newProxyInstance(
        SupportSQLiteDatabase::class.java.classLoader,
        arrayOf(SupportSQLiteDatabase::class.java),
    ) { _, method, args ->
        when (method.name) {
            "execSQL" -> {
                if (args == null || args.size == 1) {
                    execSQL(args!![0] as String)
                } else {
                    execSQL(args[0] as String, args[1] as Array<out Any?>)
                }
                null
            }
            "query" -> rawQuery(args!![0] as String, null)
            "close" -> {
                close()
                null
            }
            "isOpen" -> isOpen
            "getVersion" -> version
            "setVersion" -> {
                version = args!![0] as Int
                null
            }
            "toString" -> "MigrationTestSupportDatabase"
            else -> throw UnsupportedOperationException("${method.name} is not needed by this migration test")
        }
    } as SupportSQLiteDatabase
}
