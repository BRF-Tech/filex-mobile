package io.github.mgarmash.filex.data.repo

import io.github.mgarmash.filex.api.BellNotification
import io.github.mgarmash.filex.api.FilexApi
import io.github.mgarmash.filex.data.db.NotifStateDao
import io.github.mgarmash.filex.data.db.NotifStateRow
import io.github.mgarmash.filex.data.db.ShownNotificationDao
import io.github.mgarmash.filex.data.db.ShownNotificationRow
import io.github.mgarmash.filex.data.settings.NotificationCategory
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.model.AccountId
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class CategorizedNotification(
    val accountId: AccountId,
    val row: BellNotification,
    val category: NotificationCategory,
)

data class BellState(
    val items: List<BellNotification> = emptyList(),
    val total: Long = 0,
    val refreshing: Boolean = false,
    val loadingMore: Boolean = false,
    val error: Boolean = false,
) {
    val loaded: Boolean
        get() = items.isNotEmpty() || total > 0 || error

    val canLoadMore: Boolean
        get() = items.size < total && !loadingMore && !refreshing
}

class NotificationRepository(
    private val notifStateDaoProvider: () -> NotifStateDao,
    private val shownNotificationDaoProvider: () -> ShownNotificationDao,
    private val settingsStore: SettingsStore,
    private val apiProvider: suspend (AccountId) -> FilexApi?,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val pollMutexes = ConcurrentHashMap<AccountId, Mutex>()
    private val bellMutex = Mutex()

    private val bellStates = MutableStateFlow<Map<AccountId, BellState>>(emptyMap())
    private val unreadCounts = MutableStateFlow<Map<AccountId, Int>>(emptyMap())

    fun observeBell(accountId: AccountId) = bellStates
        .map { states -> states[accountId] ?: BellState() }
        .distinctUntilChanged()

    fun unreadCount(accountId: AccountId) = unreadCounts
        .map { counts -> counts[accountId] }
        .distinctUntilChanged()

    fun observeUnreadCounts(): Flow<Map<AccountId, Int>> = unreadCounts

    suspend fun setSignInBaseline(accountId: AccountId, api: FilexApi) = withContext(workDispatcher) {
        pollMutex(accountId).withLock {
            saveBaselineLocked(accountId, api)
        }
    }

    suspend fun poll(accountId: AccountId): List<CategorizedNotification> = withContext(workDispatcher) {
        pollMutex(accountId).withLock {
            val api = apiProvider(accountId) ?: return@withLock emptyList()
            val stateDao = notifStateDaoProvider()
            val state = stateDao.get(accountId)
            if (state == null) {
                saveBaselineLocked(accountId, api)
                return@withLock emptyList()
            }

            val page = api.notifications(unreadOnly = true, limit = POLL_LIMIT, offset = 0)
            val shownDao = shownNotificationDaoProvider()
            val enabled = settingsStore.notificationCategories.first()
            val now = nowMillis()
            val unseen = page.items
                .filter { it.id > state.lastSeenId }
                .filter { !shownDao.exists(accountId, it.id) }
            val toShow = unseen
                .map { row -> CategorizedNotification(accountId, row, categoryForEvent(row.event)) }
                .filter { it.category in enabled }

            val newestOnPage = page.items.maxOfOrNull { it.id } ?: state.lastSeenId
            stateDao.save(
                NotifStateRow(
                    accountId = accountId,
                    lastSeenId = maxOf(state.lastSeenId, newestOnPage),
                    lastPollAt = now,
                ),
            )
            toShow.forEach { item ->
                shownDao.insertIfAbsent(ShownNotificationRow(accountId = accountId, id = item.row.id, shownAt = now))
            }
            shownDao.pruneOlderThan(accountId, now - SHOWN_NOTIFICATION_RETENTION_MS)
            setUnreadCount(accountId, page.total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            toShow
        }
    }

    suspend fun refreshBell(accountId: AccountId) {
        bellMutex.withLock {
            updateBell(accountId) { it.copy(refreshing = true, error = false) }
            try {
                val api = apiProvider(accountId) ?: throw IOException("not signed in")
                val page = api.notifications(unreadOnly = false, limit = BELL_PAGE_SIZE, offset = 0)
                setBell(
                    accountId,
                    BellState(
                        items = page.items.distinctBy { it.id },
                        total = page.total,
                        refreshing = false,
                        loadingMore = false,
                        error = false,
                    ),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: IOException) {
                updateBell(accountId) { it.copy(refreshing = false, error = true) }
            }
        }
    }

    suspend fun loadMoreBell(accountId: AccountId) {
        bellMutex.withLock {
            val current = bellStates.value[accountId] ?: BellState()
            if (!current.canLoadMore) return
            updateBell(accountId) { it.copy(loadingMore = true, error = false) }
            try {
                val api = apiProvider(accountId) ?: throw IOException("not signed in")
                val page = api.notifications(
                    unreadOnly = false,
                    limit = BELL_PAGE_SIZE,
                    offset = current.items.size,
                )
                val merged = (current.items + page.items).distinctBy { it.id }
                setBell(
                    accountId,
                    current.copy(
                        items = merged,
                        total = maxOf(current.total, page.total),
                        refreshing = false,
                        loadingMore = false,
                        error = false,
                    ),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: IOException) {
                updateBell(accountId) { it.copy(loadingMore = false, error = true) }
            }
        }
    }

    suspend fun markRead(accountId: AccountId, id: Long) = withContext(workDispatcher) {
        val api = apiProvider(accountId) ?: return@withContext
        api.markRead(id)
        val readAt = Instant.now()
        var wasUnread = false
        updateBell(accountId) { state ->
            state.copy(
                items = state.items.map { item ->
                    if (item.id == id) {
                        wasUnread = wasUnread || item.readAt == null
                        item.copy(readAt = item.readAt ?: readAt)
                    } else {
                        item
                    }
                },
            )
        }
        if (wasUnread) {
            unreadCounts.update { counts ->
                counts[accountId]?.let { counts + (accountId to maxOf(0, it - 1)) } ?: counts
            }
        }
    }

    suspend fun markAllRead(accountId: AccountId) = withContext(workDispatcher) {
        val api = apiProvider(accountId) ?: return@withContext
        api.markAllRead()
        val readAt = Instant.now()
        updateBell(accountId) { state ->
            state.copy(items = state.items.map { it.copy(readAt = it.readAt ?: readAt) })
        }
        setUnreadCount(accountId, 0)
    }

    suspend fun refreshUnreadCount(accountId: AccountId): Boolean {
        return try {
            val api = apiProvider(accountId) ?: return false
            setUnreadCount(accountId, api.unreadCount())
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            false
        }
    }

    private fun pollMutex(accountId: AccountId): Mutex =
        pollMutexes.computeIfAbsent(accountId) { Mutex() }

    private fun setBell(accountId: AccountId, state: BellState) {
        bellStates.update { states -> states + (accountId to state) }
    }

    private fun updateBell(accountId: AccountId, transform: (BellState) -> BellState) {
        bellStates.update { states ->
            states + (accountId to transform(states[accountId] ?: BellState()))
        }
    }

    private fun setUnreadCount(accountId: AccountId, count: Int) {
        unreadCounts.update { counts -> counts + (accountId to count) }
    }

    private suspend fun saveBaselineLocked(accountId: AccountId, api: FilexApi) {
        val page = api.notifications(unreadOnly = false, limit = 1, offset = 0)
        val newest = page.items.maxOfOrNull { it.id } ?: 0L
        val current = notifStateDaoProvider().get(accountId)
        notifStateDaoProvider().save(
            NotifStateRow(
                accountId = accountId,
                lastSeenId = maxOf(current?.lastSeenId ?: 0L, newest),
                lastPollAt = nowMillis(),
            ),
        )
    }

    companion object {
        const val POLL_LIMIT = 50
        const val BELL_PAGE_SIZE = 50
        const val SHOWN_NOTIFICATION_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L

        fun categoryForEvent(event: String): NotificationCategory = when {
            event == "drop.received" -> NotificationCategory.INCOMING_FILES
            event == "comment.added" -> NotificationCategory.COMMENTS
            event == "file.upload_failed" || event == "file.infected" -> NotificationCategory.PROBLEMS
            event == "share.created" -> NotificationCategory.SHARES
            event.startsWith("file.") -> NotificationCategory.MY_FILE_ACTIVITY
            else -> NotificationCategory.SERVER
        }
    }
}
