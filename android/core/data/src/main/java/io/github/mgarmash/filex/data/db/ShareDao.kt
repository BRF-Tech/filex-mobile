package io.github.mgarmash.filex.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.github.mgarmash.filex.model.AccountId
import kotlinx.coroutines.flow.Flow

@Dao
abstract class ShareDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertAll(shares: List<ShareCacheRow>)

    @Transaction
    open suspend fun replaceAll(accountId: AccountId, shares: List<ShareCacheRow>) {
        deleteAll(accountId)
        upsertAll(shares.map { it.copy(accountId = accountId) })
    
    }

    @Query("SELECT * FROM shares_cache WHERE account_id = :accountId ORDER BY created_at DESC, id DESC")
    abstract fun observeMine(accountId: AccountId): Flow<List<ShareCacheRow>>

    @Query("SELECT * FROM shares_cache WHERE account_id = :accountId AND id = :id")
    abstract suspend fun get(accountId: AccountId, id: Long): ShareCacheRow?

    @Query("DELETE FROM shares_cache WHERE account_id = :accountId AND id = :id")
    abstract suspend fun delete(accountId: AccountId, id: Long)

    @Query("DELETE FROM shares_cache WHERE account_id = :accountId")
    abstract suspend fun deleteAll(accountId: AccountId)

    @Query("SELECT COUNT(*) FROM shares_cache WHERE account_id = :accountId")
    abstract suspend fun count(accountId: AccountId): Long

}
