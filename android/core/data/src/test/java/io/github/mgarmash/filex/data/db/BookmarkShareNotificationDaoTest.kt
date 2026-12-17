package io.github.mgarmash.filex.data.db

import org.robolectric.RuntimeEnvironment
import app.cash.turbine.test
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BookmarkShareNotificationDaoTest {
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
    fun uploadBookmarksRoundTripAndDelete() = runTest {
        val dao = db.uploadBookmarkDao()
        val bookmark = UploadBookmarkRow(
        accountId = TEST_ACCOUNT_ID,
            key = "key-1",
            uploadId = "upload-1",
            remote = "a://file.bin",
            localPath = "/tmp/file.bin",
            size = 100L,
            mtime = 200L,
            chunkSize = 8L * 1024 * 1024,
            offset = 64L,
            hash = "sha256:abc",
            createdAt = 300L,
        )

        dao.save(bookmark)
        assertEquals(bookmark, dao.find(TEST_ACCOUNT_ID, "key-1"))
        assertEquals(1L, dao.count(TEST_ACCOUNT_ID))

        dao.save(bookmark.copy(offset = 80L))
        assertEquals(80L, dao.find(TEST_ACCOUNT_ID, "key-1")?.offset)

        dao.delete(TEST_ACCOUNT_ID, "key-1")
        assertNull(dao.find(TEST_ACCOUNT_ID, "key-1"))
        assertEquals(0L, dao.count(TEST_ACCOUNT_ID))
    }

    @Test
    fun sharesCanBeReplacedObservedFetchedAndDeleted() = runTest {
        val dao = db.shareDao()
        val older = ShareCacheRow(accountId = TEST_ACCOUNT_ID, id = 2L, token = "token2", url = "https://s/2", remotePath = "a://b", hasPin = false, expiresAt = null, maxDownloads = null, downloadCount = 0, state = ShareCacheState.ACTIVE, createdAt = 20L)
        val newer = ShareCacheRow(accountId = TEST_ACCOUNT_ID, id = 1L, token = "token1", url = "https://s/1", remotePath = "a://a", hasPin = true, expiresAt = 100L, maxDownloads = 3, downloadCount = 1, state = ShareCacheState.EXPIRED, createdAt = 10L)
        dao.upsertAll(listOf(older, newer))
        assertEquals(2L, dao.count(TEST_ACCOUNT_ID))
        assertEquals(newer, dao.get(TEST_ACCOUNT_ID, 1L))

        dao.observeMine(TEST_ACCOUNT_ID).test {
            assertEquals(listOf(older, newer), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }

        dao.replaceAll(TEST_ACCOUNT_ID, listOf(newer.copy(state = ShareCacheState.REVOKED)))
        assertEquals(1L, dao.count(TEST_ACCOUNT_ID))
        assertEquals(ShareCacheState.REVOKED, dao.get(TEST_ACCOUNT_ID, 1L)?.state)

        dao.delete(TEST_ACCOUNT_ID, 1L)
        assertEquals(0L, dao.count(TEST_ACCOUNT_ID))
        dao.upsertAll(listOf(older))
        dao.deleteAll(TEST_ACCOUNT_ID)
        assertEquals(0L, dao.count(TEST_ACCOUNT_ID))
    }

    @Test
    fun notificationStateSavesUpdatesAndClears() = runTest {
        val dao = db.notifStateDao()
        assertNull(dao.get(TEST_ACCOUNT_ID))

        dao.save(NotifStateRow(accountId = TEST_ACCOUNT_ID, lastSeenId = 10L, lastPollAt = 20L))
        assertEquals(NotifStateRow(accountId = TEST_ACCOUNT_ID, lastSeenId = 10L, lastPollAt = 20L), dao.get(TEST_ACCOUNT_ID))

        dao.update(TEST_ACCOUNT_ID, lastSeenId = 11L, lastPollAt = 21L)
        assertEquals(NotifStateRow(accountId = TEST_ACCOUNT_ID, lastSeenId = 11L, lastPollAt = 21L), dao.get(TEST_ACCOUNT_ID))

        dao.clear(TEST_ACCOUNT_ID)
        assertNull(dao.get(TEST_ACCOUNT_ID))
    }

    @Test
    fun shownNotificationsInsertOrIgnoreAndPruneOlderThanCutoff() = runTest {
        val dao = db.shownNotificationDao()
        assertTrue(dao.insertIfAbsent(ShownNotificationRow(accountId = TEST_ACCOUNT_ID, id = 1L, shownAt = 100L)) >= 0L)
        assertEquals(-1L, dao.insertIfAbsent(ShownNotificationRow(accountId = TEST_ACCOUNT_ID, id = 1L, shownAt = 200L)))
        dao.insertIfAbsent(ShownNotificationRow(accountId = TEST_ACCOUNT_ID, id = 2L, shownAt = 300L))
        dao.insertIfAbsent(ShownNotificationRow(accountId = TEST_ACCOUNT_ID, id = 3L, shownAt = 400L))

        assertTrue(dao.exists(TEST_ACCOUNT_ID, 1L))
        assertFalse(dao.exists(TEST_ACCOUNT_ID, 99L))
        assertEquals(3L, dao.count(TEST_ACCOUNT_ID))

        assertEquals(1, dao.pruneOlderThan(TEST_ACCOUNT_ID, 300L))
        assertFalse(dao.exists(TEST_ACCOUNT_ID, 1L))
        assertTrue(dao.exists(TEST_ACCOUNT_ID, 2L))
        assertEquals(2L, dao.count(TEST_ACCOUNT_ID))
    }
}
