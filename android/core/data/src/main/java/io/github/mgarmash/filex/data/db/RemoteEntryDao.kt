package io.github.mgarmash.filex.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import io.github.mgarmash.filex.model.AccountId
import kotlinx.coroutines.flow.Flow

@Dao
abstract class RemoteEntryDao {
    @Query(
        """
        SELECT * FROM remote_entries
        WHERE account_id = :accountId AND parent = :parent
        ORDER BY CASE WHEN type = 'DIR' THEN 0 ELSE 1 END, name COLLATE NOCASE ASC, path ASC
        """,
    )
    abstract fun observeChildren(accountId: AccountId, parent: String): Flow<List<RemoteEntryRow>>

    @Transaction
    open suspend fun replaceChildren(
        accountId: AccountId,
        parent: String,
        rows: List<RemoteEntryRow>,
        fetchedAt: Long,
        readOnly: Boolean = false,
    ) {
        deleteChildren(accountId, parent)
        insertAll(rows.map { it.copy(accountId = accountId) })
        upsertFolderFetch(
            FolderFetchRow(accountId = accountId, parent = parent, fetchedAt = fetchedAt, readOnly = readOnly),
        )
    
    }

    @Query("SELECT * FROM remote_entries WHERE account_id = :accountId AND path = :path")
    abstract suspend fun get(accountId: AccountId, path: String): RemoteEntryRow?

    @Query("SELECT * FROM folder_fetches WHERE account_id = :accountId AND parent = :parent")
    abstract suspend fun getFolderFetch(accountId: AccountId, parent: String): FolderFetchRow?

    @Query("SELECT * FROM folder_fetches WHERE account_id = :accountId AND parent = :parent")
    abstract fun observeFolderFetch(accountId: AccountId, parent: String): Flow<FolderFetchRow?>

    @Query("DELETE FROM remote_entries WHERE account_id = :accountId AND parent = :parent")
    protected abstract suspend fun deleteChildren(accountId: AccountId, parent: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun insertAll(rows: List<RemoteEntryRow>)

    @Upsert
    protected abstract suspend fun upsertFolderFetch(row: FolderFetchRow)

}
