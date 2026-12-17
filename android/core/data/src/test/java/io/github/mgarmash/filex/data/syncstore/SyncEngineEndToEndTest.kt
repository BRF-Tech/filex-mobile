package io.github.mgarmash.filex.data.syncstore

import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.api.upload.UploadBookmark
import io.github.mgarmash.filex.api.upload.UploadBookmarkStore
import io.github.mgarmash.filex.api.upload.Uploader
import io.github.mgarmash.filex.sync.PinSpec
import io.github.mgarmash.filex.sync.RunMode
import io.github.mgarmash.filex.sync.RunStatus
import io.github.mgarmash.filex.sync.engine.SyncEngine
import io.github.mgarmash.filex.sync.fake.InMemoryStateStore
import io.github.mgarmash.filex.sync.local.JvmLocalFs
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyncEngineEndToEndTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var tiny: TinyFilexServer

    @Before
    fun setUp() {
        tiny = TinyFilexServer()
        tiny.start()
    }

    @After
    fun tearDown() {
        tiny.shutdown()
    }

    @Test
    fun firstRunDownloadsThenIncrementalRunsOnlyFetchChangedFiles() = runTest {
        tiny.putFile("Files://pin/a.txt", "alpha", 1_000)
        tiny.putFile("Files://pin/sub/b.txt", "bravo", 2_000)
        val localRoot = temp.newFolder("pin-root")
        val stateStore = InMemoryStateStore()
        val engine = newEngine(localRoot, stateStore)
        val pin = PinSpec(id = 1, remoteRoot = "Files://pin", isFile = false)

        val first = engine.run(pin, RunMode.MANUAL)

        assertEquals(RunStatus.SUCCESS, first.status)
        assertEquals(2, first.downloaded)
        assertEquals(0, first.failed)
        assertEquals("alpha", File(localRoot, "a.txt").readText())
        assertEquals("bravo", File(localRoot, "sub/b.txt").readText())
        assertEquals(1_000L, File(localRoot, "a.txt").lastModified())
        assertTrue(stateStore.hasBaseline(1))
        assertEquals(2, tiny.downloadCount())

        tiny.setChanged(false)
        val second = engine.run(pin, RunMode.SCHEDULED)

        assertEquals(RunStatus.IN_STEP, second.status)
        assertEquals(0, second.downloaded)
        assertEquals(2, tiny.downloadCount())

        tiny.putFile("Files://pin/a.txt", "alpha-two", 3_000)
        tiny.putFile("Files://pin/c.txt", "charlie", 4_000)
        val third = engine.run(pin, RunMode.SCHEDULED)

        assertEquals(RunStatus.SUCCESS, third.status)
        assertEquals(2, third.downloaded)
        assertEquals(0, third.uploaded)
        assertEquals(0, third.failed)
        assertEquals("alpha-two", File(localRoot, "a.txt").readText())
        assertEquals("charlie", File(localRoot, "c.txt").readText())
        assertEquals("bravo", File(localRoot, "sub/b.txt").readText())
        assertEquals(4, tiny.downloadCount())
    }

    private fun newEngine(localRoot: File, stateStore: InMemoryStateStore): SyncEngine {
        val client = FilexClient(
            FilexClient.Config(
                baseUrl = tiny.url(),
                tokenProvider = { "api-token" },
                userAgent = "filex-android/test (Android test)",
                okHttp = OkHttpClient(),
            ),
        )
        val bookmarks = object : UploadBookmarkStore {
            private val rows = mutableMapOf<String, UploadBookmark>()
            override suspend fun find(key: String): UploadBookmark? = rows[key]
            override suspend fun save(bookmark: UploadBookmark) {
                rows[bookmark.key] = bookmark
            }
            override suspend fun delete(key: String) {
                rows.remove(key)
            }
        }
        val uploader = Uploader(client, tiny.url(), stagedThreshold = 16, sleeper = {})
        val zone = ZoneOffset.UTC
        return SyncEngine(
            remote = ApiRemoteFs(client, uploader, bookmarks),
            local = JvmLocalFs(localRoot),
            store = stateStore,
            clock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), zone),
            zone = zone,
            transfers = 2,
        )
    }
}
