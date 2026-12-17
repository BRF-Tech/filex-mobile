package io.github.mgarmash.filex.data.integration

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.FilexMigrations
import io.github.mgarmash.filex.data.migration.AccountMigrationManager
import io.github.mgarmash.filex.data.migration.AccountMigrationResult
import io.github.mgarmash.filex.data.syncstore.PinRoots
import io.github.mgarmash.filex.data.syncstore.RoomSyncStateStore
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.PinSpec
import io.github.mgarmash.filex.sync.RunMode
import io.github.mgarmash.filex.sync.RunStatus
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.lang.reflect.Proxy
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class UpgradeMigrationIntegrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var cleanupRemote: Pair<SyncIntegrationFixture, RemotePath>? = null

    @After
    fun tearDown() {
        runBlocking {
            cleanupRemote?.let { (fixture, root) -> runCatching { fixture.api.delete(root) } }
        }
        scope.cancel()
    }

    @Test
    fun generatedV01FixtureRunsSqlAndAccountMigrationThenSupportsSmokeOperations() = runBlocking {
        val server = IntegrationServer.require()
        val adminApi = server.client()
        val root = RemotePath.parse("Files://it-upgrade-" + UUID.randomUUID().toString().replace("-", ""))
        adminApi.mkdir(root)
        val remoteFixture = SyncIntegrationFixture(server, adminApi, root)
        cleanupRemote = remoteFixture to root
        remoteFixture.putRemoteFile(root.child("server-seed.txt"), "server seed\n".toByteArray())

        val filesDir = temp.newFolder("files")
        val cacheDir = temp.newFolder("cache")
        val legacyMirror = File(filesDir, "pins/Files/${root.name}")
        legacyMirror.mkdirs()
        File(legacyMirror, "legacy-local.txt").writeText("legacy local\n")
        File(cacheDir, "open/unscoped.bin").apply {
            parentFile?.mkdirs()
            writeText("old cache")
        }

        val profile = adminApi.me()
        val serverInfo = adminApi.capabilities()
        val settings = integrationSettingsStore(temp.newFile("settings.preferences_pb"), scope)
        settings.setServerUrl(server.baseUrl)
        settings.setAccount(profile)
        settings.setServerInfo(serverInfo, 10L)
        settings.saveUnifiedPushRegistration("distributor", "endpoint-hash", 7L, 20L)
        val secureStore = integrationDataStore(temp.newFile("secure.preferences_pb"), scope)
        val legacyTokenCipher = PlainIntegrationCipher.encrypt(server.token.toByteArray())
        secureStore.edit { preferences ->
            preferences[stringPreferencesKey("token_ciphertext")] = Base64.getEncoder().encodeToString(legacyTokenCipher.ciphertext)
            preferences[stringPreferencesKey("token_iv")] = Base64.getEncoder().encodeToString(legacyTokenCipher.iv)
        }
        // The migration manager must use the DataStore that carries the legacy ciphertext.
        val legacyTokenStore = io.github.mgarmash.filex.data.secure.TokenStore(secureStore, PlainIntegrationCipher)

        val context = RuntimeEnvironment.getApplication()
        val databaseName = "upgrade-fixture-${UUID.randomUUID()}.db"
        val databaseFile = context.getDatabasePath(databaseName)
        databaseFile.parentFile?.mkdirs()
        databaseFile.delete()
        createV2FixtureDatabase(databaseFile, root)

        val db = Room.databaseBuilder(context, FilexDatabase::class.java, databaseName)
            .addMigrations(FilexMigrations.MIGRATION_1_2, FilexMigrations.MIGRATION_2_3, FilexMigrations.MIGRATION_3_4)
            .build()
        try {
            val migratedPin = db.pinDao().get(LEGACY_ACCOUNT_ID, 11L)
            assertNotNull(migratedPin)
            assertEquals(root.toString(), migratedPin?.remotePath)
            assertTrue(migratedPin?.offlineEnabled == true)
            val migratedTransfer = db.transferDao().get(LEGACY_ACCOUNT_ID, 21L)
            assertNotNull(migratedTransfer)
            assertEquals(root.child("transfer.bin").toString(), migratedTransfer?.remotePath)

            val manager = AccountMigrationManager(db, settings, legacyTokenStore, filesDir, cacheDir, nowMillis = { 30L })
            assertEquals(AccountMigrationResult.Completed(1), manager.migrate())
            assertEquals(AccountMigrationResult.Completed(1), manager.migrate())

            val account = db.accountDao().get(LEGACY_ACCOUNT_ID)
            assertNotNull(account)
            assertEquals(server.baseUrl, account?.serverUrl)
            assertEquals(profile.userId, account?.userId)
            assertEquals(server.token, legacyTokenStore.read(LEGACY_ACCOUNT_ID))
            assertNull(secureStore.data.first()[stringPreferencesKey("token_ciphertext")])
            val push = db.pushRegistrationDao().get(LEGACY_ACCOUNT_ID)
            assertNotNull(push)
            assertEquals("default", push?.upInstance)
            assertEquals("endpoint-hash", push?.endpointHash)

            val scopedMirror = PinRoots.localRoot(filesDir, LEGACY_ACCOUNT_ID, root, isFile = false)
            assertEquals("legacy local\n", File(scopedMirror, "legacy-local.txt").readText())
            assertFalse(File(filesDir, "pins/Files").exists())
            assertFalse(File(cacheDir, "open/unscoped.bin").exists())
            val rescopedTransfer = db.transferDao().get(LEGACY_ACCOUNT_ID, 21L)
            assertTrue(rescopedTransfer?.localUri.orEmpty().contains(LEGACY_ACCOUNT_ID.value))

            val migratedToken = legacyTokenStore.read(LEGACY_ACCOUNT_ID)
            assertNotNull(migratedToken)
            val migratedApi = server.client(migratedToken!!)

            // Browse smoke as the migrated account.
            val listing = migratedApi.list(root)
            assertTrue(listing.entries.any { it.path == root.child("server-seed.txt") })

            // Pin/sync smoke as the migrated account: the migrated legacy mirror uploads its local file
            // and downloads the file that existed only on the server.
            val engine = remoteFixture.engine(
                localRoot = scopedMirror,
                store = RoomSyncStateStore(db, LEGACY_ACCOUNT_ID),
                bookmarks = InMemoryUploadBookmarkStore(),
                api = migratedApi,
            )
            val pin = PinSpec(id = 11L, remoteRoot = root.toString(), isFile = false)
            val result = engine.run(pin, RunMode.MANUAL)
            assertEquals(RunStatus.SUCCESS, result.status)
            assertTrue(db.baselineDao().count(LEGACY_ACCOUNT_ID, 11L) > 0L)
            assertEquals("server seed\n", File(scopedMirror, "server-seed.txt").readText())
            assertTrue(remoteFixture.remoteExists(root.child("legacy-local.txt")))

            // Transfer smoke as the migrated account.
            val uploadBytes = "migrated transfer upload\n".toByteArray()
            migratedApi.uploadMultipart(root, "transfer-smoke.txt", BytesUploadSource(uploadBytes), "none") {}
            val uploadedEntry = requireNotNull(remoteFixture.remoteEntry(root.child("transfer-smoke.txt")))
            val download = ByteArrayOutputStream()
            migratedApi.download(root.child("transfer-smoke.txt"), uploadedEntry.size, 0) { input -> input.copyTo(download) }
            assertEquals(uploadBytes.toList(), download.toByteArray().toList())
        } finally {
            db.close()
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun interruptedSqlMigrationTransactionRollsBackAndPreservesV2SourceTables() {
        val context = RuntimeEnvironment.getApplication()
        val databaseName = "upgrade-failure-fixture-${UUID.randomUUID()}.db"
        val databaseFile = context.getDatabasePath(databaseName)
        databaseFile.parentFile?.mkdirs()
        databaseFile.delete()
        val root = RemotePath.parse("Files://upgrade-failure")
        createV2FixtureDatabase(databaseFile, root, includeOrphanBaseline = true)

        val sqlite = SQLiteDatabase.openOrCreateDatabase(databaseFile, null)
        var crashed = false
        try {
            sqlite.beginTransaction()
            try {
                FilexMigrations.MIGRATION_2_3.migrate(
                    sqlite.asCrashingSupportDatabase("DROP TABLE `remote_entries`"),
                )
                sqlite.setTransactionSuccessful()
            } catch (expected: SQLiteException) {
                assertEquals("injected migration crash", expected.message)
                crashed = true
            } finally {
                sqlite.endTransaction()
            }

            assertTrue(crashed)
            assertEquals(2, sqlite.version)
            assertEquals(1, sqlite.countRows("SELECT COUNT(*) FROM pins WHERE id = 11"))
            assertEquals(1, sqlite.countRows("SELECT COUNT(*) FROM baseline WHERE pin_id = 999"))
            assertEquals(1, sqlite.countRows("SELECT COUNT(*) FROM transfers WHERE id = 21"))
            assertEquals(0, sqlite.countRows("SELECT COUNT(*) FROM sqlite_master WHERE name = 'new_remote_entries'"))
            assertEquals(0, sqlite.countRows("SELECT COUNT(*) FROM sqlite_master WHERE name = 'new_pins'"))
            assertEquals(0, sqlite.countRows("SELECT COUNT(*) FROM sqlite_master WHERE name = 'accounts'"))
        } finally {
            sqlite.close()
            context.deleteDatabase(databaseName)
        }
    }

    private fun createV2FixtureDatabase(file: File, root: RemotePath, includeOrphanBaseline: Boolean = false) {
        val sqlite = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            sqlite.createSchemaFromExportedJson(2)
            sqlite.insertV2Pin(11L, root.toString())
            sqlite.put(
                "transfers",
                "id" to 21L,
                "direction" to "DOWN",
                "remote_path" to root.child("transfer.bin").toString(),
                "local_uri" to "/legacy-cache/open/transfer.bin",
                "display_name" to "transfer.bin",
                "size" to 100L,
                "bytes_done" to 10L,
                "state" to "QUEUED",
                "error" to null,
                "created_at" to 1000L,
                "updated_at" to 2000L,
                "work_id" to "legacy-work",
                "purpose" to "OPEN",
                "mime" to "text/plain",
                "remote_sig" to "10:20",
                "expect" to null,
            )
            if (includeOrphanBaseline) {
                sqlite.put(
                    "baseline",
                    "pin_id" to 999L,
                    "rel" to "orphan.txt",
                    "local_sig" to "1:1",
                    "remote_sig" to "1:1",
                    "is_dir" to 0,
                )
            }
            sqlite.put("notif_state", "id" to 1L, "last_seen_id" to 77L, "last_poll_at" to 8800L)
            sqlite.put("shown_notifications", "id" to 77L, "shown_at" to 8700L)
            sqlite.version = 2
        } finally {
            sqlite.close()
        }
    }

    private fun SQLiteDatabase.insertV2Pin(id: Long, path: String) = put(
        "pins",
        "id" to id,
        "remote_path" to path,
        "kind" to "DIR",
        "created_at" to 100L,
        "status" to "IDLE",
        "status_detail" to null,
        "last_success_at" to null,
        "last_run_json" to null,
        "cursor" to null,
        "last_full_walk_at" to null,
        "holding" to 0,
        "held_count" to 0,
        "local_bytes" to 0L,
        "has_baseline" to 0,
    )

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

    private fun SQLiteDatabase.asCrashingSupportDatabase(failOn: String): SupportSQLiteDatabase = Proxy.newProxyInstance(
        SupportSQLiteDatabase::class.java.classLoader,
        arrayOf(SupportSQLiteDatabase::class.java),
    ) { _, method, args ->
        when (method.name) {
            "execSQL" -> {
                val sql = args!![0] as String
                if (sql.contains(failOn)) throw SQLiteException("injected migration crash")
                if (args.size == 1) {
                    execSQL(sql)
                } else {
                    execSQL(sql, args[1] as Array<out Any?>)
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
            "toString" -> "CrashingMigrationSupportDatabase"
            else -> throw UnsupportedOperationException("${method.name} is not needed by this migration test")
        }
    } as SupportSQLiteDatabase

    private fun SQLiteDatabase.countRows(sql: String): Int = rawQuery(sql, null).use { cursor ->
        cursor.moveToFirst()
        cursor.getInt(0)
    }

    private fun SQLiteDatabase.put(table: String, vararg values: Pair<String, Any?>) {
        val content = ContentValues()
        for ((key, value) in values) {
            when (value) {
                null -> content.putNull(key)
                is String -> content.put(key, value)
                is Long -> content.put(key, value)
                is Int -> content.put(key, value)
                else -> error("unsupported value $value")
            }
        }
        insertOrThrow(table, null, content)
    }
}
