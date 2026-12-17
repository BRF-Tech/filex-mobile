package io.github.mgarmash.filex.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

@Database(
    entities = [
        AccountRow::class,
        PushRegistrationRow::class,
        RemoteEntryRow::class,
        FolderFetchRow::class,
        PinRow::class,
        BaselineRow::class,
        SyncIssueRow::class,
        TransferRow::class,
        UploadBookmarkRow::class,
        ShareCacheRow::class,
        NotifStateRow::class,
        ShownNotificationRow::class,
        LogEventRow::class,
    ],
    version = 4,
    exportSchema = true,
)
@TypeConverters(DbTypeConverters::class)
abstract class FilexDatabase : RoomDatabase() {
    abstract fun accountDao(): AccountDao
    abstract fun pushRegistrationDao(): PushRegistrationDao
    abstract fun remoteEntryDao(): RemoteEntryDao
    abstract fun pinDao(): PinDao
    abstract fun baselineDao(): BaselineDao
    abstract fun syncIssueDao(): SyncIssueDao
    abstract fun transferDao(): TransferDao
    abstract fun uploadBookmarkDao(): UploadBookmarkDao
    abstract fun shareDao(): ShareDao
    abstract fun notifStateDao(): NotifStateDao
    abstract fun shownNotificationDao(): ShownNotificationDao
    abstract fun logEventDao(): LogEventDao

    companion object {
        const val NAME = "filex.db"

        @Volatile
        private var instance: FilexDatabase? = null

        fun get(context: Context): FilexDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                FilexDatabase::class.java,
                NAME,
            )
                .addMigrations(
                    FilexMigrations.MIGRATION_1_2,
                    FilexMigrations.MIGRATION_2_3,
                    FilexMigrations.MIGRATION_3_4,
                )
                .build().also { instance = it }
        }

        internal fun closeInstance() {
            synchronized(this) {
                instance?.close()
                instance = null
            }
        }
    }
}
