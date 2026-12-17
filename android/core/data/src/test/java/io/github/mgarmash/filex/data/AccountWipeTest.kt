package io.github.mgarmash.filex.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import io.github.mgarmash.filex.data.db.PinKind
import io.github.mgarmash.filex.data.db.PinRow
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.data.db.testAccountRow
import io.github.mgarmash.filex.data.secure.EncryptedSecret
import io.github.mgarmash.filex.data.secure.SecretCipher
import io.github.mgarmash.filex.data.secure.TokenStore
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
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
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AccountWipeTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun wipingOneAccountDeletesOnlyThatAccountsCredentialRowsMirrorAndViewCache() = runTest {
        val database = newTestDatabase(RuntimeEnvironment.getApplication())
        val otherAccount = AccountId("00000000-0000-4000-8000-000000000002")
        database.accountDao().upsert(testAccountRow(otherAccount))
        val legacyPin = database.pinDao().insert(PinRow(accountId = LEGACY_ACCOUNT_ID, remotePath = "Files://same", kind = PinKind.DIR, createdAt = 1L))
        val otherPin = database.pinDao().insert(PinRow(accountId = otherAccount, remotePath = "Files://same", kind = PinKind.DIR, createdAt = 1L))
        val tokenStore = TokenStore(testDataStore(File(temporaryFolder.root, "secure.preferences_pb"), backgroundScope), FakeCipher())
        tokenStore.save(LEGACY_ACCOUNT_ID, "legacy token")
        tokenStore.save(otherAccount, "other token")
        val filesDir = temporaryFolder.newFolder("files")
        val cacheDir = temporaryFolder.newFolder("cache")
        val legacyMirror = File(filesDir, "pins/${LEGACY_ACCOUNT_ID.value}/Files/same/file.txt").apply {
            parentFile?.mkdirs()
            writeText("legacy")
        }
        val otherMirror = File(filesDir, "pins/${otherAccount.value}/Files/same/file.txt").apply {
            parentFile?.mkdirs()
            writeText("other")
        }
        val legacyOpen = File(cacheDir, "open/${LEGACY_ACCOUNT_ID.value}/file.txt").apply {
            parentFile?.mkdirs()
            writeText("legacy")
        }
        val otherOpen = File(cacheDir, "open/${otherAccount.value}/file.txt").apply {
            parentFile?.mkdirs()
            writeText("other")
        }

        AccountWipe(database, tokenStore, filesDir, cacheDir).wipeAccount(LEGACY_ACCOUNT_ID)

        assertNull(tokenStore.read(LEGACY_ACCOUNT_ID))
        assertEquals("other token", tokenStore.read(otherAccount))
        assertFalse(legacyMirror.exists())
        assertFalse(legacyOpen.exists())
        assertTrue(otherMirror.exists())
        assertTrue(otherOpen.exists())
        assertTrue(database.pinDao().observeForAccount(LEGACY_ACCOUNT_ID).first().isEmpty())
        assertEquals(listOf(otherPin), database.pinDao().observeForAccount(otherAccount).first().map { it.id })
        assertNull(database.pinDao().get(LEGACY_ACCOUNT_ID, legacyPin))
        database.close()
    }

    private fun testDataStore(file: File, scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })

    private class FakeCipher : SecretCipher {
        override fun encrypt(plaintext: ByteArray): EncryptedSecret = EncryptedSecret(plaintext.reversedArray(), byteArrayOf(1))
        override fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray = ciphertext.reversedArray()
    }
}
