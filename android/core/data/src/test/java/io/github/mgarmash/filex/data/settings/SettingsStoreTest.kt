package io.github.mgarmash.filex.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.mgarmash.filex.model.Account
import io.github.mgarmash.filex.model.ServerInfo
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SettingsStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun defaultsMatchTheSpecification() = runTest {
        val store = newStore(backgroundScope)

        assertNull(store.serverUrl.first())
        assertNull(store.account.first())
        assertNull(store.serverInfo.first())
        assertEquals(SyncInterval.H1, store.syncInterval.first())
        assertEquals(false, store.wifiOnly.first())
        assertEquals(false, store.chargingOnly.first())
        assertEquals(3, store.transfers.first())
        assertEquals(1024L * 1024L * 1024L, store.viewCacheLimitBytes.first())
        assertEquals(DEFAULT_NOTIFICATION_CATEGORIES, store.notificationCategories.first())
        assertNull(store.pendingAuth.first())
        assertEquals(false, store.unifiedPushEnabled.first())
        assertEquals(UnifiedPushRegistration(), store.unifiedPushRegistration.first())
        assertEquals(false, store.onboardingDone.first())
        assertEquals(false, store.diagnosticsHttpLogging.first())
        assertEquals(Theme.SYSTEM, store.theme.first())
        assertEquals(true, store.updateUnmeteredOnly.first())
        assertEquals(true, store.updateBackgroundChecksEnabled.first())
        assertNull(store.lastNotifiedUpdateVersion.first())
        assertNull(store.downloadedUpdate.first())
        assertNull(store.downloadedUpdateVerificationFailure.first())
        assertEquals(BrowseSort(), store.browseSort.first())
    }


    @Test
    fun diagnosticsHttpLoggingDefaultsOff() = runTest {
        val store = newStore(backgroundScope)

        assertFalse(store.diagnosticsHttpLogging.first())
    }

    @Test
    fun everySettingRoundTrips() = runTest {
        val store = newStore(backgroundScope)
        val account = Account(userId = 7L, email = "user@example.com", username = "user", locale = null)
        val info = ServerInfo(
            release = "v0.62.1",
            version = "0.62.1",
            chunkSize = 8L * 1024 * 1024,
            maxUploadSize = 10L * 1024 * 1024 * 1024,
            shareMaxTtlDays = null,
            searchEnabled = true,
        )
        val pending = PendingAuth(
            state = "state",
            verifier = "verifier",
            serverUrl = "https://server.example",
            createdAt = 123L,
        )

        store.setServerUrl("https://server.example")
        store.setAccount(account)
        store.setServerInfo(info, fetchedAt = 456L)
        store.setSyncInterval(SyncInterval.M15)
        store.setWifiOnly(true)
        store.setChargingOnly(true)
        store.setTransfers(4)
        store.setViewCacheLimitBytes(2L * 1024 * 1024 * 1024)
        store.setNotificationCategories(setOf(NotificationCategory.COMMENTS, NotificationCategory.SHARES))
        store.setPendingAuth(pending)
        store.setUnifiedPushEnabled(true)
        store.setOnboardingDone(true)
        store.setDiagnosticsHttpLogging(true)
        store.setTheme(Theme.DARK)
        store.setUpdateUnmeteredOnly(false)
        store.setUpdateBackgroundChecksEnabled(false)
        store.setLastNotifiedUpdateVersion("0.4.0")
        val downloaded = DownloadedUpdate(
            versionName = "0.4.0",
            versionCode = 400,
            tag = "v0.4.0",
            apkPath = "/tmp/filex-0.4.0.apk",
            sha256 = "a".repeat(64),
            size = 123456L,
            downloadedAt = 789L,
        )
        store.setDownloadedUpdate(downloaded)
        val verificationFailure = DownloadedUpdateVerificationFailure(
            versionName = "0.4.0",
            reason = DownloadedUpdateVerificationFailureReason.FILE_MISSING,
            detectedAt = 790L,
        )
        store.setDownloadedUpdateVerificationFailure(verificationFailure)
        store.setBrowseSort(BrowseSort(BrowseSortField.SIZE, BrowseSortDirection.DESCENDING))

        assertEquals("https://server.example", store.serverUrl.first())
        assertEquals(account, store.account.first())
        assertEquals(ServerInfoSnapshot(info, 456L), store.serverInfo.first())
        assertEquals(SyncInterval.M15, store.syncInterval.first())
        assertEquals(true, store.wifiOnly.first())
        assertEquals(true, store.chargingOnly.first())
        assertEquals(4, store.transfers.first())
        assertEquals(2L * 1024 * 1024 * 1024, store.viewCacheLimitBytes.first())
        assertEquals(setOf(NotificationCategory.COMMENTS, NotificationCategory.SHARES), store.notificationCategories.first())
        assertEquals(pending, store.pendingAuth.first())
        assertEquals(true, store.unifiedPushEnabled.first())
        assertEquals(true, store.onboardingDone.first())
        assertEquals(true, store.diagnosticsHttpLogging.first())
        assertEquals(Theme.DARK, store.theme.first())
        assertEquals(false, store.updateUnmeteredOnly.first())
        assertEquals(false, store.updateBackgroundChecksEnabled.first())
        assertEquals("0.4.0", store.lastNotifiedUpdateVersion.first())
        assertEquals(downloaded, store.downloadedUpdate.first())
        assertEquals(verificationFailure, store.downloadedUpdateVerificationFailure.first())
        assertEquals(BrowseSort(BrowseSortField.SIZE, BrowseSortDirection.DESCENDING), store.browseSort.first())
    }

    @Test
    fun pendingAuthRoundTripsAddAccountAndReauthenticationShapes() = runTest {
        val store = newStore(backgroundScope)
        val accountId = io.github.mgarmash.filex.model.AccountId("00000000-0000-4000-8000-000000000002")

        val addAccount = PendingAuth("state-a", "verifier-a", "https://server.example", 1L, accountId = null)
        store.setPendingAuth(addAccount)
        assertEquals(addAccount, store.pendingAuth.first())

        val reauthentication = PendingAuth("state-r", "verifier-r", "https://server.example", 2L, accountId = accountId)
        store.setPendingAuth(reauthentication)
        assertEquals(reauthentication, store.pendingAuth.first())
    }

    @Test
    fun unifiedPushRegistrationRoundTripsAndClears() = runTest {
        val store = newStore(backgroundScope)

        store.saveUnifiedPushRegistration(
            distributor = "sh.ntfy.app",
            endpointHash = "abc123",
            deviceId = 42L,
            registeredAt = 123456L,
        )
        store.setUnifiedPushReauthRequired(true)

        assertEquals(
            UnifiedPushRegistration(
                enabled = true,
                distributor = "sh.ntfy.app",
                endpointHash = "abc123",
                deviceId = 42L,
                registeredAt = 123456L,
                reauthRequired = true,
            ),
            store.unifiedPushRegistration.first(),
        )

        store.saveUnifiedPushRegistration(
            distributor = "sh.ntfy.app",
            endpointHash = "def456",
            deviceId = 43L,
            registeredAt = 123999L,
        )
        assertEquals(false, store.unifiedPushRegistration.first().reauthRequired)

        store.clearUnifiedPushRegistration()
        assertEquals(UnifiedPushRegistration(), store.unifiedPushRegistration.first())
    }

    @Test
    fun nullableValuesCanBeClearedIndividually() = runTest {
        val store = newStore(backgroundScope)
        store.setServerUrl("https://server.example")
        store.setAccount(Account(1L, "a@example.com", "a", "en"))
        store.setServerInfo(
            ServerInfo("v", "1", 1L, 2L, 3, false),
            fetchedAt = 10L,
        )
        store.setPendingAuth(PendingAuth("s", "v", "u", 1L))

        store.setServerUrl(null)
        store.setAccount(null)
        store.setServerInfo(null)
        store.setPendingAuth(null)

        assertNull(store.serverUrl.first())
        assertNull(store.account.first())
        assertNull(store.serverInfo.first())
        assertNull(store.pendingAuth.first())
    }


    @Test
    fun serverLocationsRoundTripAndClearPerAccount() = runTest {
        val store = newStore(backgroundScope)
        val first = io.github.mgarmash.filex.model.AccountId("00000000-0000-4000-8000-000000000002")
        val second = io.github.mgarmash.filex.model.AccountId("00000000-0000-4000-8000-000000000003")

        assertEquals(emptyMap<io.github.mgarmash.filex.model.AccountId, String?>(), store.serverLocations.first())

        store.setServerLocation(first, "Files://Documents/a")
        store.setServerLocation(second, null)

        assertEquals("Files://Documents/a", store.serverLocations.first()[first])
        assertTrue(store.serverLocations.first().containsKey(second))
        assertNull(store.serverLocations.first()[second])

        store.setServerLocation(first, null)
        assertNull(store.serverLocations.first()[first])
        assertTrue(store.serverLocations.first().containsKey(first))

        store.clearServerLocation(first)
        assertFalse(store.serverLocations.first().containsKey(first))
        assertTrue(store.serverLocations.first().containsKey(second))
    }

    @Test
    fun clearRestoresDefaults() = runTest {
        val store = newStore(backgroundScope)
        store.setOnboardingDone(true)
        store.setTheme(Theme.LIGHT)
        store.clear()

        assertEquals(false, store.onboardingDone.first())
        assertEquals(false, store.diagnosticsHttpLogging.first())
        assertEquals(Theme.SYSTEM, store.theme.first())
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
