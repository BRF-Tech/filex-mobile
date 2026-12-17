package io.github.mgarmash.filex.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import io.github.mgarmash.filex.model.AccountId
import kotlinx.coroutines.flow.Flow

@Dao
interface PushRegistrationDao {
    @Upsert
    suspend fun upsert(registration: PushRegistrationRow)

    @Query("SELECT * FROM push_registrations WHERE account_id = :accountId")
    suspend fun get(accountId: AccountId): PushRegistrationRow?

    @Query("SELECT * FROM push_registrations WHERE account_id = :accountId")
    fun observe(accountId: AccountId): Flow<PushRegistrationRow?>

    @Query("DELETE FROM push_registrations WHERE account_id = :accountId")
    suspend fun delete(accountId: AccountId)
}
