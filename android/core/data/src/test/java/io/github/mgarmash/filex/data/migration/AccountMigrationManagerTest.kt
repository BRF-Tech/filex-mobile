package io.github.mgarmash.filex.data.migration

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.TransferDirection
import io.github.mgarmash.filex.data.db.TransferPurpose
import io.github.mgarmash.filex.data.db.TransferRow
import io.github.mgarmash.filex.data.db.TransferState
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.data.repo.TransferRepository
import io.github.mgarmash.filex.data.secure.EncryptedSecret
import io.github.mgarmash.filex.data.secure.SecretCipher
import io.github.mgarmash.filex.data.secure.TOKEN_CIPHERTEXT_KEY
import io.github.mgarmash.filex.data.secure.TOKEN_IV_KEY
import io.github.mgarmash.filex.data.secure.TokenStore
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.model.Account
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.model.ServerInfo
import java.io.File
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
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
class AccountMigrationManagerTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun migratesMetadataTokenPushPinsCacheRowsAndCleansLegacyInputs() = runTest {
        val fixture = newFixture(backgroundScope)
        fixture.writeLegacyState()
        File(fixture.filesDir, "pins/Files/docs").mkdirs()
        File(fixture.filesDir, "pins/Files/docs/a.txt").writeText("a")
        val remote = RemotePath.parse("Files://docs/a.txt")
        val transferId = fixture.db.transferDao().insert(
            transferRow(
                direction = TransferDirection.DOWN,
                remotePath = remote.toString(),
                localUri = File(fixture.cacheDir, "open/old-digest/a.txt").absolutePath,
                state = TransferState.RUNNING,
                purpose = TransferPurpose.OPEN,
                bytesDone = 44L,
            ),
        )
        val safTransferId = fixture.db.transferDao().insert(
            transferRow(
                direction = TransferDirection.DOWN,
                remotePath = "Files://docs/saf.txt",
                localUri = "content://user/destination",
                state = TransferState.RUNNING,
                purpose = TransferPurpose.SAVE_AS,
                bytesDone = 55L,
            ),
        )
        File(fixture.cacheDir, "open/old-digest").mkdirs()
        File(fixture.cacheDir, "open/old-digest/a.txt").writeText("partial")

        val result = fixture.manager.migrate()

        assertEquals(AccountMigrationResult.Completed(1), result)
        val account = fixture.db.accountDao().get(LEGACY_ACCOUNT_ID)!!
        assertEquals("https://server.example", account.serverUrl)
        assertEquals(7L, account.userId)
        assertEquals("a@example.com", account.email)
        assertNotNull(account.serverInfoJson)
        assertEquals("secret-token", fixture.tokens.read(LEGACY_ACCOUNT_ID))
        assertFalse(fixture.tokens.hasLegacyToken())
        assertTrue(File(fixture.filesDir, "pins/${LEGACY_ACCOUNT_ID.value}/Files/docs/a.txt").isFile)
        assertFalse(File(fixture.filesDir, "pins/Files").exists())
        assertEquals("endpoint-hash", fixture.db.pushRegistrationDao().get(LEGACY_ACCOUNT_ID)?.endpointHash)
        assertEquals("distributor", fixture.db.pushRegistrationDao().get(LEGACY_ACCOUNT_ID)?.distributor)

        val migratedTransfer = fixture.db.transferDao().get(LEGACY_ACCOUNT_ID, transferId)!!
        assertEquals(
            TransferRepository.viewCacheFile(fixture.cacheDir, LEGACY_ACCOUNT_ID, remote, "a.txt").absolutePath,
            migratedTransfer.localUri,
        )
        assertEquals(0L, migratedTransfer.bytesDone)
        assertEquals(100L, migratedTransfer.createdAt)
        val safTransfer = fixture.db.transferDao().get(LEGACY_ACCOUNT_ID, safTransferId)!!
        assertEquals("content://user/destination", safTransfer.localUri)
        assertEquals(55L, safTransfer.bytesDone)
        assertFalse(File(fixture.cacheDir, "open/old-digest").exists())

