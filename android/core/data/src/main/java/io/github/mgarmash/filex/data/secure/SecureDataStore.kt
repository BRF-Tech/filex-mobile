package io.github.mgarmash.filex.data.secure

import android.content.Context
import androidx.datastore.preferences.preferencesDataStore

internal val Context.secureDataStore by preferencesDataStore(name = "secure")
