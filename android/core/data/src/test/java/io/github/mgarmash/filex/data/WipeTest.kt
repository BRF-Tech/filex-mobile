package io.github.mgarmash.filex.data

import androidx.datastore.preferences.core.edit
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.secure.TOKEN_CIPHERTEXT_KEY
import io.github.mgarmash.filex.data.secure.TOKEN_IV_KEY
import io.github.mgarmash.filex.data.secure.secureDataStore
import io.github.mgarmash.filex.data.settings.SettingsStore
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class WipeTest {
    @Test
    fun wipeAllClosesAndDeletesDatabaseDataStoresPinsAndCacheChildren() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val db = FilexDatabase.get(context)
        db.openHelper.writableDatabase
        val databaseFile = context.getDatabasePath(FilexDatabase.NAME)
        val pinsDir = File(context.filesDir, "pins/a/docs")
        pinsDir.mkdirs()
        File(pinsDir, "file.txt").writeText("bytes")
        val cacheFile = File(context.cacheDir, "open-cache-entry")
        cacheFile.writeText("bytes")
        SettingsStore(context).setOnboardingDone(true)
        context.secureDataStore.edit { preferences ->
            preferences[TOKEN_CIPHERTEXT_KEY] = "ciphertext"
            preferences[TOKEN_IV_KEY] = "iv"
        }

        Wipe.wipeAll(context)

        assertFalse(databaseFile.exists())
        assertFalse(File(context.filesDir, "pins").exists())
        assertFalse(cacheFile.exists())
        assertFalse(SettingsStore(context).onboardingDone.first())
        assertNull(context.secureDataStore.data.first()[TOKEN_CIPHERTEXT_KEY])
        assertNull(context.secureDataStore.data.first()[TOKEN_IV_KEY])
        assertTrue(FilexDatabase.get(context) !== db)
    }
}
