package io.github.mgarmash.filex.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.github.mgarmash.filex.model.AccountId

@Dao
interface ShownNotificationDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(row: ShownNotificationRow): Long

    @Query("SELECT EXISTS(SELECT 1 FROM shown_notifications WHERE account_id = :accountId AND id = :id)")
    suspend fun exists(accountId: AccountId, id: Long): Boolean

    @Query("DELETE FROM shown_notifications WHERE account_id = :accountId AND shown_at < :before")
    suspend fun pruneOlderThan(accountId: AccountId, before: Long): Int

    @Query("SELECT COUNT(*) FROM shown_notifications WHERE account_id = :accountId")
    suspend fun count(accountId: AccountId): Long

}
