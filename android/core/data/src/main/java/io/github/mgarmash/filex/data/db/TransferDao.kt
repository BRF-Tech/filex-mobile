package io.github.mgarmash.filex.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import io.github.mgarmash.filex.model.AccountId
import kotlinx.coroutines.flow.Flow

@Dao
interface TransferDao {
    @Insert
    suspend fun insert(transfer: TransferRow): Long

    /** Aggregate read-only queue for the device-wide Transfers screen. */
    @Query("SELECT * FROM transfers ORDER BY created_at ASC, id ASC")
    fun observeQueue(): Flow<List<TransferRow>>

    @Query("SELECT * FROM transfers WHERE account_id = :accountId AND id = :id")
    suspend fun get(accountId: AccountId, id: Long): TransferRow?

    @Query("SELECT * FROM transfers WHERE id = :id")
    suspend fun getAnyAccount(id: Long): TransferRow?

    @Query("SELECT * FROM transfers WHERE account_id = :accountId AND state = 'QUEUED' ORDER BY created_at ASC, id ASC LIMIT 1")
    suspend fun nextQueued(accountId: AccountId): TransferRow?

    @Query(
        """
        SELECT * FROM transfers
        WHERE account_id = :accountId
          AND direction = 'DOWN'
          AND state IN ('QUEUED', 'RUNNING')
          AND purpose IN ('USER', 'OPEN', 'SHARE')
        ORDER BY created_at ASC, id ASC
        """,
    )
    suspend fun unfinishedManagedDownloads(accountId: AccountId): List<TransferRow>

    @Query("UPDATE transfers SET bytes_done = :bytesDone, updated_at = :updatedAt WHERE account_id = :accountId AND id = :id")
    suspend fun updateProgress(accountId: AccountId, id: Long, bytesDone: Long, updatedAt: Long)

    @Query(
        """
        UPDATE transfers
        SET state = :state,
            bytes_done = :bytesDone,
            error = :error,
            updated_at = :updatedAt
        WHERE account_id = :accountId AND id = :id AND state IN ('QUEUED', 'RUNNING')
        """,
    )
    suspend fun updateState(accountId: AccountId, id: Long, state: TransferState, bytesDone: Long, error: String?, updatedAt: Long): Int

    @Query("UPDATE transfers SET work_id = :workId, updated_at = :updatedAt WHERE account_id = :accountId AND id = :id")
    suspend fun attachWork(accountId: AccountId, id: Long, workId: String?, updatedAt: Long)

    @Query("UPDATE transfers SET local_uri = :localUri, bytes_done = 0, updated_at = :updatedAt WHERE account_id = :accountId AND id = :id")
    suspend fun resetManagedDownloadTarget(accountId: AccountId, id: Long, localUri: String, updatedAt: Long)

    @Query("DELETE FROM transfers WHERE account_id = :accountId AND id = :id")
    suspend fun delete(accountId: AccountId, id: Long)

    @Query("DELETE FROM transfers WHERE account_id = :accountId AND state IN ('DONE', 'FAILED', 'CANCELLED')")
    suspend fun clearFinished(accountId: AccountId)

    @Query("UPDATE transfers SET state = 'QUEUED', error = NULL, updated_at = :updatedAt WHERE account_id = :accountId AND id = :id AND state IN ('FAILED', 'CANCELLED')")
    suspend fun requeueFinished(accountId: AccountId, id: Long, updatedAt: Long): Int

    @Query("UPDATE transfers SET state = 'CANCELLED', updated_at = :updatedAt WHERE account_id = :accountId AND id = :id AND state IN ('QUEUED', 'RUNNING')")
    suspend fun markCancelled(accountId: AccountId, id: Long, updatedAt: Long): Int

    @Query("UPDATE transfers SET state = 'QUEUED', updated_at = :updatedAt WHERE account_id = :accountId AND id = :id AND state = 'RUNNING'")
    suspend fun requeueRunning(accountId: AccountId, id: Long, updatedAt: Long): Int

    @Query("UPDATE transfers SET size = :size, remote_sig = :remoteSig, updated_at = :updatedAt WHERE account_id = :accountId AND id = :id")
    suspend fun updateRemoteMetadata(accountId: AccountId, id: Long, size: Long, remoteSig: String?, updatedAt: Long)

}
