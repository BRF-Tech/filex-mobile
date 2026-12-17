package io.github.mgarmash.filex.data.db

import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import io.github.mgarmash.filex.sync.SyncIssueKind
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AccountIsolationDaoTest {
    private lateinit var db: FilexDatabase
    private val otherAccount = AccountId("00000000-0000-4000-8000-000000000002")

    @Before
    fun setUp() = runTest {
        db = newTestDatabase(RuntimeEnvironment.getApplication())
        db.accountDao().upsert(accountRow(otherAccount, userId = 8L))
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun identicalPinAndBrowsePathsAreFilteredByAccount() = runTest {
        val legacyPinId = db.pinDao().insert(pinRow(LEGACY_ACCOUNT_ID, "Files://docs"))
        val otherPinId = db.pinDao().insert(pinRow(otherAccount, "Files://docs"))
        assertNotEquals(legacyPinId, otherPinId)

        assertEquals(legacyPinId, db.pinDao().getByPath(LEGACY_ACCOUNT_ID, "Files://docs")?.id)
        assertEquals(otherPinId, db.pinDao().getByPath(otherAccount, "Files://docs")?.id)
        assertNull(db.pinDao().get(LEGACY_ACCOUNT_ID, otherPinId))
        assertNull(db.pinDao().get(otherAccount, legacyPinId))

        val legacyEntry = remoteEntryRow(LEGACY_ACCOUNT_ID, "Files://docs/a.txt", nodeId = 101L)
        val otherEntry = remoteEntryRow(otherAccount, "Files://docs/a.txt", nodeId = 202L)
        db.remoteEntryDao().replaceChildren(LEGACY_ACCOUNT_ID, "Files://docs", listOf(legacyEntry), fetchedAt = 10L)
        db.remoteEntryDao().replaceChildren(otherAccount, "Files://docs", listOf(otherEntry), fetchedAt = 20L)

        assertEquals(101L, db.remoteEntryDao().get(LEGACY_ACCOUNT_ID, "Files://docs/a.txt")?.nodeId)
        assertEquals(202L, db.remoteEntryDao().get(otherAccount, "Files://docs/a.txt")?.nodeId)
        assertEquals(10L, db.remoteEntryDao().getFolderFetch(LEGACY_ACCOUNT_ID, "Files://docs")?.fetchedAt)
        assertEquals(20L, db.remoteEntryDao().getFolderFetch(otherAccount, "Files://docs")?.fetchedAt)

        db.remoteEntryDao().replaceChildren(LEGACY_ACCOUNT_ID, "Files://docs", emptyList(), fetchedAt = 30L)
        assertNull(db.remoteEntryDao().get(LEGACY_ACCOUNT_ID, "Files://docs/a.txt"))
        assertEquals(202L, db.remoteEntryDao().get(otherAccount, "Files://docs/a.txt")?.nodeId)
    }

    @Test
    fun serverLocalShareBookmarkAndNotificationIdsAreFilteredByAccount() = runTest {
        db.shareDao().upsertAll(
            listOf(
                shareRow(LEGACY_ACCOUNT_ID, id = 51L, token = "legacy-token"),
                shareRow(otherAccount, id = 51L, token = "other-token"),
            ),
        )
        assertEquals("legacy-token", db.shareDao().get(LEGACY_ACCOUNT_ID, 51L)?.token)
        assertEquals("other-token", db.shareDao().get(otherAccount, 51L)?.token)

        db.shareDao().replaceAll(otherAccount, listOf(shareRow(otherAccount, id = 52L, token = "replacement")))
        assertEquals("legacy-token", db.shareDao().get(LEGACY_ACCOUNT_ID, 51L)?.token)
        assertNull(db.shareDao().get(otherAccount, 51L))
        assertEquals("replacement", db.shareDao().get(otherAccount, 52L)?.token)

        db.uploadBookmarkDao().save(bookmarkRow(LEGACY_ACCOUNT_ID, key = "same-digest", uploadId = "legacy-upload"))
        db.uploadBookmarkDao().save(bookmarkRow(otherAccount, key = "same-digest", uploadId = "other-upload"))
        assertEquals("legacy-upload", db.uploadBookmarkDao().find(LEGACY_ACCOUNT_ID, "same-digest")?.uploadId)
        assertEquals("other-upload", db.uploadBookmarkDao().find(otherAccount, "same-digest")?.uploadId)
        db.uploadBookmarkDao().delete(otherAccount, "same-digest")
        assertEquals("legacy-upload", db.uploadBookmarkDao().find(LEGACY_ACCOUNT_ID, "same-digest")?.uploadId)
        assertNull(db.uploadBookmarkDao().find(otherAccount, "same-digest"))

        db.notifStateDao().save(NotifStateRow(LEGACY_ACCOUNT_ID, lastSeenId = 70L, lastPollAt = 700L))
        db.notifStateDao().save(NotifStateRow(otherAccount, lastSeenId = 30L, lastPollAt = 300L))
        assertEquals(70L, db.notifStateDao().get(LEGACY_ACCOUNT_ID)?.lastSeenId)
        assertEquals(30L, db.notifStateDao().get(otherAccount)?.lastSeenId)

        assertTrue(db.shownNotificationDao().insertIfAbsent(ShownNotificationRow(LEGACY_ACCOUNT_ID, 77L, 10L)) >= 0L)
        assertTrue(db.shownNotificationDao().insertIfAbsent(ShownNotificationRow(otherAccount, 77L, 20L)) >= 0L)
        assertTrue(db.shownNotificationDao().exists(LEGACY_ACCOUNT_ID, 77L))
        assertTrue(db.shownNotificationDao().exists(otherAccount, 77L))
        db.shownNotificationDao().pruneOlderThan(LEGACY_ACCOUNT_ID, before = 11L)
        assertFalse(db.shownNotificationDao().exists(LEGACY_ACCOUNT_ID, 77L))
        assertTrue(db.shownNotificationDao().exists(otherAccount, 77L))
    }

    @Test
    fun deletingOneAccountCascadesOnlyItsOwnedRows() = runTest {
        val legacyPinId = db.pinDao().insert(pinRow(LEGACY_ACCOUNT_ID, "Files://docs"))
        val otherPinId = db.pinDao().insert(pinRow(otherAccount, "Files://docs"))
        db.baselineDao().replaceAll(LEGACY_ACCOUNT_ID, legacyPinId, listOf(baselineRow(LEGACY_ACCOUNT_ID, legacyPinId)))
        db.baselineDao().replaceAll(otherAccount, otherPinId, listOf(baselineRow(otherAccount, otherPinId)))
        db.syncIssueDao().insert(issueRow(LEGACY_ACCOUNT_ID, legacyPinId))
        db.syncIssueDao().insert(issueRow(otherAccount, otherPinId))
        db.transferDao().insert(transferRow(LEGACY_ACCOUNT_ID, "Files://docs/a.txt"))
        db.transferDao().insert(transferRow(otherAccount, "Files://docs/a.txt"))
        db.uploadBookmarkDao().save(bookmarkRow(LEGACY_ACCOUNT_ID, "key", "legacy-upload"))
        db.uploadBookmarkDao().save(bookmarkRow(otherAccount, "key", "other-upload"))
        db.shareDao().upsertAll(listOf(shareRow(LEGACY_ACCOUNT_ID, 51L, "legacy"), shareRow(otherAccount, 51L, "other")))
        db.notifStateDao().save(NotifStateRow(LEGACY_ACCOUNT_ID, 1L, 1L))
        db.notifStateDao().save(NotifStateRow(otherAccount, 1L, 1L))
        db.shownNotificationDao().insertIfAbsent(ShownNotificationRow(LEGACY_ACCOUNT_ID, 77L, 1L))
        db.shownNotificationDao().insertIfAbsent(ShownNotificationRow(otherAccount, 77L, 1L))
        db.remoteEntryDao().replaceChildren(
            LEGACY_ACCOUNT_ID,
            "Files://docs",
            listOf(remoteEntryRow(LEGACY_ACCOUNT_ID, "Files://docs/a.txt", nodeId = 101L)),
            fetchedAt = 10L,
        )
        db.remoteEntryDao().replaceChildren(
            otherAccount,
            "Files://docs",
            listOf(remoteEntryRow(otherAccount, "Files://docs/a.txt", nodeId = 202L)),
            fetchedAt = 20L,
        )
        db.pushRegistrationDao().upsert(pushRow(LEGACY_ACCOUNT_ID, "default"))
        db.pushRegistrationDao().upsert(pushRow(otherAccount, "acct-other"))

        db.accountDao().delete(otherAccount)

        assertEquals(1L, db.accountDao().count())
        assertEquals(101L, db.remoteEntryDao().get(LEGACY_ACCOUNT_ID, "Files://docs/a.txt")?.nodeId)
        assertEquals(10L, db.remoteEntryDao().getFolderFetch(LEGACY_ACCOUNT_ID, "Files://docs")?.fetchedAt)
        assertEquals("default", db.pushRegistrationDao().get(LEGACY_ACCOUNT_ID)?.upInstance)
        assertNull(db.remoteEntryDao().get(otherAccount, "Files://docs/a.txt"))
        assertNull(db.remoteEntryDao().getFolderFetch(otherAccount, "Files://docs"))
        assertNull(db.pushRegistrationDao().get(otherAccount))
        assertEquals(1L, db.baselineDao().count(LEGACY_ACCOUNT_ID, legacyPinId))
        assertEquals(1L, db.syncIssueDao().count(LEGACY_ACCOUNT_ID, legacyPinId))
        assertEquals(1L, db.shareDao().count(LEGACY_ACCOUNT_ID))
        assertEquals(1L, db.uploadBookmarkDao().count(LEGACY_ACCOUNT_ID))
        assertTrue(db.shownNotificationDao().exists(LEGACY_ACCOUNT_ID, 77L))
        assertEquals(0L, db.baselineDao().count(otherAccount, otherPinId))
        assertEquals(0L, db.syncIssueDao().count(otherAccount, otherPinId))
        assertEquals(0L, db.shareDao().count(otherAccount))
        assertEquals(0L, db.uploadBookmarkDao().count(otherAccount))
        assertFalse(db.shownNotificationDao().exists(otherAccount, 77L))
        assertEquals(0L, db.accountDao().countOwnedRows(otherAccount))
        assertEquals(11L, db.accountDao().countOwnedRows(LEGACY_ACCOUNT_ID))
    }

    private fun accountRow(accountId: AccountId, userId: Long): AccountRow = AccountRow(
        id = accountId,
        serverUrl = "https://server-$userId.example",
        userId = userId,
        email = "user$userId@example.com",
        username = "user$userId",
        locale = null,
        displayName = null,
        serverInfoJson = null,
        serverInfoFetchedAt = null,
        createdAt = 1L,
        lastUsedAt = 1L,
    )

    private fun pinRow(accountId: AccountId, path: String): PinRow = PinRow(
        accountId = accountId,
        remotePath = path,
        kind = PinKind.DIR,
        createdAt = 1L,
    )

    private fun remoteEntryRow(accountId: AccountId, path: String, nodeId: Long): RemoteEntryRow = RemoteEntryRow(
        accountId = accountId,
        path = path,
        parent = path.substringBeforeLast('/'),
        name = path.substringAfterLast('/'),
        type = EntryType.FILE,
        size = 1L,
        lastModified = 1L,
        nodeId = nodeId,
        mime = null,
        thumbUrl = null,
        fetchedAt = 1L,
    )

    private fun baselineRow(accountId: AccountId, pinId: Long): BaselineRow = BaselineRow(
        accountId = accountId,
        pinId = pinId,
        rel = "a.txt",
        localSig = "1:1",
        remoteSig = "1:1",
        isDir = false,
    )

    private fun issueRow(accountId: AccountId, pinId: Long): SyncIssueRow = SyncIssueRow(
        accountId = accountId,
        pinId = pinId,
        rel = "a.txt",
        kind = SyncIssueKind.FAILED,
        detail = "failed",
        createdAt = 1L,
    )

    private fun transferRow(accountId: AccountId, path: String): TransferRow = TransferRow(
        accountId = accountId,
        direction = TransferDirection.DOWN,
        remotePath = path,
        localUri = "/cache/a.txt",
        displayName = "a.txt",
        size = 1L,
        bytesDone = 0L,
        state = TransferState.QUEUED,
        error = null,
        createdAt = 1L,
        updatedAt = 1L,
        workId = null,
        purpose = TransferPurpose.OPEN,
    )

    private fun bookmarkRow(accountId: AccountId, key: String, uploadId: String): UploadBookmarkRow = UploadBookmarkRow(
        accountId = accountId,
        key = key,
        uploadId = uploadId,
        remote = "Files://docs/a.txt",
        localPath = "/tmp/a.txt",
        size = 1L,
        mtime = 1L,
        chunkSize = 1L,
        offset = 0L,
        hash = "hash",
        createdAt = 1L,
    )

    private fun pushRow(accountId: AccountId, instance: String): PushRegistrationRow = PushRegistrationRow(
        accountId = accountId,
        enabled = true,
        distributor = "distributor",
        endpointHash = "hash",
        deviceId = 42L,
        registeredAt = 1L,
        reauthRequired = false,
        upInstance = instance,
    )

    private fun shareRow(accountId: AccountId, id: Long, token: String): ShareCacheRow = ShareCacheRow(
        accountId = accountId,
        id = id,
        token = token,
        url = "https://s/$token",
        remotePath = "Files://docs/a.txt",
        hasPin = false,
        expiresAt = null,
        maxDownloads = null,
        downloadCount = 0,
        state = ShareCacheState.ACTIVE,
        createdAt = 1L,
    )
}
