package io.github.mgarmash.filex.data.repo

import android.content.Context
import app.cash.turbine.test
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.TransferDirection
import io.github.mgarmash.filex.data.db.TransferPurpose
import io.github.mgarmash.filex.data.db.TransferRow
import io.github.mgarmash.filex.data.db.TransferState
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.data.db.testAccountRow
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.model.RemoteEntry
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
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
class TransferRepositoryTest {
    private lateinit var context: Context
    private lateinit var db: FilexDatabase
    private lateinit var scheduler: RecordingScheduler
    private lateinit var repository: TransferRepository

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = newTestDatabase(context)
        scheduler = RecordingScheduler()
        repository = TransferRepository(context, db, SettingsStore(context), scheduler) { 1_000L }
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun enqueueDownloadCreatesViewCacheRowAndSchedulesWork() = runTest {
        val entry = entry(size = 42, modified = 77)

        val id = repository.enqueueDownload(LEGACY_ACCOUNT_ID, entry, TransferPurpose.OPEN)

        val row = db.transferDao().get(LEGACY_ACCOUNT_ID, id)!!
        assertEquals(TransferDirection.DOWN, row.direction)
        assertEquals(TransferPurpose.OPEN, row.purpose)
        assertEquals(42L, row.size)
        assertEquals("42:77", row.remoteSig)
        assertEquals("text/plain", row.mime)
        assertTrue(row.localUri.contains("/open/"))
        assertEquals(listOf(id), scheduler.enqueued.map { it.first })
        assertEquals("work-$id", row.workId)
    }

    @Test
    fun enqueueShareDownloadUsesManagedViewCache() = runTest {
        val id = repository.enqueueDownload(LEGACY_ACCOUNT_ID, entry(size = 42, modified = 77), TransferPurpose.SHARE)

        val row = db.transferDao().get(LEGACY_ACCOUNT_ID, id)!!
        assertEquals(TransferPurpose.SHARE, row.purpose)
        assertTrue(row.localUri.contains("/open/"))
        assertEquals(listOf(id), scheduler.enqueued.map { it.first })
    }

    @Test
    fun enqueueExplicitExternalDownloadUsesManagedViewCache() = runTest {
        val id = repository.enqueueDownload(LEGACY_ACCOUNT_ID, entry(size = 42, modified = 77), TransferPurpose.OPEN_EXTERNAL)

        val row = db.transferDao().get(LEGACY_ACCOUNT_ID, id)!!
        assertEquals(TransferPurpose.OPEN_EXTERNAL, row.purpose)
        assertTrue(row.localUri.contains("/open/"))
        assertEquals(listOf(id), scheduler.enqueued.map { it.first })
    }

    @Test
    fun identicalDownloadsUseSeparateAccountRowsCachePathsAndWork() = runTest {
        val otherAccount = io.github.mgarmash.filex.model.AccountId("00000000-0000-4000-8000-000000000002")
        db.accountDao().upsert(testAccountRow(otherAccount))

        val firstId = repository.enqueueDownload(LEGACY_ACCOUNT_ID, entry(size = 42, modified = 77), TransferPurpose.OPEN)
        val secondId = repository.enqueueDownload(otherAccount, entry(size = 42, modified = 77), TransferPurpose.OPEN)
        val first = db.transferDao().get(LEGACY_ACCOUNT_ID, firstId)!!
        val second = db.transferDao().get(otherAccount, secondId)!!

        assertEquals(LEGACY_ACCOUNT_ID, first.accountId)
        assertEquals(otherAccount, second.accountId)
        assertTrue(first.localUri.contains("/open/${LEGACY_ACCOUNT_ID.value}/"))
        assertTrue(second.localUri.contains("/open/${otherAccount.value}/"))
        assertTrue(first.localUri != second.localUri)
        assertEquals(listOf(LEGACY_ACCOUNT_ID, otherAccount), scheduler.enqueuedAccounts)
    }

