package io.github.mgarmash.filex.data.settings

import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.ServerInfo

enum class SyncInterval { M15, M30, H1, H6, MANUAL }

enum class Theme { SYSTEM, LIGHT, DARK }

data class DownloadedUpdate(
    val versionName: String,
    val versionCode: Int,
    val tag: String,
    val apkPath: String,
    val sha256: String,
    val size: Long,
    val downloadedAt: Long,
)

enum class DownloadedUpdateVerificationFailureReason {
    FILE_MISSING,
    PACKAGE_MISMATCH,
    SIGNATURE_MISMATCH,
    VERSION_MISMATCH,
    UNREADABLE,
}

data class DownloadedUpdateVerificationFailure(
    val versionName: String,
    val reason: DownloadedUpdateVerificationFailureReason,
    val detectedAt: Long,
)

enum class BrowseSortField { NAME, MODIFIED, SIZE }

enum class BrowseSortDirection { ASCENDING, DESCENDING }

data class BrowseSort(
    val field: BrowseSortField = BrowseSortField.NAME,
    val direction: BrowseSortDirection = BrowseSortDirection.ASCENDING,
)

enum class NotificationCategory(val id: String) {
    INCOMING_FILES("incoming"),
    COMMENTS("comments"),
    PROBLEMS("problems"),
    SHARES("shares"),
    MY_FILE_ACTIVITY("activity"),
    SERVER("server"),
    SYNC("sync"),
    TRANSFERS("transfers"),
    ;

    companion object {
        fun fromId(id: String): NotificationCategory? = entries.firstOrNull { it.id == id }
    }
}

data class PendingAuth(
    val state: String,
    val verifier: String,
    val serverUrl: String,
    val createdAt: Long,
    val accountId: AccountId? = null,
)

data class UnifiedPushRegistration(
    val enabled: Boolean = false,
    val distributor: String? = null,
    val endpointHash: String? = null,
    val deviceId: Long? = null,
    val registeredAt: Long? = null,
    val reauthRequired: Boolean = false,
    val upInstance: String? = null,
)

data class ServerInfoSnapshot(
    val serverInfo: ServerInfo,
    val fetchedAt: Long,
)

data class LegacyWorkMigrationJournal(
    val pinIds: Set<Long> = emptySet(),
    val transferIds: Set<Long> = emptySet(),
    val completed: Boolean = false,
    val notificationsCompleted: Boolean = false,
)

val DEFAULT_NOTIFICATION_CATEGORIES: Set<NotificationCategory> = setOf(
    NotificationCategory.INCOMING_FILES,
    NotificationCategory.COMMENTS,
    NotificationCategory.PROBLEMS,
    NotificationCategory.SERVER,
    NotificationCategory.SYNC,
    NotificationCategory.TRANSFERS,
)
