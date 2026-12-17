package io.github.mgarmash.filex.data.repo

import io.github.mgarmash.filex.api.upload.UploadBookmark
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class RoomUploadBookmarkStoreTest {
    private lateinit var db: FilexDatabase
    private lateinit var store: RoomUploadBookmarkStore

    @Before
    fun setUp() {
        db = newTestDatabase(RuntimeEnvironment.getApplication())
        var now = 1_000L
        store = RoomUploadBookmarkStore(db.uploadBookmarkDao(), LEGACY_ACCOUNT_ID) { now }
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun bookmarkRoundTripUpdateAndDelete() = runTest {
        val bookmark = UploadBookmark(
            key = "key",
            id = "upload-1",
            remote = "Files://docs/a.bin",
            localPath = "/tmp/a.bin",
            size = 100,
            mtime = 20,
            chunkSize = 8 * 1024 * 1024,
            offset = 4,
            hash = "sha256:abc",
        )

        store.save(bookmark)
        assertEquals(bookmark, store.find("key"))

        store.save(bookmark.copy(offset = 8))
        assertEquals(8L, store.find("key")?.offset)

        store.delete("key")
        assertNull(store.find("key"))
    }
}
