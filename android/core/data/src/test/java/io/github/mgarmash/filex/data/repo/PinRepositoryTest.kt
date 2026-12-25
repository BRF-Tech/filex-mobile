package io.github.mgarmash.filex.data.repo

import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.PinStatus
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.data.db.testAccountRow
import io.github.mgarmash.filex.data.syncstore.RoomSyncStateStore
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.model.RemoteEntry
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import io.github.mgarmash.filex.sync.plan.BaselineEntry
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PinRepositoryTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var db: FilexDatabase
    private lateinit var filesDir: File
    private lateinit var repository: PinRepository

    @Before
    fun setUp() {
        db = newTestDatabase(RuntimeEnvironment.getApplication())
        filesDir = temporary.newFolder("files")
        repository = PinRepository(
            filesDir = filesDir,
            database = db,
            clock = Clock.fixed(Instant.ofEpochMilli(10_000L), ZoneOffset.UTC),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun pinCoveredByParentIsANoopWithParentMessage() = runTest {
        val parent = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned

        val result = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs/child", EntryType.DIR))

        assertEquals(PinResult.CoveredByParent(parent.pinId, "Files://docs"), result)
        assertEquals(listOf("Files://docs"), repository.observePins(LEGACY_ACCOUNT_ID).first().map { it.remotePath })
    }

    @Test
    fun pinAbsorbsChildrenRekeysBaselineAndKeepsFiles() = runTest {
        val child = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs/child", EntryType.DIR)) as PinResult.Pinned
        val file = File(filesDir, "pins/00000000-0000-4000-8000-000000000001/Files/docs/child/one.txt")
        file.parentFile?.mkdirs()
        file.writeText("one")
        val signature = localSignature(file)
        RoomSyncStateStore(db, LEGACY_ACCOUNT_ID).saveBaseline(
            child.pinId,
            mapOf("one.txt" to BaselineEntry(local = signature, remote = signature, isDir = false)),
        )

        val parent = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned

        assertEquals(1, parent.absorbedPins)
        val absorbedChild = db.pinDao().get(LEGACY_ACCOUNT_ID, child.pinId)
        assertNotNull(absorbedChild)
        assertFalse(absorbedChild!!.offlineEnabled)
        assertEquals(listOf("child", "child/one.txt"), db.baselineDao().load(LEGACY_ACCOUNT_ID, parent.pinId).map { it.rel })
        assertTrue("the first pass uses it", db.pinDao().get(LEGACY_ACCOUNT_ID, parent.pinId)!!.hasBaseline)
        assertFalse(absorbedChild.hasBaseline)
        assertEquals("one", file.readText())
    }

    @Test
    fun aParentWithoutAChildThatWasSyncedStartsFromNothing() = runTest {
        repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs/child", EntryType.DIR)) as PinResult.Pinned

        val parent = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned

        assertEquals(1, parent.absorbedPins)
        assertFalse(db.pinDao().get(LEGACY_ACCOUNT_ID, parent.pinId)!!.hasBaseline)
        assertEquals(0L, db.baselineDao().count(LEGACY_ACCOUNT_ID, parent.pinId))
    }

    /** Files that wait for the person's answer are not sent because their folder was taken into another. */
    @Test
    fun uploadsThatWaitForAnAnswerWaitInTheParentToo() = runTest {
        val child = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs/child", EntryType.DIR)) as PinResult.Pinned
        RoomSyncStateStore(db, LEGACY_ACCOUNT_ID).saveBaseline(child.pinId, emptyMap())
        db.pinDao().updateHold(LEGACY_ACCOUNT_ID, child.pinId, holding = true, heldCount = 120)

        val parent = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned

        val row = db.pinDao().get(LEGACY_ACCOUNT_ID, parent.pinId)!!
        assertTrue(row.holding)
        assertEquals(120, row.heldCount)
    }

    @Test
    fun aChildWhoseFolderIsGoneOnTheServerBringsNoRecord() = runTest {
        val child = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs/child", EntryType.DIR)) as PinResult.Pinned
        RoomSyncStateStore(db, LEGACY_ACCOUNT_ID).saveBaseline(
            child.pinId,
            mapOf("one.txt" to BaselineEntry(local = "3:1", remote = "3:1", isDir = false)),
        )
        db.pinDao().updateStatus(LEGACY_ACCOUNT_ID, child.pinId, PinStatus.REMOTE_MISSING, null)

        val parent = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned

        assertFalse(db.pinDao().get(LEGACY_ACCOUNT_ID, parent.pinId)!!.hasBaseline)
        assertEquals(0L, db.baselineDao().count(LEGACY_ACCOUNT_ID, parent.pinId))
        assertEquals(0L, db.baselineDao().count(LEGACY_ACCOUNT_ID, child.pinId))
    }

    /** ⚠ With an old record over an empty copy the next pass would delete on the server. */
    @Test
    fun aRecordWrittenAfterTheCopyWasLetGoIsNotUsedAgain() = runTest {
        val pinned = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned
        assertEquals(UnpinResult.Removed, repository.disableOffline(LEGACY_ACCOUNT_ID, pinned.pinId, discardLocalChanges = true))
        // A pass that was stopped writes down how far it came.
        RoomSyncStateStore(db, LEGACY_ACCOUNT_ID).saveBaseline(
            pinned.pinId,
            mapOf("a.txt" to BaselineEntry("5:1", "5:1", isDir = false)),
        )

        val again = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned

        assertEquals(pinned.pinId, again.pinId)
        val row = db.pinDao().get(LEGACY_ACCOUNT_ID, again.pinId)!!
        assertTrue(row.offlineEnabled)
        assertEquals(PinStatus.QUEUED, row.status)
        assertFalse(row.hasBaseline)
        assertEquals(0L, db.baselineDao().count(LEGACY_ACCOUNT_ID, again.pinId))
    }

    @Test
    fun identicalRemotePathCanBePinnedIndependentlyByTwoAccounts() = runTest {
        val otherAccount = io.github.mgarmash.filex.model.AccountId("00000000-0000-4000-8000-000000000002")
        db.accountDao().upsert(testAccountRow(otherAccount))

        val first = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned
        val second = repository.pin(otherAccount, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned

        assertEquals(listOf("Files://docs"), repository.observePins(LEGACY_ACCOUNT_ID).first().map { it.remotePath })
        assertEquals(listOf("Files://docs"), repository.observePins(otherAccount).first().map { it.remotePath })
        assertTrue(File(filesDir, "pins/${LEGACY_ACCOUNT_ID.value}/Files/docs").isDirectory)
        assertTrue(File(filesDir, "pins/${otherAccount.value}/Files/docs").isDirectory)
        assertTrue(first.pinId != second.pinId)
    }

    @Test
    fun absorbingAChildPinDoesNotAbsorbTheSamePathInAnotherAccount() = runTest {
        val otherAccount = io.github.mgarmash.filex.model.AccountId("00000000-0000-4000-8000-000000000002")
        db.accountDao().upsert(testAccountRow(otherAccount))
        val legacyChild = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs/child", EntryType.DIR)) as PinResult.Pinned
        val otherChild = repository.pin(otherAccount, entry("Files://docs/child", EntryType.DIR)) as PinResult.Pinned

        val parent = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned

        assertEquals(1, parent.absorbedPins)
        assertNotNull(db.pinDao().get(LEGACY_ACCOUNT_ID, legacyChild.pinId))
        assertFalse(db.pinDao().get(LEGACY_ACCOUNT_ID, legacyChild.pinId)!!.offlineEnabled)
        assertNotNull(db.pinDao().get(otherAccount, otherChild.pinId))
        assertTrue(db.pinDao().get(otherAccount, otherChild.pinId)!!.offlineEnabled)
        assertEquals(listOf("Files://docs/child"), repository.observePins(otherAccount).first().map { it.remotePath })
    }

    @Test
    fun favoriteIsLightweightAndHasNoOfflineStateOrMirror() = runTest {
        val favorited = repository.favorite(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as FavoriteResult.Favorited

        val row = db.pinDao().get(LEGACY_ACCOUNT_ID, favorited.pinId)
        assertNotNull(row)
        assertFalse(row!!.offlineEnabled)
        assertFalse(File(filesDir, "pins/00000000-0000-4000-8000-000000000001/Files/docs").exists())
        assertEquals(Availability.ONLINE, repository.availability(LEGACY_ACCOUNT_ID, "Files://docs").first())
        assertNull(repository.coveringPin(LEGACY_ACCOUNT_ID, "Files://docs"))
    }

    @Test
    fun enablingOfflineKeepsTheFavoriteIdAndCreatesTheMirrorRoot() = runTest {
        val favorited = repository.favorite(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as FavoriteResult.Favorited

        val enabled = repository.enableOffline(LEGACY_ACCOUNT_ID, favorited.pinId) as PinResult.Pinned

        assertEquals(favorited.pinId, enabled.pinId)
        assertEquals(0, enabled.absorbedPins)
        val row = db.pinDao().get(LEGACY_ACCOUNT_ID, favorited.pinId)!!
        assertTrue(row.offlineEnabled)
        assertEquals(PinStatus.QUEUED, row.status)
        assertTrue(File(filesDir, "pins/00000000-0000-4000-8000-000000000001/Files/docs").isDirectory)
    }

    @Test
    fun nestedPlainFavoriteIsAllowedButCannotBecomeADuplicateOfflineRoot() = runTest {
        val parent = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned
        val child = repository.favorite(LEGACY_ACCOUNT_ID, entry("Files://docs/child", EntryType.DIR)) as FavoriteResult.Favorited

        val result = repository.enableOffline(LEGACY_ACCOUNT_ID, child.pinId)

        assertEquals(PinResult.CoveredByParent(parent.pinId, "Files://docs"), result)
        assertFalse(db.pinDao().get(LEGACY_ACCOUNT_ID, child.pinId)!!.offlineEnabled)
    }

    @Test
    fun disablingOfflineKeepsTheFavoriteAndDeletesMirrorAndBaseline() = runTest {
        val pinned = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned
        val root = File(filesDir, "pins/00000000-0000-4000-8000-000000000001/Files/docs")
        val file = File(root, "a.txt")
        file.writeText("alpha")
        val signature = localSignature(file)
        RoomSyncStateStore(db, LEGACY_ACCOUNT_ID).saveBaseline(
            pinned.pinId,
            mapOf("a.txt" to BaselineEntry(signature, signature, isDir = false)),
        )

        val result = repository.disableOffline(LEGACY_ACCOUNT_ID, pinned.pinId, discardLocalChanges = true)

        assertEquals(UnpinResult.Removed, result)
        val row = db.pinDao().get(LEGACY_ACCOUNT_ID, pinned.pinId)
        assertNotNull(row)
        assertFalse(row!!.offlineEnabled)
        assertFalse(root.exists())
        assertEquals(0L, db.baselineDao().count(LEGACY_ACCOUNT_ID, pinned.pinId))
        assertEquals(0L, row.localBytes)
        assertFalse(row.hasBaseline)
    }

    @Test
    fun unpinWithLocalChangesReturnsNeedsDecision() = runTest {
        val pinned = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned
        val changed = File(filesDir, "pins/00000000-0000-4000-8000-000000000001/Files/docs/changed.txt")
        changed.parentFile?.mkdirs()
        changed.writeText("v1")
        val changedSig = localSignature(changed)
        val missingSig = "4:1000"
        RoomSyncStateStore(db, LEGACY_ACCOUNT_ID).saveBaseline(
            pinned.pinId,
            mapOf(
                "changed.txt" to BaselineEntry(changedSig, changedSig, isDir = false),
                "missing.txt" to BaselineEntry(missingSig, missingSig, isDir = false),
            ),
        )
        assertEquals(0, repository.unsent(LEGACY_ACCOUNT_ID, pinned.pinId))
        changed.writeText("v2 is longer")
        assertEquals("what is deleted here is not lost", 1, repository.unsent(LEGACY_ACCOUNT_ID, pinned.pinId))

        val result = repository.unpin(LEGACY_ACCOUNT_ID, pinned.pinId, discardLocalChanges = false)

        assertEquals(UnpinResult.NeedsDecision(uploads = 1, deletes = 1), result)
        assertTrue(db.pinDao().get(LEGACY_ACCOUNT_ID, pinned.pinId) != null)
        assertTrue(changed.exists())
    }

    @Test
    fun unpinDiscardDeletesLocalTreeAndPin() = runTest {
        val pinned = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned
        val root = File(filesDir, "pins/00000000-0000-4000-8000-000000000001/Files/docs")
        File(root, "nested/file.txt").apply {
            parentFile?.mkdirs()
            writeText("content")
        }

        val result = repository.unpin(LEGACY_ACCOUNT_ID, pinned.pinId, discardLocalChanges = true)

        assertEquals(UnpinResult.Removed, result)
        assertNull(db.pinDao().get(LEGACY_ACCOUNT_ID, pinned.pinId))
        assertFalse(root.exists())
    }

    @Test
    fun availabilityReportsOfflinePartialOnlineSyncingAndIssue() = runTest {
        val pinned = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned
        val file = File(filesDir, "pins/00000000-0000-4000-8000-000000000001/Files/docs/a.txt")
        file.parentFile?.mkdirs()
        file.writeText("alpha")
        val signature = localSignature(file)
        RoomSyncStateStore(db, LEGACY_ACCOUNT_ID).saveBaseline(
            pinned.pinId,
            mapOf("a.txt" to BaselineEntry(signature, signature, isDir = false)),
        )
        db.pinDao().updateStatus(LEGACY_ACCOUNT_ID, pinned.pinId, PinStatus.IDLE, null)

        assertEquals(Availability.OFFLINE, repository.availability(LEGACY_ACCOUNT_ID, "Files://docs/a.txt").first())
        assertEquals(Availability.PARTIAL, repository.availability(LEGACY_ACCOUNT_ID, "Files://").first())
        assertEquals(Availability.ONLINE, repository.availability(LEGACY_ACCOUNT_ID, "Files://elsewhere/a.txt").first())

        db.pinDao().updateStatus(LEGACY_ACCOUNT_ID, pinned.pinId, PinStatus.SYNCING, null)
        assertEquals(Availability.SYNCING, repository.availability(LEGACY_ACCOUNT_ID, "Files://docs/a.txt").first())

        db.pinDao().updateStatus(LEGACY_ACCOUNT_ID, pinned.pinId, PinStatus.ERROR, "io")
        assertEquals(Availability.ISSUE, repository.availability(LEGACY_ACCOUNT_ID, "Files://docs/a.txt").first())
    }

    @Test
    fun availabilityTreatsMissingBaselineCopyAsIssue() = runTest {
        val pinned = repository.pin(LEGACY_ACCOUNT_ID, entry("Files://docs", EntryType.DIR)) as PinResult.Pinned
        val signature = "5:1000"
        RoomSyncStateStore(db, LEGACY_ACCOUNT_ID).saveBaseline(
            pinned.pinId,
            mapOf("missing.txt" to BaselineEntry(signature, signature, isDir = false)),
        )
        db.pinDao().updateStatus(LEGACY_ACCOUNT_ID, pinned.pinId, PinStatus.IDLE, null)

        assertEquals(Availability.ISSUE, repository.availability(LEGACY_ACCOUNT_ID, "Files://docs/missing.txt").first())
    }

    private fun entry(path: String, type: EntryType): RemoteEntry = RemoteEntry(
        path = RemotePath.parse(path),
        type = type,
        size = 0L,
        lastModified = 0L,
        nodeId = 0L,
        mimeType = null,
        thumbUrl = null,
    )

    private fun localSignature(file: File): String = "${file.length()}:${file.lastModified()}"
}
