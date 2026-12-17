package io.github.mgarmash.filex.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.github.mgarmash.filex.model.Account
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.ServerInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class SettingsStore internal constructor(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.settingsDataStore)

    val serverUrl: Flow<String?> = dataStore.data.map { it[SERVER_URL] }
    val account: Flow<Account?> = dataStore.data.map { preferences ->
        preferences[ACCOUNT]?.let(::decodeAccount)
    }
    val serverInfo: Flow<ServerInfoSnapshot?> = dataStore.data.map { preferences ->
        preferences[SERVER_INFO]?.let(::decodeServerInfoSnapshot)
    }
    val lastShareAccountId: Flow<AccountId?> = dataStore.data.map { preferences ->
        preferences[LAST_SHARE_ACCOUNT_ID]?.let { raw -> runCatching { AccountId(raw) }.getOrNull() }
    }
    val accountMigrationCompleted: Flow<Boolean> = dataStore.data.map { it[ACCOUNT_MIGRATION_COMPLETED] ?: false }
    val accountMigrationCleanupDone: Flow<Boolean> = dataStore.data.map { it[ACCOUNT_MIGRATION_CLEANUP_DONE] ?: false }
    val accountMigrationFailure: Flow<String?> = dataStore.data.map { it[ACCOUNT_MIGRATION_FAILURE] }
    val legacyWorkMigrationJournal: Flow<LegacyWorkMigrationJournal> = dataStore.data.map { preferences ->
        LegacyWorkMigrationJournal(
            pinIds = preferences[LEGACY_WORK_PINS].orEmpty().mapNotNull(String::toLongOrNull).toSet(),
            transferIds = preferences[LEGACY_WORK_TRANSFERS].orEmpty().mapNotNull(String::toLongOrNull).toSet(),
            completed = preferences[LEGACY_WORK_MIGRATION_COMPLETED] ?: false,
            notificationsCompleted = preferences[LEGACY_NOTIFICATION_WORK_MIGRATION_COMPLETED] ?: false,
        )
    }
    val syncInterval: Flow<SyncInterval> = dataStore.data.map { preferences ->
        preferences[SYNC_INTERVAL]?.let { value ->
            runCatching { SyncInterval.valueOf(value) }.getOrNull()
        } ?: SyncInterval.H1
    }
    val wifiOnly: Flow<Boolean> = dataStore.data.map { it[WIFI_ONLY] ?: false }
    val chargingOnly: Flow<Boolean> = dataStore.data.map { it[CHARGING_ONLY] ?: false }
    val transfers: Flow<Int> = dataStore.data.map { it[TRANSFERS] ?: 3 }
    val viewCacheLimitBytes: Flow<Long> = dataStore.data.map { it[VIEW_CACHE_LIMIT_BYTES] ?: DEFAULT_VIEW_CACHE_LIMIT_BYTES }
    val notificationCategories: Flow<Set<NotificationCategory>> = dataStore.data.map { preferences ->
        preferences[NOTIFICATION_CATEGORIES]?.mapNotNull(NotificationCategory::fromId)?.toSet()
            ?: DEFAULT_NOTIFICATION_CATEGORIES
    }
    val pendingAuth: Flow<PendingAuth?> = dataStore.data.map { preferences ->
        val state = preferences[PENDING_AUTH_STATE]
        val verifier = preferences[PENDING_AUTH_VERIFIER]
        val pendingServerUrl = preferences[PENDING_AUTH_SERVER_URL]
        val createdAt = preferences[PENDING_AUTH_CREATED_AT]
        if (state != null && verifier != null && pendingServerUrl != null && createdAt != null) {
            PendingAuth(
                state = state,
                verifier = verifier,
                serverUrl = pendingServerUrl,
                createdAt = createdAt,
                accountId = preferences[PENDING_AUTH_ACCOUNT_ID]?.let { raw ->
                    runCatching { AccountId(raw) }.getOrNull()
                },
            )
        } else {
            null
        }
    }
    val unifiedPushEnabled: Flow<Boolean> = dataStore.data.map { it[UNIFIED_PUSH_ENABLED] ?: false }
    val unifiedPushRegistration: Flow<UnifiedPushRegistration> = dataStore.data.map { preferences ->
        UnifiedPushRegistration(
            enabled = preferences[UNIFIED_PUSH_ENABLED] ?: false,
            distributor = preferences[UNIFIED_PUSH_DISTRIBUTOR],
            endpointHash = preferences[UNIFIED_PUSH_ENDPOINT_HASH],
            deviceId = preferences[UNIFIED_PUSH_DEVICE_ID],
            registeredAt = preferences[UNIFIED_PUSH_REGISTERED_AT],
            reauthRequired = preferences[UNIFIED_PUSH_REAUTH_REQUIRED] ?: false,
        )
    }
    val onboardingDone: Flow<Boolean> = dataStore.data.map { it[ONBOARDING_DONE] ?: false }
    val diagnosticsHttpLogging: Flow<Boolean> = dataStore.data.map { it[DIAGNOSTICS_HTTP_LOGGING] ?: false }
    val syncUpdateNotifications: Flow<Boolean> = dataStore.data.map { it[SYNC_UPDATE_NOTIFICATIONS] ?: false }
    val theme: Flow<Theme> = dataStore.data.map { preferences ->
        preferences[THEME]?.let { value ->
            runCatching { Theme.valueOf(value) }.getOrNull()
        } ?: Theme.SYSTEM
    }
    val updateUnmeteredOnly: Flow<Boolean> = dataStore.data.map { it[UPDATE_UNMETERED_ONLY] ?: true }
    val updateBackgroundChecksEnabled: Flow<Boolean> = dataStore.data.map { it[UPDATE_BACKGROUND_CHECKS_ENABLED] ?: true }
    val lastNotifiedUpdateVersion: Flow<String?> = dataStore.data.map { it[LAST_NOTIFIED_UPDATE_VERSION] }
    val downloadedUpdate: Flow<DownloadedUpdate?> = dataStore.data.map { preferences ->
        preferences[DOWNLOADED_UPDATE]?.let(::decodeDownloadedUpdate)
    }
    val downloadedUpdateVerificationFailure: Flow<DownloadedUpdateVerificationFailure?> = dataStore.data.map { preferences ->
        preferences[DOWNLOADED_UPDATE_VERIFICATION_FAILURE]?.let(::decodeDownloadedUpdateVerificationFailure)
    }
    val browseSort: Flow<BrowseSort> = dataStore.data.map { preferences ->
        BrowseSort(
            field = preferences[BROWSE_SORT_FIELD]?.let { value ->
                runCatching { BrowseSortField.valueOf(value) }.getOrNull()
            } ?: BrowseSortField.NAME,
            direction = preferences[BROWSE_SORT_DIRECTION]?.let { value ->
                runCatching { BrowseSortDirection.valueOf(value) }.getOrNull()
            } ?: BrowseSortDirection.ASCENDING,
        )
    }

    /**
     * Last server-scoped Files location per account. A present null value is the
     * account's storage list; an absent key means no location has been remembered.
     */
    val serverLocations: Flow<Map<AccountId, String?>> = dataStore.data.map { preferences ->
        preferences[SERVER_LOCATIONS]?.let(::decodeServerLocations).orEmpty()
    }

    suspend fun setServerUrl(value: String?) = putOrRemove(SERVER_URL, value)

    suspend fun setAccount(value: Account?) = putOrRemove(ACCOUNT, value?.let(::encodeAccount))

    suspend fun setServerInfo(value: ServerInfoSnapshot?) {
        putOrRemove(SERVER_INFO, value?.let(::encodeServerInfoSnapshot))
    }

    suspend fun setServerInfo(serverInfo: ServerInfo, fetchedAt: Long) {
        setServerInfo(ServerInfoSnapshot(serverInfo, fetchedAt))
    }

    suspend fun clearServerInfo() = setServerInfo(null)

    suspend fun setLastShareAccount(accountId: AccountId?) = putOrRemove(LAST_SHARE_ACCOUNT_ID, accountId?.value)

    suspend fun markAccountMigrationCompleted() = putOrRemove(ACCOUNT_MIGRATION_COMPLETED, true)

    suspend fun markAccountMigrationCleanupDone() = putOrRemove(ACCOUNT_MIGRATION_CLEANUP_DONE, true)

    suspend fun setAccountMigrationFailure(reason: String?) = putOrRemove(ACCOUNT_MIGRATION_FAILURE, reason)

    suspend fun saveLegacyWorkMigrationPending(pinIds: Set<Long>, transferIds: Set<Long>) {
        dataStore.edit { preferences ->
            if (pinIds.isEmpty()) preferences.remove(LEGACY_WORK_PINS) else preferences[LEGACY_WORK_PINS] = pinIds.map { it.toString() }.toSet()
            if (transferIds.isEmpty()) preferences.remove(LEGACY_WORK_TRANSFERS) else preferences[LEGACY_WORK_TRANSFERS] = transferIds.map { it.toString() }.toSet()
        }
    }

    suspend fun markLegacyWorkMigrationCompleted() {
        dataStore.edit { preferences ->
            preferences.remove(LEGACY_WORK_PINS)
            preferences.remove(LEGACY_WORK_TRANSFERS)
            preferences[LEGACY_WORK_MIGRATION_COMPLETED] = true
        }
    }

    suspend fun markLegacyNotificationWorkMigrationCompleted() =
        putOrRemove(LEGACY_NOTIFICATION_WORK_MIGRATION_COMPLETED, true)

    suspend fun clearLegacyAccountMigrationInputs() {
        dataStore.edit { preferences ->
            preferences.remove(SERVER_URL)
            preferences.remove(ACCOUNT)
            preferences.remove(SERVER_INFO)
            preferences.remove(UNIFIED_PUSH_ENABLED)
            preferences.remove(UNIFIED_PUSH_DISTRIBUTOR)
            preferences.remove(UNIFIED_PUSH_ENDPOINT_HASH)
            preferences.remove(UNIFIED_PUSH_DEVICE_ID)
            preferences.remove(UNIFIED_PUSH_REGISTERED_AT)
            preferences.remove(UNIFIED_PUSH_REAUTH_REQUIRED)
        }
    }

    suspend fun setSyncInterval(value: SyncInterval) = putOrRemove(SYNC_INTERVAL, value.name)

    suspend fun setWifiOnly(value: Boolean) = putOrRemove(WIFI_ONLY, value)

    suspend fun setChargingOnly(value: Boolean) = putOrRemove(CHARGING_ONLY, value)

    suspend fun setTransfers(value: Int) = putOrRemove(TRANSFERS, value)

    suspend fun setViewCacheLimitBytes(value: Long) = putOrRemove(VIEW_CACHE_LIMIT_BYTES, value)

    suspend fun setNotificationCategories(value: Set<NotificationCategory>) {
        putOrRemove(NOTIFICATION_CATEGORIES, value.map { it.id }.toSet())
    }

    suspend fun setPendingAuth(value: PendingAuth?) {
        dataStore.edit { preferences ->
            if (value == null) {
                preferences.remove(PENDING_AUTH_STATE)
                preferences.remove(PENDING_AUTH_VERIFIER)
                preferences.remove(PENDING_AUTH_SERVER_URL)
                preferences.remove(PENDING_AUTH_CREATED_AT)
                preferences.remove(PENDING_AUTH_ACCOUNT_ID)
            } else {
                preferences[PENDING_AUTH_STATE] = value.state
                preferences[PENDING_AUTH_VERIFIER] = value.verifier
                preferences[PENDING_AUTH_SERVER_URL] = value.serverUrl
                preferences[PENDING_AUTH_CREATED_AT] = value.createdAt
                if (value.accountId == null) {
                    preferences.remove(PENDING_AUTH_ACCOUNT_ID)
                } else {
                    preferences[PENDING_AUTH_ACCOUNT_ID] = value.accountId.value
                }
            }
        }
    }

    suspend fun setUnifiedPushEnabled(value: Boolean) = putOrRemove(UNIFIED_PUSH_ENABLED, value)

    suspend fun saveUnifiedPushRegistration(
        distributor: String?,
        endpointHash: String,
        deviceId: Long,
        registeredAt: Long,
    ) {
        dataStore.edit { preferences ->
            preferences[UNIFIED_PUSH_ENABLED] = true
            if (distributor == null) {
                preferences.remove(UNIFIED_PUSH_DISTRIBUTOR)
            } else {
                preferences[UNIFIED_PUSH_DISTRIBUTOR] = distributor
            }
            preferences[UNIFIED_PUSH_ENDPOINT_HASH] = endpointHash
            preferences[UNIFIED_PUSH_DEVICE_ID] = deviceId
            preferences[UNIFIED_PUSH_REGISTERED_AT] = registeredAt
            preferences[UNIFIED_PUSH_REAUTH_REQUIRED] = false
        }
    }

    suspend fun setUnifiedPushReauthRequired(value: Boolean) = putOrRemove(UNIFIED_PUSH_REAUTH_REQUIRED, value)

    suspend fun clearUnifiedPushRegistration() {
        dataStore.edit { preferences ->
            preferences.remove(UNIFIED_PUSH_ENABLED)
            preferences.remove(UNIFIED_PUSH_DISTRIBUTOR)
            preferences.remove(UNIFIED_PUSH_ENDPOINT_HASH)
            preferences.remove(UNIFIED_PUSH_DEVICE_ID)
            preferences.remove(UNIFIED_PUSH_REGISTERED_AT)
            preferences.remove(UNIFIED_PUSH_REAUTH_REQUIRED)
        }
    }

    suspend fun setOnboardingDone(value: Boolean) = putOrRemove(ONBOARDING_DONE, value)

    suspend fun setDiagnosticsHttpLogging(value: Boolean) = putOrRemove(DIAGNOSTICS_HTTP_LOGGING, value)

    suspend fun setSyncUpdateNotifications(value: Boolean) = putOrRemove(SYNC_UPDATE_NOTIFICATIONS, value)

    suspend fun setTheme(value: Theme) = putOrRemove(THEME, value.name)

    suspend fun setUpdateUnmeteredOnly(value: Boolean) = putOrRemove(UPDATE_UNMETERED_ONLY, value)

    suspend fun setUpdateBackgroundChecksEnabled(value: Boolean) = putOrRemove(UPDATE_BACKGROUND_CHECKS_ENABLED, value)

    suspend fun setLastNotifiedUpdateVersion(value: String?) = putOrRemove(LAST_NOTIFIED_UPDATE_VERSION, value)

    suspend fun setDownloadedUpdate(value: DownloadedUpdate?) {
        putOrRemove(DOWNLOADED_UPDATE, value?.let(::encodeDownloadedUpdate))
    }

    suspend fun setDownloadedUpdateVerificationFailure(value: DownloadedUpdateVerificationFailure?) {
        putOrRemove(DOWNLOADED_UPDATE_VERIFICATION_FAILURE, value?.let(::encodeDownloadedUpdateVerificationFailure))
    }

    suspend fun setDownloadedUpdateState(
        update: DownloadedUpdate?,
        verificationFailure: DownloadedUpdateVerificationFailure?,
    ) {
        dataStore.edit { preferences ->
            if (update == null) {
                preferences.remove(DOWNLOADED_UPDATE)
            } else {
                preferences[DOWNLOADED_UPDATE] = encodeDownloadedUpdate(update)
            }
            if (verificationFailure == null) {
                preferences.remove(DOWNLOADED_UPDATE_VERIFICATION_FAILURE)
            } else {
                preferences[DOWNLOADED_UPDATE_VERIFICATION_FAILURE] = encodeDownloadedUpdateVerificationFailure(verificationFailure)
            }
        }
    }

    suspend fun setBrowseSort(value: BrowseSort) {
        dataStore.edit { preferences ->
            preferences[BROWSE_SORT_FIELD] = value.field.name
            preferences[BROWSE_SORT_DIRECTION] = value.direction.name
        }
    }

    suspend fun setServerLocation(accountId: AccountId, path: String?) {
        dataStore.edit { preferences ->
            val updated = preferences[SERVER_LOCATIONS]?.let(::decodeServerLocations).orEmpty().toMutableMap()
            updated[accountId] = path
            preferences[SERVER_LOCATIONS] = encodeServerLocations(updated)
        }
    }

    suspend fun clearServerLocation(accountId: AccountId) {
        dataStore.edit { preferences ->
            val updated = preferences[SERVER_LOCATIONS]?.let(::decodeServerLocations).orEmpty().toMutableMap()
            if (updated.containsKey(accountId)) {
                updated.remove(accountId)
                if (updated.isEmpty()) {
                    preferences.remove(SERVER_LOCATIONS)
                } else {
                    preferences[SERVER_LOCATIONS] = encodeServerLocations(updated)
                }
            }
        }
    }

    suspend fun clear() {
        dataStore.edit { it.clear() }
    }

    private suspend fun <T> putOrRemove(key: Preferences.Key<T>, value: T?) {
        dataStore.edit { preferences ->
            if (value == null) {
                preferences.remove(key)
            } else {
                preferences[key] = value
            }
        }
    }

    private companion object {
        val LAST_SHARE_ACCOUNT_ID = stringPreferencesKey("last_share_account_id")
        val SERVER_URL = stringPreferencesKey("server_url")
        val ACCOUNT = stringPreferencesKey("account")
        val SERVER_INFO = stringPreferencesKey("server_info")
        val ACCOUNT_MIGRATION_COMPLETED = booleanPreferencesKey("account_migration_completed")
        val ACCOUNT_MIGRATION_CLEANUP_DONE = booleanPreferencesKey("account_migration_cleanup_done")
        val ACCOUNT_MIGRATION_FAILURE = stringPreferencesKey("account_migration_failure")
        val LEGACY_WORK_PINS = stringSetPreferencesKey("legacy_work_migration_pins")
        val LEGACY_WORK_TRANSFERS = stringSetPreferencesKey("legacy_work_migration_transfers")
        val LEGACY_WORK_MIGRATION_COMPLETED = booleanPreferencesKey("legacy_work_migration_completed")
        val LEGACY_NOTIFICATION_WORK_MIGRATION_COMPLETED = booleanPreferencesKey("legacy_notification_work_migration_completed")
        val SYNC_INTERVAL = stringPreferencesKey("sync_interval")
        val WIFI_ONLY = booleanPreferencesKey("wifi_only")
        val CHARGING_ONLY = booleanPreferencesKey("charging_only")
        val TRANSFERS = intPreferencesKey("transfers")
        val VIEW_CACHE_LIMIT_BYTES = longPreferencesKey("view_cache_limit_bytes")
        val NOTIFICATION_CATEGORIES = stringSetPreferencesKey("notification_categories")
        val PENDING_AUTH_STATE = stringPreferencesKey("pending_auth_state")
        val PENDING_AUTH_VERIFIER = stringPreferencesKey("pending_auth_verifier")
        val PENDING_AUTH_SERVER_URL = stringPreferencesKey("pending_auth_server_url")
        val PENDING_AUTH_CREATED_AT = longPreferencesKey("pending_auth_created_at")
        val PENDING_AUTH_ACCOUNT_ID = stringPreferencesKey("pending_auth_account_id")
        val UNIFIED_PUSH_ENABLED = booleanPreferencesKey("unified_push_enabled")
        val UNIFIED_PUSH_DISTRIBUTOR = stringPreferencesKey("unified_push_distributor")
        val UNIFIED_PUSH_ENDPOINT_HASH = stringPreferencesKey("unified_push_endpoint_hash")
        val UNIFIED_PUSH_DEVICE_ID = longPreferencesKey("unified_push_device_id")
        val UNIFIED_PUSH_REGISTERED_AT = longPreferencesKey("unified_push_registered_at")
        val UNIFIED_PUSH_REAUTH_REQUIRED = booleanPreferencesKey("unified_push_reauth_required")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val DIAGNOSTICS_HTTP_LOGGING = booleanPreferencesKey("diagnostics_http_logging")
        val SYNC_UPDATE_NOTIFICATIONS = booleanPreferencesKey("sync_update_notifications")
        val THEME = stringPreferencesKey("theme")
        val UPDATE_UNMETERED_ONLY = booleanPreferencesKey("update_unmetered_only")
        val UPDATE_BACKGROUND_CHECKS_ENABLED = booleanPreferencesKey("update_background_checks_enabled")
        val LAST_NOTIFIED_UPDATE_VERSION = stringPreferencesKey("last_notified_update_version")
        val DOWNLOADED_UPDATE = stringPreferencesKey("downloaded_update")
        val DOWNLOADED_UPDATE_VERIFICATION_FAILURE = stringPreferencesKey("downloaded_update_verification_failure")
        val BROWSE_SORT_FIELD = stringPreferencesKey("browse_sort_field")
        val BROWSE_SORT_DIRECTION = stringPreferencesKey("browse_sort_direction")
        val SERVER_LOCATIONS = stringPreferencesKey("server_locations")

        const val DEFAULT_VIEW_CACHE_LIMIT_BYTES = 1024L * 1024L * 1024L

        fun encodeAccount(account: Account): String = buildJsonObject {
            put("userId", account.userId)
            put("email", account.email)
            put("username", account.username)
            account.locale?.let { put("locale", it) }
        }.toString()

        fun decodeAccount(raw: String): Account? = runCatching {
            val obj = Json.parseToJsonElement(raw).jsonObject
            Account(
                userId = obj.requiredLong("userId"),
                email = obj.requiredString("email"),
                username = obj.requiredString("username"),
                locale = obj.optionalString("locale"),
            )
        }.getOrNull()

        fun encodeServerInfoSnapshot(snapshot: ServerInfoSnapshot): String = buildJsonObject {
            val info = snapshot.serverInfo
            put("release", info.release)
            put("version", info.version)
            put("chunkSize", info.chunkSize)
            put("maxUploadSize", info.maxUploadSize)
            info.shareMaxTtlDays?.let { put("shareMaxTtlDays", it) }
            put("searchEnabled", info.searchEnabled)
            put("fetchedAt", snapshot.fetchedAt)
        }.toString()

        fun decodeServerInfoSnapshot(raw: String): ServerInfoSnapshot? = runCatching {
            val obj = Json.parseToJsonElement(raw).jsonObject
            ServerInfoSnapshot(
                serverInfo = ServerInfo(
                    release = obj.requiredString("release"),
                    version = obj.requiredString("version"),
                    chunkSize = obj.requiredLong("chunkSize"),
                    maxUploadSize = obj.requiredLong("maxUploadSize"),
                    shareMaxTtlDays = obj.optionalInt("shareMaxTtlDays"),
                    searchEnabled = obj.requiredBoolean("searchEnabled"),
                ),
                fetchedAt = obj.requiredLong("fetchedAt"),
            )
        }.getOrNull()

        fun encodeDownloadedUpdate(update: DownloadedUpdate): String = buildJsonObject {
            put("versionName", update.versionName)
            put("versionCode", update.versionCode)
            put("tag", update.tag)
            put("apkPath", update.apkPath)
            put("sha256", update.sha256)
            put("size", update.size)
            put("downloadedAt", update.downloadedAt)
        }.toString()

        fun decodeDownloadedUpdate(raw: String): DownloadedUpdate? = runCatching {
            val obj = Json.parseToJsonElement(raw).jsonObject
            DownloadedUpdate(
                versionName = obj.requiredString("versionName"),
                versionCode = obj.requiredInt("versionCode"),
                tag = obj.requiredString("tag"),
                apkPath = obj.requiredString("apkPath"),
                sha256 = obj.requiredString("sha256"),
                size = obj.requiredLong("size"),
                downloadedAt = obj.requiredLong("downloadedAt"),
            )
        }.getOrNull()

        fun encodeDownloadedUpdateVerificationFailure(value: DownloadedUpdateVerificationFailure): String = buildJsonObject {
            put("versionName", value.versionName)
            put("reason", value.reason.name)
            put("detectedAt", value.detectedAt)
        }.toString()

        fun decodeDownloadedUpdateVerificationFailure(raw: String): DownloadedUpdateVerificationFailure? = runCatching {
            val obj = Json.parseToJsonElement(raw).jsonObject
            DownloadedUpdateVerificationFailure(
                versionName = obj.requiredString("versionName"),
                reason = DownloadedUpdateVerificationFailureReason.valueOf(obj.requiredString("reason")),
                detectedAt = obj.requiredLong("detectedAt"),
            )
        }.getOrNull()

        fun encodeServerLocations(locations: Map<AccountId, String?>): String = buildJsonObject {
            locations.forEach { (accountId, path) -> put(accountId.value, path.orEmpty()) }
        }.toString()

        fun decodeServerLocations(raw: String): Map<AccountId, String?> = runCatching {
            Json.parseToJsonElement(raw).jsonObject.mapNotNull { (id, value) ->
                val accountId = runCatching { AccountId(id) }.getOrNull() ?: return@mapNotNull null
                val path = (value as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                accountId to path.takeUnless { it.isEmpty() }
            }.toMap()
        }.getOrDefault(emptyMap())

        fun JsonObject.requiredString(name: String): String =
            (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Missing string field")

        fun JsonObject.optionalString(name: String): String? =
            (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

        fun JsonObject.requiredLong(name: String): Long =
            this[name]?.jsonPrimitive?.longOrNull ?: throw IllegalArgumentException("Missing long field")

        fun JsonObject.requiredInt(name: String): Int =
            this[name]?.jsonPrimitive?.intOrNull ?: throw IllegalArgumentException("Missing int field")

        fun JsonObject.optionalInt(name: String): Int? =
            this[name]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull

        fun JsonObject.requiredBoolean(name: String): Boolean =
            this[name]?.jsonPrimitive?.booleanOrNull ?: throw IllegalArgumentException("Missing boolean field")
    }
}
