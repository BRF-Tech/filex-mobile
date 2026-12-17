package io.github.mgarmash.filex.model

@JvmInline
value class AccountId(val value: String) {
    init {
        require(value.matches(ACCOUNT_ID_PATTERN)) { "account id must be a lowercase UUID" }
    }

    override fun toString(): String = value

    private companion object {
        val ACCOUNT_ID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

val LEGACY_ACCOUNT_ID = AccountId("00000000-0000-4000-8000-000000000001")

data class ServerAccount(
    val id: AccountId,
    val serverUrl: String,
    val userId: Long,
    val email: String,
    val username: String,
    val locale: String?,
    val displayName: String?,
    val serverInfo: ServerInfo?,
    val serverInfoFetchedAt: Long?,
    val createdAt: Long,
    val lastUsedAt: Long,
)

enum class EntryType { FILE, DIR }

data class RemoteEntry(
    val path: RemotePath,
    val type: EntryType,
    val size: Long,
    /** Unix milliseconds; 0 means unknown. */
    val lastModified: Long,
    /** Server catalogue id; 0 means not catalogued. */
    val nodeId: Long,
    val mimeType: String?,
    /** Server-relative, already signed thumbnail URL. */
    val thumbUrl: String?,
)

data class ServerInfo(
    val release: String,
    val version: String,
    val chunkSize: Long,
    val maxUploadSize: Long,
    val shareMaxTtlDays: Int?,
    val searchEnabled: Boolean,
)

data class Account(
    val userId: Long,
    val email: String,
    val username: String,
    val locale: String?,
)
