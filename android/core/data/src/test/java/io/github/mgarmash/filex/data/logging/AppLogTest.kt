package io.github.mgarmash.filex.data.logging

import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.LogLevel
import io.github.mgarmash.filex.data.db.newTestDatabase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AppLogTest {
    private lateinit var db: FilexDatabase

    @Before
    fun setUp() {
        db = newTestDatabase(RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun releasePersistsWarningsAndErrorsOnlyAndDoesNotWriteLogcat() = runTest {
        val logcat = mutableListOf<String>()
        val log = AppLog(
            logEventDaoProvider = { db.logEventDao() },
            scope = this,
            debugBuild = false,
            logcatSink = { level, tag, message, _ -> logcat += "$level/$tag/$message" },
        )

        log.i("Sync", "token=secret-info").join()
        log.w("Sync", "failed token=secret-warning").join()

        val rows = db.logEventDao().loadAll()
        assertEquals(1, rows.size)
        assertEquals(LogLevel.WARN, rows[0].level)
        assertFalse(rows[0].message.contains("secret-warning"))
        assertTrue(rows[0].message.contains("token=██"))
        assertTrue(logcat.isEmpty())
    }

    @Test
    fun debugWritesAllLevelsToLogcatAndDatabaseRedacted() = runTest {
        val logcat = mutableListOf<String>()
        val log = AppLog(
            logEventDaoProvider = { db.logEventDao() },
            scope = this,
            debugBuild = true,
            logcatSink = { level, tag, message, _ -> logcat += "$level/$tag/$message" },
        )

        log.d("Http", "Bearer debug-secret-token").join()

        assertEquals(1, logcat.size)
        assertFalse(logcat[0].contains("debug-secret-token"))
        val rows = db.logEventDao().loadAll()
        assertEquals(1, rows.size)
        assertFalse(rows[0].message.contains("debug-secret-token"))
        assertTrue(rows[0].message.contains("Bearer ██"))
    }
}
