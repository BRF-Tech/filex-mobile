package io.github.mgarmash.filex.data.syncstore

import io.github.mgarmash.filex.data.db.BaselineRow
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.data.db.testPin
import io.github.mgarmash.filex.sync.PinSyncState
import io.github.mgarmash.filex.sync.SyncIssue
import io.github.mgarmash.filex.sync.SyncIssueKind
import io.github.mgarmash.filex.sync.plan.BaselineEntry
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class RoomSyncStateStoreTest {
    private lateinit var db: FilexDatabase
    private lateinit var store: RoomSyncStateStore

    @Before
    fun setUp() {
        db = newTestDatabase(RuntimeEnvironment.getApplication())
        store = RoomSyncStateStore(db, LEGACY_ACCOUNT_ID)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun baselineRoundTripsTwentyThousandRows() = runTest {
        val pinId = db.pinDao().insert(testPin("Files://docs"))
        val baseline = (1..20_000).associate { index ->
            "dir/file-$index.txt" to BaselineEntry(
                local = "local-$index",
                remote = "remote-$index",
                isDir = false,
            )
        }

        val started = System.nanoTime()
        store.saveBaseline(pinId, baseline)
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        val loaded = store.loadBaseline(pinId)

        assertNotNull(loaded)
        assertEquals(20_000, loaded!!.size)
        assertEquals(BaselineEntry("local-1", "remote-1", isDir = false), loaded["dir/file-1.txt"])
        assertEquals(BaselineEntry("local-20000", "remote-20000", isDir = false), loaded["dir/file-20000.txt"])
        assertTrue(db.pinDao().get(LEGACY_ACCOUNT_ID, pinId)!!.hasBaseline)
        assertTrue("20,000-row baseline round trip took ${elapsedMillis}ms to save", elapsedMillis < 3_000)
    }

    @Test
    fun loadBaselineReturnsNullUntilFirstSaveEvenWhenRowsExist() = runTest {
        val pinId = db.pinDao().insert(testPin("Files://docs"))
        db.baselineDao().replaceAll(LEGACY_ACCOUNT_ID, 
            pinId,
            listOf(BaselineRow(accountId = LEGACY_ACCOUNT_ID, pinId = pinId, rel = "orphaned", localSig = "l", remoteSig = "r", isDir = false)),
        )

        assertNull(store.loadBaseline(pinId))

        store.saveBaseline(pinId, emptyMap())

        val loaded = store.loadBaseline(pinId)
        assertNotNull(loaded)
        assertTrue(loaded!!.isEmpty())
        assertEquals(0L, db.baselineDao().count(LEGACY_ACCOUNT_ID, pinId))
    }

    @Test
    fun saveBaselineIsAFullReplace() = runTest {
        val pinId = db.pinDao().insert(testPin("Files://docs"))
        store.saveBaseline(pinId, mapOf("old" to BaselineEntry("l", "r", isDir = false)))

        store.saveBaseline(pinId, mapOf("new" to BaselineEntry("l2", "r2", isDir = true)))

        assertEquals(mapOf("new" to BaselineEntry("l2", "r2", isDir = true)), store.loadBaseline(pinId))
    }

    @Test
    fun pinStateRoundTripsCursorWalkAndHoldFields() = runTest {
        val pinId = db.pinDao().insert(testPin("Files://docs"))

        assertEquals(PinSyncState(), store.loadPinState(pinId))

        val state = PinSyncState(cursor = "cursor-1", lastFullWalkAt = 12_345L, holding = true, heldCount = 7)
        store.savePinState(pinId, state)

        assertEquals(state, store.loadPinState(pinId))
    }

    @Test
    fun replaceIssuesReplacesTheWholeSetForOnePinOnly() = runTest {
        val pinId = db.pinDao().insert(testPin("Files://docs"))
        val otherPinId = db.pinDao().insert(testPin("Files://other"))
        store.replaceIssues(
            pinId,
            listOf(
                SyncIssue("a", SyncIssueKind.CONFLICT_COPY, "copy a", createdAt = 1),
                SyncIssue("b", SyncIssueKind.MIXED, "mixed b", createdAt = 2),
            ),
        )
        store.replaceIssues(
            otherPinId,
            listOf(SyncIssue("other", SyncIssueKind.FAILED, "other failure", createdAt = 3)),
        )

        store.replaceIssues(
            pinId,
            listOf(SyncIssue("c", SyncIssueKind.NAME_TOO_LONG, "long c", createdAt = 4)),
        )

        val rows = db.syncIssueDao().loadForPin(LEGACY_ACCOUNT_ID, pinId)
        assertEquals(1, rows.size)
        assertEquals("c", rows.single().rel)
        assertEquals(SyncIssueKind.NAME_TOO_LONG, rows.single().kind)
        assertEquals("long c", rows.single().detail)
        assertEquals(4L, rows.single().createdAt)
        assertEquals(1L, db.syncIssueDao().count(LEGACY_ACCOUNT_ID, otherPinId))
    }
}
