package io.github.mgarmash.filex.data.repo

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.mgarmash.filex.data.db.AccountRow
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.encodeServerInfoJson
import io.github.mgarmash.filex.data.db.LogEventRow
import io.github.mgarmash.filex.data.db.LogLevel
import io.github.mgarmash.filex.data.db.PinRow
import io.github.mgarmash.filex.data.db.PinKind
import io.github.mgarmash.filex.data.db.PinStatus
import io.github.mgarmash.filex.data.db.TransferDirection
import io.github.mgarmash.filex.data.db.TransferPurpose
import io.github.mgarmash.filex.data.db.TransferRow
import io.github.mgarmash.filex.data.db.TransferState
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.model.Account
import io.github.mgarmash.filex.model.ServerInfo
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class DiagnosticsRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var db: FilexDatabase

    @Before
    fun setUp() {
        db = newTestDatabase(RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun reportHasExpectedSectionsAndNoSecrets() = runTest {
        val store = newStore(backgroundScope)
        val secretToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        db.accountDao().upsert(
            AccountRow(
                id = io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID,
                serverUrl = "https://files.example.com",
                userId = 1L,
                email = "max@example.com",
                username = "max",
                locale = "en",
                displayName = null,
                serverInfoJson = encodeServerInfoJson(ServerInfo("v0.62.1", "0.62.1", 8L, 9L, null, true)),
                serverInfoFetchedAt = 123L,
                createdAt = 1L,
                lastUsedAt = 1L,
            ),
        )
        db.pinDao().insert(
            PinRow(
                accountId = io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID,
                remotePath = "personal://docs",
                kind = PinKind.DIR,
                createdAt = 1L,
                status = PinStatus.ERROR,
                statusDetail = "pin=123456 failed",
                lastSuccessAt = 2L,
                lastRunJson = """{"planned":3,"applied":2,"status":"ERROR","token":"$secretToken"}""",
                localBytes = 42L,
            ),
        )
        db.transferDao().insert(
            TransferRow(
                accountId = io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID,
                direction = TransferDirection.DOWN,
                remotePath = "personal://secret-file",
                localUri = "content://secret-local-uri",
                displayName = "secret-file",
                size = 10L,
                bytesDone = 5L,
                state = TransferState.RUNNING,
                error = null,
                createdAt = 1L,
                updatedAt = 2L,
                workId = null,
                purpose = TransferPurpose.USER,
            ),
        )
        db.logEventDao().insert(
            LogEventRow(
                at = 10L,
                level = LogLevel.WARN,
                tag = "Sync",
                message = "upload failed token=$secretToken pin=123456 content://secret-log-uri",
            ),
        )

        val repository = DiagnosticsRepository(
            context = RuntimeEnvironment.getApplication(),
            databaseProvider = { db },
            settingsStore = store,
            workStateProvider = {
                listOf(WorkStateSummary("work-1", "ENQUEUED", 0, null, listOf("sync-all")))
            },
            appVersionName = "0.0.0-test",
            appVersionCode = 1,
            buildType = "debug",
            nowMillis = { 1_700_000_000_000L },
        )

        val file = repository.exportReport()
        val report = file.readText()

        assertTrue(report.contains("[App]"))
        assertTrue(report.contains("[Account]"))
        assertTrue(report.contains("[Settings]"))
        assertTrue(report.contains("[WorkManager]"))
        assertTrue(report.contains("[Favorites]"))
        assertTrue(report.contains("[Transfer queue]"))
        assertTrue(report.contains("[Log events: last 1]"))
        assertTrue(report.contains("server_host=files.example.com"))
        assertTrue(report.contains("server_release=v0.62.1"))
        assertTrue(report.contains("account_email=m***@example.com"))
        assertTrue(report.contains("work id=work-1 state=ENQUEUED"))
        assertTrue(report.contains("pin id=1 kind=DIR offline_enabled=true status=ERROR"))
        assertTrue(report.contains("issues=0"))
        assertTrue(report.contains("DOWN/RUNNING=1"))

        listOf(
            secretToken,
            "123456",
            "max@example.com",
            "secret-local-uri",
            "secret-log-uri",
            "content://secret",
            "personal://secret-file",
        ).forEach { secret ->
            assertFalse("report contains $secret: $report", report.contains(secret))
        }
        assertFalse(report.contains("\"token\""))
    }

    private fun newStore(scope: CoroutineScope): SettingsStore {
        val file = File(temporaryFolder.root, "settings-${System.nanoTime()}.preferences_pb")
        return SettingsStore(testDataStore(file, scope))
    }

    private fun testDataStore(file: File, scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file },
        )
}
