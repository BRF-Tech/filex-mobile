package io.github.mgarmash.filex.data.db

import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LogEventDaoTest {
    private lateinit var db: FilexDatabase
    private lateinit var dao: LogEventDao

    @Before
    fun setUp() {
        db = newTestDatabase(RuntimeEnvironment.getApplication())
        dao = db.logEventDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun appendInsertsAndKeepsAtMostNewestTwoThousandRows() = runTest {
        repeat(2_005) { index ->
            dao.insert(LogEventRow(at = index.toLong(), level = LogLevel.INFO, tag = "tag", message = "message-$index"))
        }
        dao.trimToNewest()

        assertEquals(2_000L, dao.count())
        val rows = dao.loadAll()
        assertEquals("message-5", rows.first().message)
        assertEquals("message-2004", rows.last().message)

        dao.append(LogEventRow(at = 3_000L, level = LogLevel.WARN, tag = "tag", message = "newest"))
        assertEquals(2_000L, dao.count())
        assertEquals("newest", dao.loadAll().last().message)
    }
}
