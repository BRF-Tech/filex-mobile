package io.github.mgarmash.filex.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import io.github.mgarmash.filex.model.AccountId

@Dao
interface NotifStateDao {
    @Upsert
    suspend fun save(state: NotifStateRow)

    @Query("SELECT * FROM notif_state WHERE account_id = :accountId")
    suspend fun get(accountId: AccountId): NotifStateRow?

    @Query("UPDATE notif_state SET last_seen_id = :lastSeenId, last_poll_at = :lastPollAt WHERE account_id = :accountId")
    suspend fun update(accountId: AccountId, lastSeenId: Long, lastPollAt: Long)

    @Query("DELETE FROM notif_state WHERE account_id = :accountId")
    suspend fun clear(accountId: AccountId)

}