        assertTrue(fixture.settings.accountMigrationCompleted.first())
        assertTrue(fixture.settings.accountMigrationCleanupDone.first())
        assertNull(fixture.settings.serverUrl.first())
        assertNull(fixture.settings.account.first())
        assertNull(fixture.settings.serverInfo.first())
    }

    @Test
    fun restartAfterPartialMirrorAndTokenMigrationIsIdempotent() = runTest {
        val fixture = newFixture(backgroundScope)
        fixture.writeLegacyState()
        assertTrue(fixture.tokens.migrateLegacyToken(LEGACY_ACCOUNT_ID))
        File(fixture.filesDir, "pins/${LEGACY_ACCOUNT_ID.value}/FilesA").mkdirs()
        File(fixture.filesDir, "pins/${LEGACY_ACCOUNT_ID.value}/FilesA/already.txt").writeText("already")
        File(fixture.filesDir, "pins/FilesB").mkdirs()
        File(fixture.filesDir, "pins/FilesB/pending.txt").writeText("pending")

        val first = fixture.manager.migrate()
        val second = fixture.manager.migrate()

        assertEquals(AccountMigrationResult.Completed(1), first)
        assertEquals(AccountMigrationResult.Completed(1), second)
        assertEquals("already", File(fixture.filesDir, "pins/${LEGACY_ACCOUNT_ID.value}/FilesA/already.txt").readText())
        assertEquals("pending", File(fixture.filesDir, "pins/${LEGACY_ACCOUNT_ID.value}/FilesB/pending.txt").readText())
        assertFalse(File(fixture.filesDir, "pins/FilesB").exists())
    }

    @Test
    fun pinMirrorConflictIsVisibleAndLeavesBothCopiesUntouched() = runTest {
        val fixture = newFixture(backgroundScope)
        fixture.writeLegacyState()
        File(fixture.filesDir, "pins/Files").mkdirs()
        File(fixture.filesDir, "pins/Files/source.txt").writeText("source")
        File(fixture.filesDir, "pins/${LEGACY_ACCOUNT_ID.value}/Files").mkdirs()
        File(fixture.filesDir, "pins/${LEGACY_ACCOUNT_ID.value}/Files/destination.txt").writeText("destination")

        val result = fixture.manager.migrate()

        assertTrue(result is AccountMigrationResult.Failure)
        assertTrue(fixture.settings.accountMigrationFailure.first()!!.contains("pin mirror migration conflict"))
        assertFalse(fixture.settings.accountMigrationCompleted.first())
        assertEquals("source", File(fixture.filesDir, "pins/Files/source.txt").readText())
        assertEquals("destination", File(fixture.filesDir, "pins/${LEGACY_ACCOUNT_ID.value}/Files/destination.txt").readText())
    }

    @Test
    fun emptyInstallCompletesAndRemovesMigrationPlaceholder() = runTest {
        val fixture = newFixture(backgroundScope)

        val result = fixture.manager.migrate()

        assertEquals(AccountMigrationResult.Completed(0), result)
        assertNull(fixture.db.accountDao().get(LEGACY_ACCOUNT_ID))
        assertTrue(fixture.settings.accountMigrationCompleted.first())
    }

    @Test
    fun missingLegacyMetadataWithSurvivingRowsFailsVisiblyAndPreservesRows() = runTest {
        val fixture = newFixture(backgroundScope)
        val pinId = fixture.db.pinDao().insert(
            io.github.mgarmash.filex.data.db.PinRow(
                accountId = LEGACY_ACCOUNT_ID,
                remotePath = "Files://docs",
                kind = io.github.mgarmash.filex.data.db.PinKind.DIR,
                createdAt = 12L,
            ),
        )

        val result = fixture.manager.migrate()

        assertTrue(result is AccountMigrationResult.Failure)
        assertTrue(fixture.settings.accountMigrationFailure.first()!!.contains("metadata is missing"))
        assertFalse(fixture.settings.accountMigrationCompleted.first())
        assertNotNull(fixture.db.pinDao().get(LEGACY_ACCOUNT_ID, pinId))
    }

    private fun newFixture(scope: CoroutineScope): Fixture {
        val suffix = java.util.UUID.randomUUID().toString()
        val settingsStore = SettingsStore(dataStore(File(temporaryFolder.root, "settings-$suffix.preferences_pb"), scope))
        val secureStore = dataStore(File(temporaryFolder.root, "secure-$suffix.preferences_pb"), scope)
        val tokenStore = TokenStore(secureStore, PlainCipher)
        val db = newTestDatabase(RuntimeEnvironment.getApplication())
        val filesDir = temporaryFolder.newFolder("files-$suffix")
        val cacheDir = temporaryFolder.newFolder("cache-$suffix")
        return Fixture(
            db = db,
            settings = settingsStore,
            tokens = tokenStore,
            filesDir = filesDir,
            cacheDir = cacheDir,
            secureStore = secureStore,
            manager = AccountMigrationManager(db, settingsStore, tokenStore, filesDir, cacheDir),
        )
    }

    private suspend fun Fixture.writeLegacyState() {
        settings.setServerUrl("https://server.example")
        settings.setAccount(Account(7L, "a@example.com", "alice", "en"))
        settings.setServerInfo(ServerInfo("release", "0.62.1", 1024, 2048, null, true), 10L)
        settings.saveUnifiedPushRegistration("distributor", "endpoint-hash", 42L, 11L)
        val encrypted = PlainCipher.encrypt("secret-token".toByteArray())
        secureStore.edit {
            it[TOKEN_CIPHERTEXT_KEY] = Base64.getEncoder().encodeToString(encrypted.ciphertext)
            it[TOKEN_IV_KEY] = Base64.getEncoder().encodeToString(encrypted.iv)
        }
    }

    private fun transferRow(
        direction: TransferDirection,
        remotePath: String,
        localUri: String,
        state: TransferState,
        purpose: TransferPurpose,
        bytesDone: Long,
    ): TransferRow = TransferRow(
        accountId = LEGACY_ACCOUNT_ID,
        direction = direction,
        remotePath = remotePath,
        localUri = localUri,
        displayName = remotePath.substringAfterLast('/'),
        size = 100L,
        bytesDone = bytesDone,
        state = state,
        error = null,
        createdAt = 100L,
        updatedAt = 101L,
        workId = "work-1",
        purpose = purpose,
        mime = "text/plain",
        remoteSig = "100:10",
        expect = null,
    )

    private fun dataStore(file: File, scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })

    private class Fixture(
        val db: FilexDatabase,
        val settings: SettingsStore,
        val tokens: TokenStore,
        val filesDir: File,
        val cacheDir: File,
        val secureStore: DataStore<Preferences>,
        val manager: AccountMigrationManager,
    )

    private object PlainCipher : SecretCipher {
        override fun encrypt(plaintext: ByteArray) = EncryptedSecret(plaintext, byteArrayOf(1))
        override fun decrypt(ciphertext: ByteArray, iv: ByteArray) = ciphertext
    }
}
