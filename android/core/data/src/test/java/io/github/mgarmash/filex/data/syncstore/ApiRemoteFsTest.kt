package io.github.mgarmash.filex.data.syncstore

import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.api.upload.UploadBookmark
import io.github.mgarmash.filex.api.upload.UploadBookmarkStore
import io.github.mgarmash.filex.api.upload.Uploader
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.AuthFailure
import io.github.mgarmash.filex.sync.RemoteRootMissing
import io.github.mgarmash.filex.sync.RemoteUnavailable
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApiRemoteFsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var tiny: TinyFilexServer
    private lateinit var client: FilexClient
    private lateinit var bookmarks: InMemoryUploadBookmarkStore
    private lateinit var adapter: ApiRemoteFs

    @Before
    fun setUp() {
        tiny = TinyFilexServer()
        tiny.start()
        client = FilexClient(
            FilexClient.Config(
                baseUrl = tiny.url(),
                tokenProvider = { "api-token" },
                userAgent = "filex-android/test (Android test)",
                okHttp = OkHttpClient(),
            ),
        )
        bookmarks = InMemoryUploadBookmarkStore()
        adapter = ApiRemoteFs(client, uploader(), bookmarks)
    }

    @After
    fun tearDown() {
        tiny.shutdown()
    }

    @Test
    fun walkListsNestedTreeBreadthFirstWithAtMostFourListingsInFlight() = runTest {
        tiny.mkdir("Files://root")
        tiny.putFile("Files://root/root.txt", "root", 1_000)
        for (index in 0 until 8) {
            tiny.mkdir("Files://root/d$index")
            tiny.putFile("Files://root/d$index/file.txt", "file-$index", 2_000 + index.toLong())
        }
        tiny.listDelayMillis = 40
        val progress = mutableListOf<Pair<Int, Int>>()

        val snapshot = adapter.walk(RemotePath.parse("Files://root"), concurrency = 4) { dirs, items ->
            progress += dirs to items
        }

        val expected = mutableSetOf("root.txt")
        for (index in 0 until 8) {
            expected += "d$index"
            expected += "d$index/file.txt"
        }
        assertEquals(expected, snapshot.keys)
        assertEquals(0L, snapshot.getValue("d0").size)
        assertTrue(snapshot.getValue("d0").isDir)
        assertEquals("file-0".length.toLong(), snapshot.getValue("d0/file.txt").size)
        assertEquals(2_000L, snapshot.getValue("d0/file.txt").modMillis)
        assertEquals(9 to 17, progress.last())
        assertTrue("listings overlapped", tiny.maxConcurrentListings() > 1)
        assertTrue(
            "at most four listings in flight, got ${tiny.maxConcurrentListings()}",
            tiny.maxConcurrentListings() <= 4,
        )
    }

    @Test
    fun walkFindsFoldersAtAnyDepth() = runTest {
        tiny.putFile("Files://root/a/b/c/deep.txt", "deep", 1_000)
        tiny.putFile("Files://root/a/b/beside.txt", "beside", 1_000)

        val snapshot = adapter.walk(RemotePath.parse("Files://root"), concurrency = 4) { _, _ -> }

        assertEquals(setOf("a", "a/b", "a/b/beside.txt", "a/b/c", "a/b/c/deep.txt"), snapshot.keys)
    }

    @Test
    fun walkMissingRootFailsAsRemoteRootMissing() = runTest {
        try {
            adapter.walk(RemotePath.parse("Files://missing"), concurrency = 4) { _, _ -> }
            fail("expected RemoteRootMissing")
        } catch (_: RemoteRootMissing) {
        }
    }

    @Test
    fun walkSubfolderServerErrorFailsTheWholeWalk() = runTest {
        tiny.mkdir("Files://root/d0")
        tiny.mkdir("Files://root/d1")
        tiny.setListFailure("Files://root/d0", 500)

        try {
            adapter.walk(RemotePath.parse("Files://root"), concurrency = 4) { _, _ -> }
            fail("expected RemoteUnavailable")
        } catch (_: RemoteUnavailable) {
        }
    }

    @Test
    fun walkFilePinListsParentAndKeepsOnlyThatFile() = runTest {
        tiny.putFile("Files://docs/report.txt", "report", 3_000)
        tiny.putFile("Files://docs/other.txt", "other", 4_000)

        val snapshot = adapter.walk(RemotePath.parse("Files://docs/report.txt"), concurrency = 4) { _, _ -> }

        assertEquals(setOf("report.txt"), snapshot.keys)
        assertEquals("report".length.toLong(), snapshot.getValue("report.txt").size)
        assertEquals(3_000L, snapshot.getValue("report.txt").modMillis)
    }

    @Test
    fun uploadSmallFileUsesMultipartAndReturnsServerNode() = runTest {
        tiny.mkdir("Files://docs")
        val local = temp.newFile("small.bin")
        local.writeBytes(ByteArray(10) { it.toByte() })

        val node = adapter.upload(local, RemotePath.parse("Files://docs/small.bin"), expect = "none") {}

        assertNotNull(node)
        assertEquals(10L, node!!.size)
        assertEquals(1, tiny.multipartUploadCount())
        assertEquals(0, tiny.stagedBeginCount())
        assertEquals(10, tiny.fileBytes("Files://docs/small.bin")!!.size)
    }

    @Test
    fun uploadLargeFileUsesStagedProtocolAndDoesNotInventANode() = runTest {
        tiny.mkdir("Files://docs")
        val local = temp.newFile("large.bin")
        local.writeBytes(ByteArray(20) { it.toByte() })

        val node = adapter.upload(local, RemotePath.parse("Files://docs/large.bin"), expect = "none") {}

        assertNull(node)
        assertEquals(0, tiny.multipartUploadCount())
        assertEquals(1, tiny.stagedBeginCount())
        assertEquals(20, tiny.fileBytes("Files://docs/large.bin")!!.size)
    }

    @Test
    fun downloadAppendsAtResumeOffsetAndReportsTotalBytes() = runTest {
        tiny.putFile("Files://docs/file.txt", "abcdef", 5_000)
        val dest = temp.newFile("download.part")
        dest.writeText("ab")
        val progress = mutableListOf<Long>()

        adapter.download(
            path = RemotePath.parse("Files://docs/file.txt"),
            size = 6,
            dest = dest,
            resumeFrom = 2,
            progress = progress::add,
        )

        assertEquals("abcdef", dest.readText())
        assertEquals(6L, progress.last())
    }

    @Test
    fun unauthorizedListingBecomesAuthFailure() = runTest {
        tiny.rejectAuth = true

        try {
            adapter.walk(RemotePath.parse("Files://docs"), concurrency = 4) { _, _ -> }
            fail("expected AuthFailure")
        } catch (_: AuthFailure) {
        }
    }

    private fun uploader(): Uploader = Uploader(
        api = client,
        baseUrl = tiny.url(),
        stagedThreshold = 16,
        sleeper = {},
    )
}

private class InMemoryUploadBookmarkStore : UploadBookmarkStore {
    private val bookmarks = mutableMapOf<String, UploadBookmark>()

    override suspend fun find(key: String): UploadBookmark? = bookmarks[key]

    override suspend fun save(bookmark: UploadBookmark) {
        bookmarks[bookmark.key] = bookmark
    }

    override suspend fun delete(key: String) {
        bookmarks.remove(key)
    }
}
