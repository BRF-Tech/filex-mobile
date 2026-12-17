package io.github.mgarmash.filex.data.db

import org.robolectric.RuntimeEnvironment
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BaselineDaoTest {
    private lateinit var db: FilexDatabase
    private lateinit var pins: PinDao
    private lateinit var dao: BaselineDao

    @Before
    fun setUp() {
        db = newTestDatabase(RuntimeEnvironment.getApplication())
        pins = db.pinDao()
        dao = db.baselineDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun replaceAllLoadsTwentyThousandRowsInBatchesUnderFiveSeconds() = runTest {
        val pinId = pins.insert(testPin("a://docs"))
        val rows = (1..20_000).map { index ->
            BaselineRow(
        accountId = TEST_ACCOUNT_ID,
                pinId = pinId,
                rel = "dir/file-$index.txt",
                localSig = "local-$index",
                remoteSig = "remote-$index",
                isDir = false,
            )
        }

        val started = System.nanoTime()
        dao.replaceAll(TEST_ACCOUNT_ID, pinId, rows)
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertEquals(20_000L, dao.count(TEST_ACCOUNT_ID, pinId))
        assertEquals(rows.first(), dao.load(TEST_ACCOUNT_ID, pinId).first())
        assertTrue("20,000-row baseline replace took ${elapsedMillis}ms", elapsedMillis < 5_000)
    }

    @Test
    fun replaceAllReplacesExistingRowsAndDeleteForPinClearsThem() = runTest {
        val pinId = pins.insert(testPin("a://docs"))
        val otherPinId = pins.insert(testPin("a://other"))
        dao.replaceAll(TEST_ACCOUNT_ID, pinId, listOf(BaselineRow(accountId = TEST_ACCOUNT_ID, pinId = pinId, rel = "old", localSig = "l", remoteSig = "r", isDir = false)))
        dao.replaceAll(TEST_ACCOUNT_ID, otherPinId, listOf(BaselineRow(accountId = TEST_ACCOUNT_ID, pinId = otherPinId, rel = "other", localSig = "l", remoteSig = "r", isDir = false)))

        dao.replaceAll(TEST_ACCOUNT_ID, pinId, listOf(BaselineRow(accountId = TEST_ACCOUNT_ID, pinId = pinId, rel = "new", localSig = "l2", remoteSig = "r2", isDir = true)))

        assertEquals(listOf("new"), dao.load(TEST_ACCOUNT_ID, pinId).map { it.rel })
        assertEquals(listOf("other"), dao.load(TEST_ACCOUNT_ID, otherPinId).map { it.rel })

        dao.deleteForPin(TEST_ACCOUNT_ID, pinId)
        assertEquals(0L, dao.count(TEST_ACCOUNT_ID, pinId))
        assertEquals(1L, dao.count(TEST_ACCOUNT_ID, otherPinId))
    }

    @Test
    fun rekeyMovesRowsToNewPinWithPrefix() = runTest {
        val parentPinId = pins.insert(testPin("a://parent"))
        val childPinId = pins.insert(testPin("a://parent/child"))
        dao.replaceAll(TEST_ACCOUNT_ID, 
            childPinId,
            listOf(
                BaselineRow(accountId = TEST_ACCOUNT_ID, pinId = childPinId, rel = "one.txt", localSig = "l1", remoteSig = "r1", isDir = false),
                BaselineRow(accountId = TEST_ACCOUNT_ID, pinId = childPinId, rel = "dir/two.txt", localSig = "l2", remoteSig = "r2", isDir = false),
            ),
        )

        assertEquals(2, dao.rekey(TEST_ACCOUNT_ID, childPinId, parentPinId, "child"))

        assertEquals(0L, dao.count(TEST_ACCOUNT_ID, childPinId))
        assertEquals(
            listOf("child/dir/two.txt", "child/one.txt"),
            dao.load(TEST_ACCOUNT_ID, parentPinId).map { it.rel },
        )
        assertTrue(dao.load(TEST_ACCOUNT_ID, parentPinId).all { it.pinId == parentPinId })
    }
}
