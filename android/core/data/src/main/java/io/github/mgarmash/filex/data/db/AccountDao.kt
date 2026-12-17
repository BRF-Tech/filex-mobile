package io.github.mgarmash.filex.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import io.github.mgarmash.filex.model.AccountId
import kotlinx.coroutines.flow.Flow

@Dao
interface AccountDao {
    @Upsert
    suspend fun upsert(account: AccountRow)

    @Query("SELECT * FROM accounts WHERE id = :accountId")
    suspend fun get(accountId: AccountId): AccountRow?

    @Query("SELECT * FROM accounts WHERE server_url = :serverUrl AND user_id = :userId")
    suspend fun getByServerAndUser(serverUrl: String, userId: Long): AccountRow?

    @Query("SELECT * FROM accounts ORDER BY last_used_at DESC, created_at ASC")
    fun observeAll(): Flow<List<AccountRow>>

    @Query("SELECT COUNT(*) FROM accounts")
    suspend fun count(): Long

    @Query("DELETE FROM accounts WHERE id = :accountId")
    suspend fun delete(accountId: AccountId)

    @Query(
        """
        SELECT
            (SELECT COUNT(*) FROM push_registrations WHERE account_id = :accountId) +
            (SELECT COUNT(*) FROM remote_entries WHERE account_id = :accountId) +
            (SELECT COUNT(*) FROM folder_fetches WHERE account_id = :accountId) +
            (SELECT COUNT(*) FROM pins WHERE account_id = :accountId) +
            (SELECT COUNT(*) FROM baseline WHERE account_id = :accountId) +
            (SELECT COUNT(*) FROM sync_issues WHERE account_id = :accountId) +
            (SELECT COUNT(*) FROM transfers WHERE account_id = :accountId) +
            (SELECT COUNT(*) FROM upload_bookmarks WHERE account_id = :accountId) +
            (SELECT COUNT(*) FROM shares_cache WHERE account_id = :accountId) +
            (SELECT COUNT(*) FROM notif_state WHERE account_id = :accountId) +
            (SELECT COUNT(*) FROM shown_notifications WHERE account_id = :accountId)
        """,
    )
    suspend fun countOwnedRows(accountId: AccountId): Long
}