    @Test
    fun observeQueuePutsActiveFirstAndCapsFinishedHistory() = runTest {
        val dao = db.transferDao()
        val activeId = dao.insert(row(1, TransferState.QUEUED, updatedAt = 1))
        repeat(55) { index ->
            dao.insert(row(index + 10L, TransferState.DONE, updatedAt = index + 10L))
        }

        repository.observeQueue().test {
            val rows = awaitItem()
            assertEquals(activeId, rows.first().id)
            assertEquals(51, rows.size)
            assertEquals(64L, rows[1].createdAt)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun cancelKeepsUploadBookmarkAndRetryRequeues() = runTest {
        val dao = db.transferDao()
        val id = dao.insert(row(1, TransferState.RUNNING))
        val bookmarks = RoomUploadBookmarkStore(db.uploadBookmarkDao(), LEGACY_ACCOUNT_ID)
        bookmarks.save(io.github.mgarmash.filex.api.upload.UploadBookmark("k", "u", "r", "l", 1, 2, 3, 0, "h"))

        repository.cancel(LEGACY_ACCOUNT_ID, id)

        assertEquals(TransferState.CANCELLED, dao.get(LEGACY_ACCOUNT_ID, id)?.state)
        assertNotNull(bookmarks.find("k"))
        assertEquals(listOf(id), scheduler.cancelled)

        repository.retry(LEGACY_ACCOUNT_ID, id)
        assertEquals(TransferState.QUEUED, dao.get(LEGACY_ACCOUNT_ID, id)?.state)
        assertNull(dao.get(LEGACY_ACCOUNT_ID, id)?.error)
        assertEquals(listOf(id), scheduler.enqueued.map { it.first })
    }

    @Test
    fun clearFinishedLeavesActiveRows() = runTest {
        val dao = db.transferDao()
        val active = dao.insert(row(1, TransferState.RUNNING))
        val done = dao.insert(row(2, TransferState.DONE))
        val failed = dao.insert(row(3, TransferState.FAILED))

        repository.clearFinished(LEGACY_ACCOUNT_ID)

        assertNotNull(dao.get(LEGACY_ACCOUNT_ID, active))
        assertNull(dao.get(LEGACY_ACCOUNT_ID, done))
        assertNull(dao.get(LEGACY_ACCOUNT_ID, failed))
    }

    @Test
    fun numberedCopyNameUsesSuffixBeforeExtensionAndFitsRemoteNameLimit() {
        assertEquals("report (2).pdf", TransferRepository.numberedCopyName("report.pdf", 2))
        assertEquals("report (3)", TransferRepository.numberedCopyName("report", 3))
        val longStem = "а".repeat(130)
        val name = TransferRepository.numberedCopyName("$longStem.pdf", 99)
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(name.endsWith(" (99).pdf"))
    }

    private fun entry(size: Long, modified: Long): RemoteEntry = RemoteEntry(
        path = RemotePath.parse("Files://docs/report.txt"),
        type = EntryType.FILE,
        size = size,
        lastModified = modified,
        nodeId = 1,
        mimeType = "text/plain",
        thumbUrl = null,
    )

    private fun row(id: Long, state: TransferState, updatedAt: Long = id): TransferRow = TransferRow(
        accountId = LEGACY_ACCOUNT_ID,
        id = 0,
        direction = TransferDirection.DOWN,
        remotePath = "Files://docs/$id.bin",
        localUri = "/tmp/$id.bin",
        displayName = "$id.bin",
        size = 10,
        bytesDone = 0,
        state = state,
        error = if (state == TransferState.FAILED) "error" else null,
        createdAt = id,
        updatedAt = updatedAt,
        workId = null,
        purpose = TransferPurpose.USER,
    )

    private class RecordingScheduler : TransferScheduler {
        val enqueued = mutableListOf<Pair<Long, Boolean>>()
        val enqueuedAccounts = mutableListOf<io.github.mgarmash.filex.model.AccountId>()
        val cancelled = mutableListOf<Long>()
        var cacheSweeps = 0
        override fun enqueueTransfer(accountId: io.github.mgarmash.filex.model.AccountId, id: Long, wifiOnly: Boolean): String {
            enqueued += id to wifiOnly
            enqueuedAccounts += accountId
            return "work-$id"
        }
        override fun cancelTransfer(accountId: io.github.mgarmash.filex.model.AccountId, id: Long) {
            cancelled += id
        }
        override fun enqueueCacheSweep() {
            cacheSweeps++
        }
    }
}
