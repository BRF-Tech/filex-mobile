package io.github.mgarmash.filex.data.db

import org.robolectric.RuntimeEnvironment
import app.cash.turbine.test
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PinDaoTest {
    private lateinit var db: FilexDatabase
    private lateinit var dao: PinDao

    @Before
    fun setUp() {
        db = newTestDatabase(RuntimeEnvironment.getApplication())
        dao = db.pinDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun insertObserveGetAndDeletePins() = runTest {
        val firstId = dao.insert(testPin("a://one", createdAt = 2L))
        val secondId = dao.insert(testPin("a://two", kind = PinKind.FILE, createdAt = 1L))

        assertEquals("a://one", dao.get(TEST_ACCOUNT_ID, firstId)?.remotePath)
        assertEquals("a://two", dao.getByPath(TEST_ACCOUNT_ID, "a://two")?.remotePath)
        dao.observeAll().test {
            assertEquals(listOf("a://two", "a://one"), awaitItem().map { it.remotePath })
            cancelAndIgnoreRemainingEvents()
        }

        dao.deleteById(TEST_ACCOUNT_ID, firstId)
        assertNull(dao.get(TEST_ACCOUNT_ID, firstId))
        assertNotNull(dao.get(TEST_ACCOUNT_ID, secondId))
        dao.delete(requireNotNull(dao.get(TEST_ACCOUNT_ID, secondId)))
        assertNull(dao.get(TEST_ACCOUNT_ID, secondId))
    }

    @Test
    fun findCoveringMatchesOnlyExactSlashBoundaryOrStorageRoot() = runTest {
        dao.insert(testPin("a://"))
        dao.insert(testPin("a://x"))
        dao.insert(testPin("a://xy"))
        dao.insert(testPin("b://x"))

        assertEquals("a://x", dao.findCovering(TEST_ACCOUNT_ID, "a://x")?.remotePath)
        assertEquals("a://x", dao.findCovering(TEST_ACCOUNT_ID, "a://x/child")?.remotePath)
        assertEquals("a://xy", dao.findCovering(TEST_ACCOUNT_ID, "a://xy")?.remotePath)
        assertEquals("a://xy", dao.findCovering(TEST_ACCOUNT_ID, "a://xy/child")?.remotePath)
        assertEquals("a://", dao.findCovering(TEST_ACCOUNT_ID, "a://other")?.remotePath)
        assertEquals("a://", dao.findCovering(TEST_ACCOUNT_ID, "a://")?.remotePath)
        assertEquals("b://x", dao.findCovering(TEST_ACCOUNT_ID, "b://x/child")?.remotePath)
        assertNull(dao.findCovering(TEST_ACCOUNT_ID, "c://x"))
    }

    @Test
    fun findInsideFindsStrictDescendantsOnlyAtSlashBoundary() = runTest {
        dao.insert(testPin("a://x"))
        dao.insert(testPin("a://x/y"))
        dao.insert(testPin("a://x/y/z"))
        dao.insert(testPin("a://xy"))
        dao.insert(testPin("a://other"))
        dao.insert(testPin("b://x/y"))

        assertEquals(
            listOf("a://x/y", "a://x/y/z"),
            dao.findInside(TEST_ACCOUNT_ID, "a://x").map { it.remotePath },
        )
        assertEquals(
            listOf("a://x", "a://xy", "a://x/y", "a://x/y/z", "a://other"),
            dao.findInside(TEST_ACCOUNT_ID, "a://").map { it.remotePath },
        )
    }

    @Test
    fun offlineDisabledRowsAreNotCoveringOrAbsorbableSyncRoots() = runTest {
        val parentId = dao.insert(testPin("a://x"))
        val plainChildId = dao.insert(testPin("a://x/plain").copy(offlineEnabled = false))
        val offlineChildId = dao.insert(testPin("a://x/offline"))

        assertEquals(parentId, dao.findCovering(TEST_ACCOUNT_ID, "a://x/plain")?.id)
        assertEquals(offlineChildId, dao.findCovering(TEST_ACCOUNT_ID, "a://x/offline")?.id)
        assertEquals(
            listOf(offlineChildId),
            dao.findInside(TEST_ACCOUNT_ID, "a://x").map { it.id }.filter { it != plainChildId },
        )
    }

    @Test
    fun resetOfflineStateKeepsTheFavoriteButClearsSyncOwnership() = runTest {
        val id = dao.insert(testPin("a://docs"))
        dao.updateStatus(TEST_ACCOUNT_ID, id, PinStatus.ERROR, "io")
        dao.updateRunResult(TEST_ACCOUNT_ID, id, 123L, "run-json")
        dao.updateSyncState(TEST_ACCOUNT_ID, id, "cursor", 456L, holding = true, heldCount = 2)
        dao.updateLocalBytes(TEST_ACCOUNT_ID, id, 99L)
        dao.setHasBaseline(TEST_ACCOUNT_ID, id, true)

        dao.resetOfflineState(TEST_ACCOUNT_ID, id)

        val row = dao.get(TEST_ACCOUNT_ID, id)!!
        assertFalse(row.offlineEnabled)
        assertEquals(PinStatus.IDLE, row.status)
        assertNull(row.statusDetail)
        assertNull(row.lastSuccessAt)
        assertNull(row.lastRunJson)
        assertNull(row.cursor)
        assertNull(row.lastFullWalkAt)
        assertFalse(row.holding)
        assertEquals(0, row.heldCount)
        assertEquals(0L, row.localBytes)
        assertFalse(row.hasBaseline)
    }

    @Test
    fun updateMethodsPersistStatusProgressAndSyncFields() = runTest {
        val id = dao.insert(testPin("a://docs"))

        dao.updateStatus(TEST_ACCOUNT_ID, id, PinStatus.SYNCING, """{"done":3,"total":9}""")
        dao.updateRunResult(TEST_ACCOUNT_ID, id, 123L, """{"planned":9}""")
        dao.updateSyncState(TEST_ACCOUNT_ID, id, "cursor-1", 456L, holding = true, heldCount = 7)
        dao.updateLocalBytes(TEST_ACCOUNT_ID, id, 987L)
        dao.setHasBaseline(TEST_ACCOUNT_ID, id, true)

        dao.get(TEST_ACCOUNT_ID, id)!!.let { pin ->
            assertEquals(PinStatus.SYNCING, pin.status)
            assertEquals("""{"done":3,"total":9}""", pin.statusDetail)
            assertEquals(123L, pin.lastSuccessAt)
            assertEquals("""{"planned":9}""", pin.lastRunJson)
            assertEquals("cursor-1", pin.cursor)
            assertEquals(456L, pin.lastFullWalkAt)
            assertTrue(pin.holding)
            assertEquals(7, pin.heldCount)
            assertEquals(987L, pin.localBytes)
            assertTrue(pin.hasBaseline)
        }

        dao.updateHold(TEST_ACCOUNT_ID, id, holding = false, heldCount = 0)
        dao.get(TEST_ACCOUNT_ID, id)!!.let { pin ->
            assertFalse(pin.holding)
            assertEquals(0, pin.heldCount)
        }
    }
}
