package io.github.mgarmash.filex.data.integration

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import io.github.mgarmash.filex.data.db.AccountRow
import io.github.mgarmash.filex.data.secure.EncryptedSecret
import io.github.mgarmash.filex.data.secure.SecretCipher
import io.github.mgarmash.filex.data.secure.TokenStore
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.model.AccountId
import java.io.File
import kotlinx.coroutines.CoroutineScope

object PlainIntegrationCipher : SecretCipher {
    override fun encrypt(plaintext: ByteArray) = EncryptedSecret(plaintext, byteArrayOf(1))

    override fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray = ciphertext
}

fun integrationAccountRow(accountId: AccountId, serverUrl: String, userId: Long = 1L): AccountRow = AccountRow(
    id = accountId,
    serverUrl = serverUrl,
    userId = userId,
    email = "admin@local",
    username = "admin",
    locale = null,
    displayName = null,
    serverInfoJson = null,
    serverInfoFetchedAt = null,
    createdAt = 1L,
    lastUsedAt = 1L,
)

fun integrationDataStore(file: File, scope: CoroutineScope): DataStore<Preferences> =
    PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })

fun integrationSettingsStore(file: File, scope: CoroutineScope): SettingsStore =
    SettingsStore(integrationDataStore(file, scope))

fun integrationTokenStore(file: File, scope: CoroutineScope): TokenStore =
    TokenStore(integrationDataStore(file, scope), PlainIntegrationCipher)
