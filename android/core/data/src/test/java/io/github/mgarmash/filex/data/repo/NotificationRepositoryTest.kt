package io.github.mgarmash.filex.data.repo

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.NotifStateRow
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.data.db.testAccountRow
import io.github.mgarmash.filex.data.settings.NotificationCategory
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class NotificationRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var database: FilexDatabase
    private lateinit var settingsStore: SettingsStore
    private lateinit var repository: NotificationRepository
    private var now = 100_000L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        database = newTestDatabase(RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() {
        database.close()
        server.shutdown()
    }

    @Test
    fun categorisationTableMatchesAdr0005() {
        assertEquals(NotificationCategory.INCOMING_FILES, NotificationRepository.categoryForEvent("drop.received"))
        assertEquals(NotificationCategory.COMMENTS, NotificationRepository.categoryForEvent("comment.added"))
        assertEquals(NotificationCategory.PROBLEMS, NotificationRepository.categoryForEvent("file.upload_failed"))
        assertEquals(NotificationCategory.PROBLEMS, NotificationRepository.categoryForEvent("file.infected"))
        assertEquals(NotificationCategory.SHARES, NotificationRepository.categoryForEvent("share.created"))
        assertEquals(NotificationCategory.MY_FILE_ACTIVITY, NotificationRepository.categoryForEvent("file.uploaded"))
        assertEquals(NotificationCategory.MY_FILE_ACTIVITY, NotificationRepository.categoryForEvent("file.updated"))
        assertEquals(NotificationCategory.MY_FILE_ACTIVITY, NotificationRepository.categoryForEvent("file.moved"))
        assertEquals(NotificationCategory.MY_FILE_ACTIVITY, NotificationRepository.categoryForEvent("file.trashed"))
        assertEquals(NotificationCategory.MY_FILE_ACTIVITY, NotificationRepository.categoryForEvent("file.deleted"))
        assertEquals(NotificationCategory.SERVER, NotificationRepository.categoryForEvent("update_available"))
    }

    @Test
    fun unknownEventIsServer() {
        assertEquals(NotificationCategory.SERVER, NotificationRepository.categoryForEvent("plugin.invented_event"))
    }

    @Test
    fun initialBaselineUsesNewestRowAndReplaysNothing() = runTest {
        newRepository(backgroundScope)
        server.enqueue(json(page(notification(id = 99, event = "drop.received"), total = 120)))

        val shown = repository.poll(LEGACY_ACCOUNT_ID)

        assertTrue(shown.isEmpty())
        assertEquals(99L, database.notifStateDao().get(LEGACY_ACCOUNT_ID)?.lastSeenId)
        val request = server.takeRequest()
        assertEquals("/api/notifications?unread=false&limit=1&offset=0", request.path)
    }

    @Test
    fun pollFiltersDisabledCategoriesAndMyFileActivityByDefault() = runTest {
        newRepository(backgroundScope)
        database.notifStateDao().save(NotifStateRow(accountId = LEGACY_ACCOUNT_ID, lastSeenId = 10L, lastPollAt = 0L))
        server.enqueue(
            json(
                page(
                    notification(id = 11, event = "drop.received", title = "drop"),
                    notification(id = 12, event = "share.created", title = "share"),
                    notification(id = 13, event = "file.uploaded", title = "mine"),
                    notification(id = 14, event = "update_available", title = "server"),
                ),
            ),
        )

        val shown = repository.poll(LEGACY_ACCOUNT_ID)

        assertEquals(listOf(11L, 14L), shown.map { it.row.id })
        assertEquals(
            listOf(NotificationCategory.INCOMING_FILES, NotificationCategory.SERVER),
            shown.map { it.category },
        )
    }

    @Test
    fun enabledDisabledCategoryIsShown() = runTest {
        newRepository(backgroundScope)
        settingsStore.setNotificationCategories(setOf(NotificationCategory.SHARES))
        database.notifStateDao().save(NotifStateRow(accountId = LEGACY_ACCOUNT_ID, lastSeenId = 10L, lastPollAt = 0L))
        server.enqueue(json(page(notification(id = 11, event = "share.created"))))

        val shown = repository.poll(LEGACY_ACCOUNT_ID)

        assertEquals(listOf(NotificationCategory.SHARES), shown.map { it.category })
    }

    @Test
    fun dedupeAcrossTwoPolls() = runTest {
        newRepository(backgroundScope)
        database.notifStateDao().save(NotifStateRow(accountId = LEGACY_ACCOUNT_ID, lastSeenId = 0L, lastPollAt = 0L))
        server.enqueue(json(page(notification(id = 1, event = "drop.received"))))
        val first = repository.poll(LEGACY_ACCOUNT_ID)
        server.enqueue(json(page(notification(id = 1, event = "drop.received"), notification(id = 2, event = "comment.added"))))
        val second = repository.poll(LEGACY_ACCOUNT_ID)

        assertEquals(listOf(1L), first.map { it.row.id })
        assertEquals(listOf(2L), second.map { it.row.id })
        assertTrue(database.shownNotificationDao().exists(LEGACY_ACCOUNT_ID, 1L))
        assertTrue(database.shownNotificationDao().exists(LEGACY_ACCOUNT_ID, 2L))
    }

    @Test
    fun shownNotificationsAreDedupedEvenWhenLastSeenMovesBackInAnotherCopy() = runTest {
        newRepository(backgroundScope)
        database.notifStateDao().save(NotifStateRow(accountId = LEGACY_ACCOUNT_ID, lastSeenId = 0L, lastPollAt = 0L))
        database.shownNotificationDao().insertIfAbsent(
            io.github.mgarmash.filex.data.db.ShownNotificationRow(accountId = LEGACY_ACCOUNT_ID, id = 7L, shownAt = 1L),
        )
        server.enqueue(json(page(notification(id = 7, event = "drop.received"))))

        val shown = repository.poll(LEGACY_ACCOUNT_ID)

        assertTrue(shown.isEmpty())
    }

    @Test
    fun lastSeenIdIsMonotonic() = runTest {
        newRepository(backgroundScope)
        database.notifStateDao().save(NotifStateRow(accountId = LEGACY_ACCOUNT_ID, lastSeenId = 0L, lastPollAt = 0L))
        server.enqueue(json(page(notification(id = 10, event = "drop.received"))))
        repository.poll(LEGACY_ACCOUNT_ID)
        server.enqueue(json(page(notification(id = 5, event = "drop.received"))))

        repository.poll(LEGACY_ACCOUNT_ID)

        assertEquals(10L, database.notifStateDao().get(LEGACY_ACCOUNT_ID)?.lastSeenId)
    }

    @Test
    fun bellPagesAndMarkAllRead() = runTest {
        newRepository(backgroundScope)
        server.enqueue(json(page(notification(id = 3, event = "drop.received", read = false), total = 2)))
        repository.refreshBell(LEGACY_ACCOUNT_ID)
        assertEquals(1, repository.observeBell(LEGACY_ACCOUNT_ID).first().items.size)
        assertTrue(repository.observeBell(LEGACY_ACCOUNT_ID).first().canLoadMore)
        assertEquals("/api/notifications?unread=false&limit=50&offset=0", server.takeRequest().path)

        server.enqueue(json(page(notification(id = 2, event = "comment.added", read = true), total = 2)))
        repository.loadMoreBell(LEGACY_ACCOUNT_ID)
        assertEquals(listOf(3L, 2L), repository.observeBell(LEGACY_ACCOUNT_ID).first().items.map { it.id })
        assertEquals("/api/notifications?unread=false&limit=50&offset=1", server.takeRequest().path)

        server.enqueue(json("{}"))
        repository.markAllRead(LEGACY_ACCOUNT_ID)
        assertFalse(repository.observeBell(LEGACY_ACCOUNT_ID).first().items.any { it.readAt == null })
        assertEquals(0, repository.unreadCount(LEGACY_ACCOUNT_ID).first())
    }

    @Test
    fun pollDedupeAndLastSeenAreIndependentForIdenticalServerNotificationIds() = runTest {
        val otherAccount = io.github.mgarmash.filex.model.AccountId("00000000-0000-4000-8000-000000000002")
        database.accountDao().upsert(testAccountRow(otherAccount, server.url("/").toString()))
        newRepository(backgroundScope)
        database.notifStateDao().save(NotifStateRow(accountId = LEGACY_ACCOUNT_ID, lastSeenId = 0L, lastPollAt = 0L))
        database.notifStateDao().save(NotifStateRow(accountId = otherAccount, lastSeenId = 0L, lastPollAt = 0L))
        server.enqueue(json(page(notification(id = 1, event = "drop.received"))))
        val first = repository.poll(LEGACY_ACCOUNT_ID)
        server.enqueue(json(page(notification(id = 1, event = "drop.received"))))
        val second = repository.poll(otherAccount)

        assertEquals(listOf(1L), first.map { it.row.id })
        assertEquals(listOf(1L), second.map { it.row.id })
        assertEquals(1L, database.notifStateDao().get(LEGACY_ACCOUNT_ID)?.lastSeenId)
        assertEquals(1L, database.notifStateDao().get(otherAccount)?.lastSeenId)
        assertTrue(database.shownNotificationDao().exists(LEGACY_ACCOUNT_ID, 1L))
        assertTrue(database.shownNotificationDao().exists(otherAccount, 1L))
    }

    @Test
    fun bellAndUnreadStateAreIsolatedByAccount() = runTest {
        val otherAccount = io.github.mgarmash.filex.model.AccountId("00000000-0000-4000-8000-000000000002")
        newRepository(backgroundScope)
        server.enqueue(json(page(notification(id = 3, event = "drop.received"), total = 1)))
        repository.refreshBell(LEGACY_ACCOUNT_ID)
        server.enqueue(json(page(notification(id = 8, event = "comment.added"), total = 1)))
        repository.refreshBell(otherAccount)

        assertEquals(listOf(3L), repository.observeBell(LEGACY_ACCOUNT_ID).first().items.map { it.id })
        assertEquals(listOf(8L), repository.observeBell(otherAccount).first().items.map { it.id })

        server.enqueue(json("""{"count":4}"""))
        assertTrue(repository.refreshUnreadCount(LEGACY_ACCOUNT_ID))
        server.enqueue(json("""{"count":1}"""))
        assertTrue(repository.refreshUnreadCount(otherAccount))

        assertEquals(4, repository.unreadCount(LEGACY_ACCOUNT_ID).first())
        assertEquals(1, repository.unreadCount(otherAccount).first())
    }

    @Test
    fun duplicateBellIdMarkReadIsIsolatedByAccount() = runTest {
        val otherAccount = io.github.mgarmash.filex.model.AccountId("00000000-0000-4000-8000-000000000002")
        database.accountDao().upsert(testAccountRow(otherAccount, server.url("/").toString()))
        newRepository(backgroundScope)
        server.enqueue(json(page(notification(id = 42, event = "drop.received", read = false), total = 1)))
        repository.refreshBell(LEGACY_ACCOUNT_ID)
        server.enqueue(json(page(notification(id = 42, event = "drop.received", read = false), total = 1)))
        repository.refreshBell(otherAccount)
        server.takeRequest()
        server.takeRequest()
        server.enqueue(json("{}"))

        repository.markRead(LEGACY_ACCOUNT_ID, 42L)

        assertTrue(repository.observeBell(LEGACY_ACCOUNT_ID).first().items.single { it.id == 42L }.readAt != null)
        assertTrue(repository.observeBell(otherAccount).first().items.single { it.id == 42L }.readAt == null)
        assertEquals("/api/notifications/42/read", server.takeRequest().path)
    }

    private fun newRepository(scope: CoroutineScope) {
        val file = File(temporaryFolder.root, "settings-${System.nanoTime()}.preferences_pb")
        settingsStore = SettingsStore(testDataStore(file, scope))
        repository = NotificationRepository(
            notifStateDaoProvider = { database.notifStateDao() },
            shownNotificationDaoProvider = { database.shownNotificationDao() },
            settingsStore = settingsStore,
            apiProvider = { client() },
            nowMillis = { now },
        )
    }

    private fun testDataStore(file: File, scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file },
        )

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

    private fun page(vararg items: String, total: Int = items.size): String =
        """{"items":[${items.joinToString(",")}],"total":$total,"limit":50,"offset":0}"""

    private fun notification(id: Long, event: String, title: String = "title $id", read: Boolean = false): String =
        """{"id":$id,"event":"$event","severity":"info","title":"$title","body":"body $id",""" +
            """"target":{"kind":"none"},"opens":false,"created_at":"2026-01-01T00:00:00Z"""" +
            if (read) ""","read_at":"2026-01-01T01:00:00Z"}""" else "}"
}
