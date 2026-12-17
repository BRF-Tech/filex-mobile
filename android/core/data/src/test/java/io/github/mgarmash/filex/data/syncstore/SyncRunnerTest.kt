package io.github.mgarmash.filex.data.syncstore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.api.upload.UploadBookmark
import io.github.mgarmash.filex.api.upload.UploadBookmarkStore
import io.github.mgarmash.filex.api.upload.Uploader
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.PinKind
import io.github.mgarmash.filex.data.db.PinStatus
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.data.db.testAccountRow
import io.github.mgarmash.filex.data.db.testPin
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.sync.RunMode
import io.github.mgarmash.filex.sync.RunStatus
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SyncRunnerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var tiny: TinyFilexServer
    private lateinit var db: FilexDatabase

    @Before
    fun setUp() {
        tiny = TinyFilexServer()
        tiny.start()
        db = newTestDatabase(RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() {
        db.close()
        tiny.shutdown()
    }

    @Test
    fun successfulRunSyncsIntoPinMirrorAndUpdatesPinStatusAndSummary() = runBlocking {
        tiny.putFile("Files://pin/a.txt", "alpha", 1_000)
        val pinId = db.pinDao().insert(testPin("Files://pin"))
        val filesDir = temp.newFolder("files")
        val runner = newRunner(filesDir, this)

        val result = runner.run(LEGACY_ACCOUNT_ID, pinId, RunMode.MANUAL)

        assertEquals("issues=${result.issues} pin=${db.pinDao().get(LEGACY_ACCOUNT_ID, pinId)}", RunStatus.SUCCESS, result.status)
        assertEquals("alpha", File(filesDir, "pins/00000000-0000-4000-8000-000000000001/Files/pin/a.txt").readText())
        val pin = db.pinDao().get(LEGACY_ACCOUNT_ID, pinId)!!
        assertEquals(PinStatus.IDLE, pin.status)
        assertNull(pin.statusDetail)
        assertEquals(1_700_000_000_000L, pin.lastSuccessAt)
        assertTrue(pin.hasBaseline)
        val summary = Json.parseToJsonElement(pin.lastRunJson!!).jsonObject
        assertEquals("1", summary.getValue("downloaded").jsonPrimitive.content)
        assertEquals("0", summary.getValue("failed").jsonPrimitive.content)
        assertEquals("SUCCESS", summary.getValue("status").jsonPrimitive.content)
    }

    @Test
    fun plainFavoriteRunIsASuccessfulNoop() = runBlocking {
        tiny.putFile("Files://bookmark/a.txt", "must not download", 1_000)
        val pinId = db.pinDao().insert(testPin("Files://bookmark").copy(offlineEnabled = false))
        val filesDir = temp.newFolder("files")

        val result = newRunner(filesDir, this).run(LEGACY_ACCOUNT_ID, pinId, RunMode.MANUAL)

        assertEquals(RunStatus.SUCCESS, result.status)
        val pin = db.pinDao().get(LEGACY_ACCOUNT_ID, pinId)!!
        assertEquals(PinStatus.IDLE, pin.status)
        assertNull(pin.lastSuccessAt)
        assertFalse(pin.hasBaseline)
        assertFalse(File(filesDir, "pins/${LEGACY_ACCOUNT_ID.value}/Files/bookmark/a.txt").exists())
    }

    @Test
    fun remoteMissingRunMapsToPinStatusWithoutDeletingLocalMirror() = runBlocking {
        val filesDir = temp.newFolder("files")
        val mirror = File(filesDir, "pins/00000000-0000-4000-8000-000000000001/Files/missing")
        mirror.mkdirs()
        File(mirror, "kept.txt").writeText("kept")
        val pinId = db.pinDao().insert(testPin("Files://missing"))
        db.pinDao().setHasBaseline(LEGACY_ACCOUNT_ID, pinId, true)
        db.baselineDao().replaceAll(LEGACY_ACCOUNT_ID, 
            pinId,
            listOf(io.github.mgarmash.filex.data.db.BaselineRow(accountId = LEGACY_ACCOUNT_ID, pinId = pinId, rel = "kept.txt", localSig = "4:1", remoteSig = "4:1", isDir = false)),
        )
        val runner = newRunner(filesDir, this)

        val result = runner.run(LEGACY_ACCOUNT_ID, pinId, RunMode.MANUAL)

        assertEquals(RunStatus.REMOTE_MISSING, result.status)
        assertEquals(PinStatus.REMOTE_MISSING, db.pinDao().get(LEGACY_ACCOUNT_ID, pinId)!!.status)
        assertNotNull(db.pinDao().get(LEGACY_ACCOUNT_ID, pinId)!!.statusDetail)
        assertEquals("kept", File(mirror, "kept.txt").readText())
    }

    @Test
    fun filePinUsesItsParentAsTheEngineRoot() = runBlocking {
        tiny.putFile("Files://pin/single.txt", "single", 2_000)
        val pinId = db.pinDao().insert(testPin("Files://pin/single.txt", kind = PinKind.FILE))
        val filesDir = temp.newFolder("files")

        val result = newRunner(filesDir, this).run(LEGACY_ACCOUNT_ID, pinId, RunMode.MANUAL)

        assertEquals("issues=${result.issues} pin=${db.pinDao().get(LEGACY_ACCOUNT_ID, pinId)}", RunStatus.SUCCESS, result.status)
        assertEquals("single", File(filesDir, "pins/00000000-0000-4000-8000-000000000001/Files/pin/single.txt").readText())
    }


    @Test
    fun identicalRemotePathsInDifferentAccountsUseIsolatedMirrorRoots() = runBlocking {
        tiny.putFile("Files://shared/same.txt", "alpha", 3_000)
        val otherAccount = AccountId("00000000-0000-4000-8000-000000000002")
        db.accountDao().upsert(testAccountRow(otherAccount, tiny.url()))
        val legacyPinId = db.pinDao().insert(testPin("Files://shared"))
        val otherPinId = db.pinDao().insert(testPin("Files://shared").copy(accountId = otherAccount))
        val filesDir = temp.newFolder("files")
        val runner = newRunner(filesDir, this)

        val legacyResult = runner.run(LEGACY_ACCOUNT_ID, legacyPinId, RunMode.MANUAL)
        val otherResult = runner.run(otherAccount, otherPinId, RunMode.MANUAL)

        assertEquals(RunStatus.SUCCESS, legacyResult.status)
        assertEquals(RunStatus.SUCCESS, otherResult.status)
        val legacyMirror = File(filesDir, "pins/${LEGACY_ACCOUNT_ID.value}/Files/shared/same.txt")
        val otherMirror = File(filesDir, "pins/${otherAccount.value}/Files/shared/same.txt")
        assertNotEquals(legacyMirror.absolutePath, otherMirror.absolutePath)
        assertEquals("alpha", legacyMirror.readText())
        assertEquals("alpha", otherMirror.readText())

        val otherBaselineBefore = db.baselineDao().load(otherAccount, otherPinId)
        legacyMirror.writeText("legacy edit")
        val uploadResult = runner.run(LEGACY_ACCOUNT_ID, legacyPinId, RunMode.MANUAL)

        assertEquals("issues=${uploadResult.issues}", RunStatus.SUCCESS, uploadResult.status)
        assertEquals("legacy edit", tiny.fileBytes("Files://shared/same.txt")?.toString(Charsets.UTF_8))
        assertEquals("alpha", otherMirror.readText())
        assertEquals(otherBaselineBefore, db.baselineDao().load(otherAccount, otherPinId))
        assertNotEquals(otherBaselineBefore, db.baselineDao().load(LEGACY_ACCOUNT_ID, legacyPinId))
    }

    private fun newRunner(filesDir: File, scope: CoroutineScope): SyncRunner {
        val client = FilexClient(
            FilexClient.Config(
                baseUrl = tiny.url(),
                tokenProvider = { "api-token" },
                userAgent = "filex-android/test (Android test)",
                okHttp = OkHttpClient(),
            ),
        )
        val bookmarks = object : UploadBookmarkStore {
            private val rows = mutableMapOf<String, UploadBookmark>()
            override suspend fun find(key: String): UploadBookmark? = rows[key]
            override suspend fun save(bookmark: UploadBookmark) {
                rows[bookmark.key] = bookmark
            }
            override suspend fun delete(key: String) {
                rows.remove(key)
            }
        }
        val settingsFile = File(temp.root, "settings-${System.nanoTime()}.preferences_pb")
        val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { settingsFile },
        )
        val zone = ZoneOffset.UTC
        return SyncRunner(
            filesDir = filesDir,
            database = db,
            api = client,
            uploader = Uploader(client, tiny.url(), stagedThreshold = 16, sleeper = {}),
            bookmarks = bookmarks,
            settings = SettingsStore(dataStore),
            clock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), zone),
            zone = zone,
        )
    }
}
