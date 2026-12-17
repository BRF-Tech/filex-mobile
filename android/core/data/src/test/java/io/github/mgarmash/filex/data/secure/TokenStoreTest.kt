package io.github.mgarmash.filex.data.secure

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import java.security.GeneralSecurityException
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class TokenStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun tokenRoundTripsThroughCipherAndDataStore() = runTest {
        val dataStore = testDataStore(File(temporaryFolder.root, "secure.preferences_pb"), backgroundScope)
        val store = TokenStore(dataStore, FakeSecretCipher())

        assertNull(store.read(LEGACY_ACCOUNT_ID))
        store.save(LEGACY_ACCOUNT_ID, "test credential")
        assertEquals("test credential", store.read(LEGACY_ACCOUNT_ID))
    }

    @Test
    fun clearRemovesSavedToken() = runTest {
        val dataStore = testDataStore(File(temporaryFolder.root, "secure.preferences_pb"), backgroundScope)
        val store = TokenStore(dataStore, FakeSecretCipher())

        store.save(LEGACY_ACCOUNT_ID, "test credential")
        store.clear(LEGACY_ACCOUNT_ID)

        assertNull(store.read(LEGACY_ACCOUNT_ID))
    }

    @Test
    fun corruptedCiphertextReadsNullAndIsCleared() = runTest {
        val dataStore = testDataStore(File(temporaryFolder.root, "secure.preferences_pb"), backgroundScope)
        val cipher = FakeSecretCipher()
        val store = TokenStore(dataStore, cipher)

        store.save(LEGACY_ACCOUNT_ID, "test credential")
        dataStore.edit { preferences ->
            preferences[TokenStore.tokenCiphertextKey(LEGACY_ACCOUNT_ID)] = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
        }

        assertNull(store.read(LEGACY_ACCOUNT_ID))
        val preferences = dataStore.data.first()
        assertNull(preferences[TokenStore.tokenCiphertextKey(LEGACY_ACCOUNT_ID)])
        assertNull(preferences[TokenStore.tokenIvKey(LEGACY_ACCOUNT_ID)])
    }

    @Test
    fun tokensAreIndependentPerAccountAndClearOnlyDeletesThatAccount() = runTest {
        val dataStore = testDataStore(File(temporaryFolder.root, "secure.preferences_pb"), backgroundScope)
        val store = TokenStore(dataStore, FakeSecretCipher())
        val otherAccount = io.github.mgarmash.filex.model.AccountId("00000000-0000-4000-8000-000000000002")

        store.save(LEGACY_ACCOUNT_ID, "legacy credential")
        store.save(otherAccount, "other credential")

        assertEquals("legacy credential", store.read(LEGACY_ACCOUNT_ID))
        assertEquals("other credential", store.read(otherAccount))

        store.clear(LEGACY_ACCOUNT_ID)

        assertNull(store.read(LEGACY_ACCOUNT_ID))
        assertEquals("other credential", store.read(otherAccount))
    }


    @Test
    fun legacyTokenMigrationReencryptsScopedCopyAndDeactivatesOldCiphertext() = runTest {
        val dataStore = testDataStore(File(temporaryFolder.root, "secure.preferences_pb"), backgroundScope)
        val cipher = FakeSecretCipher()
        val store = TokenStore(dataStore, cipher)
        val encrypted = cipher.encrypt("legacy credential".toByteArray(Charsets.UTF_8))
        dataStore.edit { preferences ->
            preferences[TOKEN_CIPHERTEXT_KEY] = Base64.getEncoder().encodeToString(encrypted.ciphertext)
            preferences[TOKEN_IV_KEY] = Base64.getEncoder().encodeToString(encrypted.iv)
        }

        assertTrue(store.migrateLegacyToken(LEGACY_ACCOUNT_ID))

        assertEquals("legacy credential", store.read(LEGACY_ACCOUNT_ID))
        assertFalse(store.hasLegacyToken())
        val preferences = dataStore.data.first()
        assertNull(preferences[TOKEN_CIPHERTEXT_KEY])
        assertNull(preferences[TOKEN_IV_KEY])
        assertNotNull(preferences[TokenStore.tokenCiphertextKey(LEGACY_ACCOUNT_ID)])
        assertNotNull(preferences[TokenStore.tokenIvKey(LEGACY_ACCOUNT_ID)])
    }

    private fun testDataStore(file: File, scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file },
        )

    private class FakeSecretCipher : SecretCipher {
        override fun encrypt(plaintext: ByteArray): EncryptedSecret =
            EncryptedSecret(
                ciphertext = plaintext.reversedArray() + INTEGRITY_BYTE,
                iv = byteArrayOf(1, 2, 3),
            )

        override fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray {
            if (!iv.contentEquals(byteArrayOf(1, 2, 3)) || ciphertext.lastOrNull() != INTEGRITY_BYTE) {
                throw GeneralSecurityException("fake authentication failure")
            }
            return ciphertext.copyOfRange(0, ciphertext.size - 1).reversedArray()
        }

        private companion object {
            const val INTEGRITY_BYTE: Byte = 0x55
        }
    }
}
