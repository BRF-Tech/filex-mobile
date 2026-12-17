package io.github.mgarmash.filex.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.secure.AndroidKeyStoreSecretCipher
import io.github.mgarmash.filex.data.secure.secureDataStore
import io.github.mgarmash.filex.data.settings.settingsDataStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object Wipe {
    suspend fun wipeAll(context: Context) {
        val appContext = context.applicationContext
        FilexDatabase.closeInstance()
        appContext.secureDataStore.edit { it.clear() }
        appContext.settingsDataStore.edit { it.clear() }
        runCatching { AndroidKeyStoreSecretCipher().deleteKey() }
        withContext(Dispatchers.IO) {
            appContext.deleteDatabase(FilexDatabase.NAME)
            File(appContext.filesDir, "pins").deleteRecursively()
            appContext.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }
}
