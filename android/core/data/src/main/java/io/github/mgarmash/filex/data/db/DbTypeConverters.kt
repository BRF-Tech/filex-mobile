package io.github.mgarmash.filex.data.db

import androidx.room.TypeConverter
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.sync.SyncIssueKind

class DbTypeConverters {
    @TypeConverter
    fun accountIdToString(value: AccountId): String = value.value

    @TypeConverter
    fun stringToAccountId(value: String): AccountId = AccountId(value)

    @TypeConverter
    fun remoteEntryTypeToString(value: EntryType): String = value.name

    @TypeConverter
    fun stringToEntryType(value: String): EntryType = EntryType.valueOf(value)

    @TypeConverter
    fun pinKindToString(value: PinKind): String = value.name

    @TypeConverter
    fun stringToPinKind(value: String): PinKind = PinKind.valueOf(value)

    @TypeConverter
    fun pinStatusToString(value: PinStatus): String = value.name

    @TypeConverter
    fun stringToPinStatus(value: String): PinStatus = PinStatus.valueOf(value)

    @TypeConverter
    fun syncIssueKindToString(value: SyncIssueKind): String = value.name

    @TypeConverter
    fun stringToSyncIssueKind(value: String): SyncIssueKind = SyncIssueKind.valueOf(value)

    @TypeConverter
    fun transferDirectionToString(value: TransferDirection): String = value.name

    @TypeConverter
    fun stringToTransferDirection(value: String): TransferDirection = TransferDirection.valueOf(value)

    @TypeConverter
    fun transferStateToString(value: TransferState): String = value.name

    @TypeConverter
    fun stringToTransferState(value: String): TransferState = TransferState.valueOf(value)

    @TypeConverter
    fun transferPurposeToString(value: TransferPurpose): String = value.name

    @TypeConverter
    fun stringToTransferPurpose(value: String): TransferPurpose = TransferPurpose.valueOf(value)

    @TypeConverter
    fun shareCacheStateToString(value: ShareCacheState): String = value.name

    @TypeConverter
    fun stringToShareCacheState(value: String): ShareCacheState = ShareCacheState.valueOf(value)

    @TypeConverter
    fun logLevelToString(value: LogLevel): String = value.name

    @TypeConverter
    fun stringToLogLevel(value: String): LogLevel = LogLevel.valueOf(value)
}
