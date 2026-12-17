package io.github.mgarmash.filex.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction

@Dao
abstract class LogEventDao {
    @Transaction
    open suspend fun append(event: LogEventRow): Long {
        val id = insert(event)
        trimToNewest()
        return id
    }

    @Insert
    abstract suspend fun insert(event: LogEventRow): Long

    @Query(
        """
        DELETE FROM log_events
        WHERE id NOT IN (
            SELECT id FROM log_events ORDER BY id DESC LIMIT 2000
        )
        """,
    )
    abstract suspend fun trimToNewest()

    @Query("SELECT COUNT(*) FROM log_events")
    abstract suspend fun count(): Long

    @Query("SELECT * FROM log_events ORDER BY id ASC")
    abstract suspend fun loadAll(): List<LogEventRow>
}
