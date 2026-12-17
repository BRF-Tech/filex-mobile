package io.github.mgarmash.filex.data.repo

import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.data.db.testAccountRow
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.model.RemoteEntry
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class BrowseRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var database: FilexDatabase
    private lateinit var repository: BrowseRepository
    private var now = 10_000L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        database = newTestDatabase(RuntimeEnvironment.getApplication())
        repository = BrowseRepository(
            remoteEntryDaoProvider = { database.remoteEntryDao() },
            apiProvider = { client() },
            nowMillis = { now },
        )
    }

    @After
    fun tearDown() {
        database.close()
        server.shutdown()
    }

    @Test
    fun refreshReplacesRowsInTheFolderCache() = runTest {
        server.enqueue(json(folderListing(fileJson("old.txt", size = 10L))))
        assertEquals(RefreshResult.Success, repository.refresh(LEGACY_ACCOUNT_ID, "Files://docs"))
        val before = repository.observeFolder(LEGACY_ACCOUNT_ID, "Files://docs").first { it.entries.isNotEmpty() }
        assertEquals(listOf("old.txt"), before.entries.map { it.path.name })
        assertEquals(now, before.fetchedAt)

        now = 20_000L
        server.enqueue(
            json(
                folderListing(
                    fileJson("new.txt", size = 20L),
                    dirJson("sub"),
                ),
            ),
        )
        assertEquals(RefreshResult.Success, repository.refresh(LEGACY_ACCOUNT_ID, "Files://docs"))

        val after = repository.observeFolder(LEGACY_ACCOUNT_ID, "Files://docs").first { state ->
            state.entries.any { it.path.name == "new.txt" }
        }
        assertEquals(listOf("sub", "new.txt"), after.entries.map { it.path.name })
        assertEquals(20L, after.entries.first { it.path.name == "new.txt" }.size)
        assertEquals(now, after.fetchedAt)
    }

    @Test
    fun identicalRemotePathsAreCachedIndependentlyForTwoAccounts() = runTest {
        val otherAccount = io.github.mgarmash.filex.model.AccountId("00000000-0000-4000-8000-000000000002")
        database.accountDao().upsert(testAccountRow(otherAccount, server.url("/").toString()))
        server.enqueue(json(folderListing(fileJson("account-a.txt"))))
        assertEquals(RefreshResult.Success, repository.refresh(LEGACY_ACCOUNT_ID, "Files://docs"))
        server.enqueue(json(folderListing(fileJson("account-b.txt"))))
        assertEquals(RefreshResult.Success, repository.refresh(otherAccount, "Files://docs"))

        val first = repository.observeFolder(LEGACY_ACCOUNT_ID, "Files://docs").first { it.entries.isNotEmpty() }
        val second = repository.observeFolder(otherAccount, "Files://docs").first { it.entries.isNotEmpty() }
        assertEquals(listOf("account-a.txt"), first.entries.map { it.path.name })
        assertEquals(listOf("account-b.txt"), second.entries.map { it.path.name })
    }

    @Test
    fun refreshErrorKeepsTheCachedRows() = runTest {
        server.enqueue(json(folderListing(fileJson("cached.txt"))))
        assertEquals(RefreshResult.Success, repository.refresh(LEGACY_ACCOUNT_ID, "Files://docs"))
        server.enqueue(json("""{"error":"boom"}""").setResponseCode(500))

        val result = repository.refresh(LEGACY_ACCOUNT_ID, "Files://docs")

        assertEquals(RefreshResult.Failure(RefreshError.SERVER), result)
        val state = repository.observeFolder(LEGACY_ACCOUNT_ID, "Files://docs").first { it.refreshError != null }
        assertEquals(RefreshError.SERVER, state.refreshError)
        assertEquals(listOf("cached.txt"), state.entries.map { it.path.name })
        assertTrue(state.hasCache)
    }

    @Test
    fun notFoundRefreshIsExposedInTheFolderState() = runTest {
        server.enqueue(json("""{"error":"directory not found: Files://missing"}""").setResponseCode(404))

        val result = repository.refresh(LEGACY_ACCOUNT_ID, "Files://missing")

        assertEquals(RefreshResult.Failure(RefreshError.NOT_FOUND), result)
        val state = repository.observeFolder(LEGACY_ACCOUNT_ID, "Files://missing").first { it.refreshError != null }
        assertEquals(RefreshError.NOT_FOUND, state.refreshError)
        assertTrue(state.entries.isEmpty())
    }

    @Test
    fun storagesAreCachedInThePseudoParent() = runTest {
        server.enqueue(json("""{"storages":["Files","Archive"],"files":[]}"""))

        assertEquals(RefreshResult.Success, repository.refresh(LEGACY_ACCOUNT_ID, BrowseRepository.STORAGES_PARENT))

        val state = repository.observeFolder(LEGACY_ACCOUNT_ID, BrowseRepository.STORAGES_PARENT).first { it.entries.isNotEmpty() }
        assertEquals(listOf("Archive", "Files"), state.entries.map { it.path.storage })
        assertEquals(listOf("Archive", "Files"), state.entries.map { it.path.name.ifEmpty { it.path.storage } })
        assertTrue(state.entries.all { it.type == EntryType.DIR })
        assertTrue(state.readOnly)
        assertTrue(state.hasCache)
    }

    @Test
    fun createFolderMutatesTheServerThenRefreshesTheParent() = runTest {
        server.enqueue(json("{}"))
        server.enqueue(json(folderListing(dirJson("created"))))

        val result = repository.createFolder(LEGACY_ACCOUNT_ID, "Files://docs", "created")

        assertEquals(RefreshResult.Success, result)
        val mkdir = server.takeRequest()
        assertEquals("POST", mkdir.method)
        assertEquals("/api/files/manager?action=newfolder", mkdir.path)
        assertEquals("""{"path":"Files://docs","name":"created"}""", mkdir.body.readUtf8())
        val refresh = server.takeRequest()
        assertEquals("GET", refresh.method)
        val state = repository.observeFolder(LEGACY_ACCOUNT_ID, "Files://docs").first { it.entries.isNotEmpty() }
        assertEquals(listOf("created"), state.entries.map { it.path.name })
    }

    @Test
    fun deleteMovesTheItemToServerTrashThenRefreshesItsParent() = runTest {
        server.enqueue(json(folderListing(fileJson("gone.txt"))))
        assertEquals(RefreshResult.Success, repository.refresh(LEGACY_ACCOUNT_ID, "Files://docs"))
        server.takeRequest()
        server.enqueue(json("{}"))
        server.enqueue(json(folderListing()))

        val result = repository.delete(LEGACY_ACCOUNT_ID, "Files://docs/gone.txt")

        assertEquals(RefreshResult.Success, result)
        val delete = server.takeRequest()
        assertEquals("POST", delete.method)
        assertEquals("/api/files/manager?action=delete", delete.path)
        assertEquals(
            """{"path":"Files://docs","items":[{"path":"Files://docs/gone.txt"}]}""",
            delete.body.readUtf8(),
        )
        val refresh = server.takeRequest()
        assertEquals("GET", refresh.method)
        val state = repository.observeFolder(LEGACY_ACCOUNT_ID, "Files://docs").first { it.fetchedAt != null && it.entries.isEmpty() }
        assertTrue(state.entries.isEmpty())
    }

    @Test
    fun mappingFiveThousandEntriesToRowsIsFastEnoughForLargeFolders() {
        val parent = "Files://large"
        val entries = (0 until 5_000).map { index ->
            RemoteEntry(
                path = RemotePath.parse("$parent/file-$index.txt"),
                type = EntryType.FILE,
                size = index.toLong(),
                lastModified = 1_700_000_000_000L + index,
                nodeId = index.toLong(),
                mimeType = "text/plain",
                thumbUrl = null,
            )
        }
        entriesToRows(parent, entries, 1L, LEGACY_ACCOUNT_ID)

        val elapsed = measureTimeMillis {
            entriesToRows(parent, entries, 1L, LEGACY_ACCOUNT_ID)
        }

        assertTrue("mapping 5000 entries took ${elapsed}ms", elapsed < 200L)
    }

    private fun client(): FilexClient = FilexClient(
        FilexClient.Config(
            baseUrl = server.url("/").toString(),
            tokenProvider = { "test-token" },
            userAgent = "filex-android-test",
            okHttp = OkHttpClient(),
        ),
    )

    private fun json(body: String): MockResponse =
        MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body)

    private fun folderListing(vararg files: String, readOnly: Boolean = false): String =
        """{"read_only":$readOnly,"files":[${files.joinToString(",")}]}"""

    private fun fileJson(name: String, size: Long = 1L): String =
        """{"path":"Files://docs/$name","basename":"$name","type":"file","size":$size,""" +
            """"last_modified":1700000000000,"id":42,"mime_type":"text/plain"}"""

    private fun dirJson(name: String): String =
        """{"path":"Files://docs/$name","basename":"$name","type":"dir","last_modified":1700000000000}"""
}
