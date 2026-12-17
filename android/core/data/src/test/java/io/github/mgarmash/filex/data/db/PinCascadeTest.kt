package io.github.mgarmash.filex.data.db

import org.robolectric.RuntimeEnvironment
import io.github.mgarmash.filex.sync.SyncIssueKind
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PinCascadeTest {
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
    fun deletingPinCascadesBaselineRowsAndSyncIssues() = runTest {
        val pinId = db.pinDao().insert(testPin("a://docs"))
        db.baselineDao().replaceAll(TEST_ACCOUNT_ID, pinId, listOf(BaselineRow(accountId = TEST_ACCOUNT_ID, pinId = pinId, rel = "file", localSig = "l", remoteSig = "r", isDir = false)))
        db.syncIssueDao().insert(SyncIssueRow(accountId = TEST_ACCOUNT_ID, id = 0, pinId = pinId, rel = "file", kind = SyncIssueKind.FAILED, detail = "failed", createdAt = 1L))

        db.pinDao().deleteById(TEST_ACCOUNT_ID, pinId)

        assertEquals(0L, db.baselineDao().count(TEST_ACCOUNT_ID, pinId))
        assertEquals(0L, db.syncIssueDao().count(TEST_ACCOUNT_ID, pinId))
    }
}
