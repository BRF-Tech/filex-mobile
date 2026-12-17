package io.github.mgarmash.filex.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.sync.SyncIssueKind

@Entity(
    tableName = "accounts",
    indices = [Index(value = ["server_url", "user_id"], unique = true)],
)
data class AccountRow(
    @PrimaryKey val id: AccountId,
    @ColumnInfo(name = "server_url") val serverUrl: String,
    @ColumnInfo(name = "user_id") val userId: Long,
    val email: String,
    val username: String,
    val locale: String?,
    @ColumnInfo(name = "display_name") val displayName: String?,
    @ColumnInfo(name = "server_info_json") val serverInfoJson: String?,
    @ColumnInfo(name = "server_info_fetched_at") val serverInfoFetchedAt: Long?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "last_used_at") val lastUsedAt: Long,
)

@Entity(
    tableName = "push_registrations",
    foreignKeys = [
        ForeignKey(
            entity = AccountRow::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class PushRegistrationRow(
    @PrimaryKey @ColumnInfo(name = "account_id") val accountId: AccountId,
    val enabled: Boolean,
    val distributor: String?,
    @ColumnInfo(name = "endpoint_hash") val endpointHash: String?,
    @ColumnInfo(name = "device_id") val deviceId: Long?,
    @ColumnInfo(name = "registered_at") val registeredAt: Long?,
    @ColumnInfo(name = "reauth_required") val reauthRequired: Boolean,
    @ColumnInfo(name = "up_instance") val upInstance: String,
)

@Entity(
    tableName = "remote_entries",
    primaryKeys = ["account_id", "path"],
    foreignKeys = [ForeignKey(
            entity = AccountRow::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE,
        )],
    indices = [Index(value = ["account_id", "parent"])],
)
data class RemoteEntryRow(
    @ColumnInfo(name = "account_id") val accountId: AccountId,
    val path: String,
    val parent: String,
    val name: String,
    val type: EntryType,
    val size: Long,
    @ColumnInfo(name = "last_modified") val lastModified: Long,
    @ColumnInfo(name = "node_id") val nodeId: Long,
    val mime: String?,
    @ColumnInfo(name = "thumb_url") val thumbUrl: String?,
    @ColumnInfo(name = "fetched_at") val fetchedAt: Long,
)

@Entity(
    tableName = "folder_fetches",
    primaryKeys = ["account_id", "parent"],
    foreignKeys = [ForeignKey(
            entity = AccountRow::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE,
        )],
)
data class FolderFetchRow(
    @ColumnInfo(name = "account_id") val accountId: AccountId,
    val parent: String,
    @ColumnInfo(name = "fetched_at") val fetchedAt: Long,
    @ColumnInfo(name = "read_only") val readOnly: Boolean,
)

@Entity(
    tableName = "pins",
    foreignKeys = [ForeignKey(
            entity = AccountRow::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE,
        )],
    indices = [
        Index(value = ["account_id", "remote_path"], unique = true),
        Index(value = ["account_id", "id"], unique = true),
    ],
)
data class PinRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "account_id") val accountId: AccountId,
    @ColumnInfo(name = "remote_path") val remotePath: String,
    val kind: PinKind,
    @ColumnInfo(name = "offline_enabled", defaultValue = "1") val offlineEnabled: Boolean = true,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    val status: PinStatus = PinStatus.IDLE,
    @ColumnInfo(name = "status_detail") val statusDetail: String? = null,
    @ColumnInfo(name = "last_success_at") val lastSuccessAt: Long? = null,
    @ColumnInfo(name = "last_run_json") val lastRunJson: String? = null,
    val cursor: String? = null,
    @ColumnInfo(name = "last_full_walk_at") val lastFullWalkAt: Long? = null,
    val holding: Boolean = false,
    @ColumnInfo(name = "held_count") val heldCount: Int = 0,
    @ColumnInfo(name = "local_bytes") val localBytes: Long = 0,
    @ColumnInfo(name = "has_baseline") val hasBaseline: Boolean = false,
)

@Entity(
    tableName = "baseline",
    primaryKeys = ["account_id", "pin_id", "rel"],
    foreignKeys = [
        ForeignKey(
            entity = AccountRow::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = PinRow::class,
            parentColumns = ["account_id", "id"],
            childColumns = ["account_id", "pin_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["account_id", "pin_id"])],
)
data class BaselineRow(
    @ColumnInfo(name = "account_id") val accountId: AccountId,
    @ColumnInfo(name = "pin_id") val pinId: Long,
    val rel: String,
    @ColumnInfo(name = "local_sig") val localSig: String,
    @ColumnInfo(name = "remote_sig") val remoteSig: String,
    @ColumnInfo(name = "is_dir") val isDir: Boolean,
)

@Entity(
    tableName = "sync_issues",
    foreignKeys = [
        ForeignKey(
            entity = AccountRow::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = PinRow::class,
            parentColumns = ["account_id", "id"],
            childColumns = ["account_id", "pin_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["account_id", "pin_id"])],
)
data class SyncIssueRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "account_id") val accountId: AccountId,
    @ColumnInfo(name = "pin_id") val pinId: Long,
    val rel: String,
    val kind: SyncIssueKind,
    val detail: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

@Entity(
    tableName = "transfers",
    foreignKeys = [ForeignKey(
            entity = AccountRow::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE,
        )],
    indices = [Index(value = ["account_id", "state"])],
)
data class TransferRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "account_id") val accountId: AccountId,
    val direction: TransferDirection,
    @ColumnInfo(name = "remote_path") val remotePath: String,
    @ColumnInfo(name = "local_uri") val localUri: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    val size: Long,
    @ColumnInfo(name = "bytes_done") val bytesDone: Long,
    val state: TransferState,
    val error: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "work_id") val workId: String?,
    val purpose: TransferPurpose,
    val mime: String? = null,
    @ColumnInfo(name = "remote_sig") val remoteSig: String? = null,
    val expect: String? = null,
)

@Entity(
    tableName = "upload_bookmarks",
    primaryKeys = ["account_id", "key"],
    foreignKeys = [ForeignKey(
            entity = AccountRow::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE,
        )],
)
data class UploadBookmarkRow(
    @ColumnInfo(name = "account_id") val accountId: AccountId,
    @ColumnInfo(name = "key") val key: String,
    @ColumnInfo(name = "upload_id") val uploadId: String,
    val remote: String,
    @ColumnInfo(name = "local_path") val localPath: String,
    val size: Long,
    val mtime: Long,
    @ColumnInfo(name = "chunk_size") val chunkSize: Long,
    val offset: Long,
    val hash: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

@Entity(
    tableName = "shares_cache",
    primaryKeys = ["account_id", "id"],
    foreignKeys = [ForeignKey(
            entity = AccountRow::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE,
        )],
)
data class ShareCacheRow(
    @ColumnInfo(name = "account_id") val accountId: AccountId,
    val id: Long,
    val token: String,
    val url: String,
    @ColumnInfo(name = "remote_path") val remotePath: String,
    @ColumnInfo(name = "has_pin") val hasPin: Boolean,
    @ColumnInfo(name = "expires_at") val expiresAt: Long?,
    @ColumnInfo(name = "max_downloads") val maxDownloads: Int?,
    @ColumnInfo(name = "download_count") val downloadCount: Int,
    val state: ShareCacheState,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

@Entity(tableName = "notif_state", foreignKeys = [ForeignKey(
            entity = AccountRow::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE,
        )])
data class NotifStateRow(
    @PrimaryKey @ColumnInfo(name = "account_id") val accountId: AccountId,
    @ColumnInfo(name = "last_seen_id") val lastSeenId: Long,
    @ColumnInfo(name = "last_poll_at") val lastPollAt: Long,
)

@Entity(
    tableName = "shown_notifications",
    primaryKeys = ["account_id", "id"],
    foreignKeys = [ForeignKey(
            entity = AccountRow::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE,
        )],
)
data class ShownNotificationRow(
    @ColumnInfo(name = "account_id") val accountId: AccountId,
    val id: Long,
    @ColumnInfo(name = "shown_at") val shownAt: Long,
)

@Entity(tableName = "log_events")
data class LogEventRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val at: Long,
    val level: LogLevel,
    val tag: String,
    val message: String,
)

