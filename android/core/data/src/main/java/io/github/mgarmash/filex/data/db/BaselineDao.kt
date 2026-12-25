package io.github.mgarmash.filex.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.github.mgarmash.filex.model.AccountId

@Dao
abstract class BaselineDao {
    @Query("SELECT * FROM baseline WHERE account_id = :accountId AND pin_id = :pinId ORDER BY rel ASC")
    abstract suspend fun load(accountId: AccountId, pinId: Long): List<BaselineRow>

    @Query("SELECT * FROM baseline WHERE pin_id = :pinId ORDER BY rel ASC")
    abstract suspend fun loadAnyAccount(pinId: Long): List<BaselineRow>

    @Transaction
    open suspend fun replaceAll(accountId: AccountId, pinId: Long, rows: List<BaselineRow>) {
        deleteForPin(accountId, pinId)
        rows.map { it.copy(accountId = accountId, pinId = pinId) }
            .chunked(INSERT_BATCH_SIZE)
            .forEach { insertBatch(it) }
    }

    @Query("SELECT COUNT(*) FROM baseline WHERE account_id = :accountId AND pin_id = :pinId")
    abstract suspend fun count(accountId: AccountId, pinId: Long): Long

    @Query(
        """
        SELECT * FROM baseline
        WHERE account_id = :accountId
          AND pin_id = :pinId
          AND (:rel = '' OR rel = :rel OR substr(rel, 1, length(:rel) + 1) = :rel || '/')
        ORDER BY rel ASC
        """,
    )
    abstract suspend fun loadSubtree(accountId: AccountId, pinId: Long, rel: String): List<BaselineRow>

    @Query(
        """
        UPDATE baseline
        SET pin_id = :toPinId,
            rel = CASE WHEN :prefix = '' THEN rel ELSE :prefix || '/' || rel END
        WHERE account_id = :accountId AND pin_id = :fromPinId
        """,
    )
    abstract suspend fun rekey(accountId: AccountId, fromPinId: Long, toPinId: Long, prefix: String): Int

    @Query("DELETE FROM baseline WHERE account_id = :accountId AND pin_id = :pinId")
    abstract suspend fun deleteForPin(accountId: AccountId, pinId: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun add(rows: List<BaselineRow>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun insertBatch(rows: List<BaselineRow>)



    private companion object {
        const val INSERT_BATCH_SIZE = 500
    }
}
