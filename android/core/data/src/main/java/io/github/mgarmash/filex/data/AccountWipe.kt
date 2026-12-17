package io.github.mgarmash.filex.data

import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.secure.TokenStore
import io.github.mgarmash.filex.model.AccountId
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Deletes exactly one account's credential, mirror, managed view cache and Room row.
 * App-global settings and rows owned by other accounts are deliberately untouched.
 */
class AccountWipe(
    private val database: FilexDatabase,
    private val tokenStore: TokenStore,
    private val filesDir: File,
    private val cacheDir: File,
) {
    suspend fun wipeAccount(accountId: AccountId) = withContext(Dispatchers.IO) {
        tokenStore.clear(accountId)
        File(File(filesDir, "pins"), accountId.value).deleteRecursively()
        File(File(cacheDir, "open"), accountId.value).deleteRecursively()
        database.accountDao().delete(accountId)
    }
}
