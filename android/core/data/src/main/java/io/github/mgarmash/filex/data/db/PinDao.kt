package io.github.mgarmash.filex.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import io.github.mgarmash.filex.model.AccountId
import kotlinx.coroutines.flow.Flow

@Dao
interface PinDao {
    @Insert
    suspend fun insert(pin: PinRow): Long

    @Delete
    suspend fun delete(pin: PinRow)

    @Query("DELETE FROM pins WHERE account_id = :accountId AND id = :pinId")
    suspend fun deleteById(accountId: AccountId, pinId: Long)

    /** Aggregate read-only query for UI surfaces that intentionally span accounts. */
    @Query("SELECT * FROM pins ORDER BY created_at ASC, id ASC")
    fun observeAll(): Flow<List<PinRow>>

    @Query("SELECT * FROM pins WHERE account_id = :accountId ORDER BY created_at ASC, id ASC")
    fun observeForAccount(accountId: AccountId): Flow<List<PinRow>>

    @Query("SELECT * FROM pins WHERE account_id = :accountId AND id = :pinId")
    suspend fun get(accountId: AccountId, pinId: Long): PinRow?

    @Query("SELECT * FROM pins WHERE account_id = :accountId AND id = :pinId")
    fun observeById(accountId: AccountId, pinId: Long): Flow<PinRow?>

    @Query("SELECT * FROM pins WHERE id = :pinId")
    fun observeByIdAnyAccount(pinId: Long): Flow<PinRow?>

    @Query("SELECT * FROM pins WHERE id = :pinId")
    suspend fun getByIdAnyAccount(pinId: Long): PinRow?

    @Query("SELECT * FROM pins WHERE account_id = :accountId AND remote_path = :path")
    suspend fun getByPath(accountId: AccountId, path: String): PinRow?

    @Query(
        """
        SELECT * FROM pins
        WHERE account_id = :accountId
          AND offline_enabled = 1
          AND substr(:path, 1, length(remote_path)) = remote_path
          AND (
            length(:path) = length(remote_path)
            OR substr(remote_path, length(remote_path), 1) = '/'
            OR substr(:path, length(remote_path) + 1, 1) = '/'
          )
        ORDER BY length(remote_path) DESC, id DESC
        LIMIT 1
        """,
    )
    suspend fun findCovering(accountId: AccountId, path: String): PinRow?

    @Query(
        """
        SELECT * FROM pins
        WHERE account_id = :accountId
          AND offline_enabled = 1
          AND remote_path != :prefix
          AND substr(remote_path, 1, length(:prefix)) = :prefix
          AND (
            substr(:prefix, length(:prefix), 1) = '/'
            OR substr(remote_path, length(:prefix) + 1, 1) = '/'
          )
        ORDER BY length(remote_path) ASC, id ASC
        """,
    )
    suspend fun findInside(accountId: AccountId, prefix: String): List<PinRow>

    @Query("UPDATE pins SET status = :status, status_detail = :statusDetail WHERE account_id = :accountId AND id = :pinId")
    suspend fun updateStatus(accountId: AccountId, pinId: Long, status: PinStatus, statusDetail: String?)

    @Query("UPDATE pins SET last_success_at = :lastSuccessAt, last_run_json = :lastRunJson WHERE account_id = :accountId AND id = :pinId")
    suspend fun updateRunResult(accountId: AccountId, pinId: Long, lastSuccessAt: Long?, lastRunJson: String?)

    @Query(
        """
        UPDATE pins
        SET cursor = :cursor,
            last_full_walk_at = :lastFullWalkAt,
            holding = :holding,
            held_count = :heldCount
        WHERE account_id = :accountId AND id = :pinId
        """,
    )
    suspend fun updateSyncState(
        accountId: AccountId,
        pinId: Long,
        cursor: String?,
        lastFullWalkAt: Long?,
        holding: Boolean,
        heldCount: Int,
    )

    @Query("UPDATE pins SET holding = :holding, held_count = :heldCount WHERE account_id = :accountId AND id = :pinId")
    suspend fun updateHold(accountId: AccountId, pinId: Long, holding: Boolean, heldCount: Int)

    @Query("UPDATE pins SET local_bytes = :localBytes WHERE account_id = :accountId AND id = :pinId")
    suspend fun updateLocalBytes(accountId: AccountId, pinId: Long, localBytes: Long)

    @Query("UPDATE pins SET has_baseline = :hasBaseline WHERE account_id = :accountId AND id = :pinId")
    suspend fun setHasBaseline(accountId: AccountId, pinId: Long, hasBaseline: Boolean)

    @Query("UPDATE pins SET offline_enabled = :offlineEnabled WHERE account_id = :accountId AND id = :pinId")
    suspend fun setOfflineEnabled(accountId: AccountId, pinId: Long, offlineEnabled: Boolean)

    @Query(
        """
        UPDATE pins
        SET offline_enabled = 0,
            status = 'IDLE',
            status_detail = NULL,
            last_success_at = NULL,
            last_run_json = NULL,
            cursor = NULL,
            last_full_walk_at = NULL,
            holding = 0,
            held_count = 0,
            local_bytes = 0,
            has_baseline = 0
        WHERE account_id = :accountId AND id = :pinId
        """,
    )
    suspend fun resetOfflineState(accountId: AccountId, pinId: Long)

}
