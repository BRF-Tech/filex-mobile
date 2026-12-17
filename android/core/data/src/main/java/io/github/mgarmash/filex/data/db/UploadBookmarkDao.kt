package io.github.mgarmash.filex.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import io.github.mgarmash.filex.model.AccountId

@Dao
interface UploadBookmarkDao {
    @Upsert
    suspend fun save(bookmark: UploadBookmarkRow)

    @Query("SELECT * FROM upload_bookmarks WHERE account_id = :accountId AND `key` = :key")
    suspend fun find(accountId: AccountId, key: String): UploadBookmarkRow?

    @Query("DELETE FROM upload_bookmarks WHERE account_id = :accountId AND `key` = :key")
    suspend fun delete(accountId: AccountId, key: String)

    @Query("SELECT COUNT(*) FROM upload_bookmarks WHERE account_id = :accountId")
    suspend fun count(accountId: AccountId): Long

}
