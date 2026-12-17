package io.github.mgarmash.filex.data.secure

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.mgarmash.filex.model.AccountId
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.Base64
import kotlinx.coroutines.flow.first

internal val TOKEN_CIPHERTEXT_KEY = stringPreferencesKey("token_ciphertext")
internal val TOKEN_IV_KEY = stringPreferencesKey("token_iv")

class LegacyTokenMigrationException(message: String, cause: Throwable? = null) : Exception(message, cause)

class TokenStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val cipherFactory: (AccountId) -> SecretCipher,
    private val legacyCipher: SecretCipher,
) {
    constructor(
        context: Context,
        cipherFactory: (AccountId) -> SecretCipher = { accountId ->
            AndroidKeyStoreSecretCipher(scopedTokenAlias(accountId))
        },
        legacyCipher: SecretCipher = AndroidKeyStoreSecretCipher(),
    ) : this(context.secureDataStore, cipherFactory, legacyCipher)

    internal constructor(
        dataStore: DataStore<Preferences>,
        cipher: SecretCipher,
    ) : this(dataStore, { cipher }, cipher)


    suspend fun save(accountId: AccountId, token: String) {
        val encrypted = cipherFactory(accountId).encrypt(token.toByteArray(Charsets.UTF_8))
        dataStore.edit { preferences ->
            preferences[tokenCiphertextKey(accountId)] = encoder.encodeToString(encrypted.ciphertext)
            preferences[tokenIvKey(accountId)] = encoder.encodeToString(encrypted.iv)
        }
    }

    suspend fun read(accountId: AccountId): String? {
        val ciphertextKey = tokenCiphertextKey(accountId)
        val ivKey = tokenIvKey(accountId)
        val preferences = dataStore.data.first()
        val encodedCiphertext = preferences[ciphertextKey]
        val encodedIv = preferences[ivKey]
        if (encodedCiphertext == null && encodedIv == null) return null
        if (encodedCiphertext == null || encodedIv == null) {
            warnAndClear(accountId)
            return null
        }

        return try {
            val ciphertext = decoder.decode(encodedCiphertext)
            val iv = decoder.decode(encodedIv)
            String(cipherFactory(accountId).decrypt(ciphertext, iv), Charsets.UTF_8)
        } catch (e: Exception) {
            if (
                e is GeneralSecurityException ||
                e is IllegalArgumentException ||
                e is IOException ||
                e is ProviderException
            ) {
                warnAndClear(accountId)
                null
            } else {
                throw e
            }
        }
    }

    suspend fun clear(accountId: AccountId) {
        dataStore.edit { preferences ->
            preferences.remove(tokenCiphertextKey(accountId))
            preferences.remove(tokenIvKey(accountId))
        }
        runCatching { cipherFactory(accountId).deleteKey() }
    }

    internal suspend fun hasToken(accountId: AccountId): Boolean {
        val preferences = dataStore.data.first()
        return preferences[tokenCiphertextKey(accountId)] != null || preferences[tokenIvKey(accountId)] != null
    }

    internal suspend fun hasLegacyToken(): Boolean {
        val preferences = dataStore.data.first()
        return preferences[TOKEN_CIPHERTEXT_KEY] != null || preferences[TOKEN_IV_KEY] != null
    }

    /**
     * Copies the v0.1 token into the scoped credential slot. The legacy ciphertext is removed
     * only after the scoped write is durable; repeating this function is therefore safe.
     */
    internal suspend fun migrateLegacyToken(accountId: AccountId): Boolean {
        val preferences = dataStore.data.first()
        val encodedCiphertext = preferences[TOKEN_CIPHERTEXT_KEY]
        val encodedIv = preferences[TOKEN_IV_KEY]
        if (encodedCiphertext == null && encodedIv == null) return false
        if (encodedCiphertext == null || encodedIv == null) {
            throw LegacyTokenMigrationException("legacy token ciphertext is incomplete")
        }

        val token = try {
            val ciphertext = decoder.decode(encodedCiphertext)
            val iv = decoder.decode(encodedIv)
            String(legacyCipher.decrypt(ciphertext, iv), Charsets.UTF_8)
        } catch (error: Exception) {
            throw LegacyTokenMigrationException("legacy token ciphertext cannot be decrypted", error)
        }
        save(accountId, token)
        clearLegacyArtifacts()
        return true
    }

    internal suspend fun clearLegacyArtifacts() {
        dataStore.edit { preferences ->
            preferences.remove(TOKEN_CIPHERTEXT_KEY)
            preferences.remove(TOKEN_IV_KEY)
        }
        runCatching { legacyCipher.deleteKey() }
    }

    private suspend fun warnAndClear(accountId: AccountId) {
        Log.w(TAG, "Stored token is undecryptable; clearing it")
        clear(accountId)
    }

    companion object {
        private const val TAG = "TokenStore"
        private val encoder: Base64.Encoder = Base64.getEncoder()
        private val decoder: Base64.Decoder = Base64.getDecoder()

        fun scopedTokenAlias(accountId: AccountId): String = "filex_token_${accountId.value}"
        internal fun tokenCiphertextKey(accountId: AccountId) = stringPreferencesKey("token_ciphertext_${accountId.value}")
        internal fun tokenIvKey(accountId: AccountId) = stringPreferencesKey("token_iv_${accountId.value}")
    }
}
