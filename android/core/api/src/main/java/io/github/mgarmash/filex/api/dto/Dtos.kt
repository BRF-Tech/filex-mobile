package io.github.mgarmash.filex.api.dto

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal val filexJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
}

@Serializable
internal data class HealthDto(val status: String = "")

@Serializable
internal data class CapabilitiesDto(
    val release: String? = null,
    val version: String? = null,
    val chunk_size: Long? = null,
    val max_upload_size: Long? = null,
    val share_max_ttl_days: Int? = null,
    val search_enabled: Boolean? = null,
)

@Serializable
internal data class MeDto(val user: UserDto = UserDto())

@Serializable
internal data class UserDto(
    val id: Long = 0,
    val email: String = "",
    val username: String = "",
    val locale: String? = null,
)

@Serializable
internal data class DesktopExchangeRequest(
    val state: String,
    val code: String,
    val verifier: String,
)

@Serializable
internal data class TokenResponse(val token: String? = null)

@Serializable
internal data class PasswordLoginRequest(
    val email: String,
    val password: String,
    val totp: String? = null,
)

@Serializable
internal data class PasswordLoginResponse(
    val token: String? = null,
    val handoff: JsonElement? = null,
)

@Serializable
internal data class ListingDto(
    val storages: List<String> = emptyList(),
    val read_only: Boolean = false,
    val files: List<FileNodeDto> = emptyList(),
)

@Serializable
internal data class FileNodeDto(
    val path: String = "",
    val basename: String = "",
    val type: String = "",
    val size: Long = 0,
    val last_modified: Long = 0,
    val id: Long = 0,
    val mime_type: String? = null,
    val thumb_url: String? = null,
)

@Serializable
internal data class ChangesDto(
    val cursor: String? = null,
    val changed: Boolean = false,
)

@Serializable
internal data class MkdirRequest(val path: String, val name: String)

@Serializable
internal data class DeleteRequest(val path: String, val items: List<DeleteItem>)

@Serializable
internal data class DeleteItem(val path: String)

@Serializable
internal data class StagedBeginRequest(
    val path: String,
    val name: String,
    val size: Long,
    val hash: String,
)

@Serializable
internal data class StagedSessionDto(
    val id: String = "",
    val chunk_size: Long = 0,
    val offset: Long = 0,
    val total_size: Long = 0,
    val state: String = "",
)

@Serializable
internal data class StagedStatusDto(
    val id: String = "",
    val offset: Long = 0,
    val received: Long = 0,
    val total_size: Long = 0,
    val chunk_size: Long = 0,
    val state: String = "",
    val complete: Boolean = false,
    val error: String? = null,
    val op_id: Long = 0,
    val node_id: Long = 0,
)

@Serializable
internal data class StagedCommitDto(
    val op_id: Long = 0,
    val node_id: Long = 0,
    val path: String = "",
    val transfer_state: String = "",
)

@Serializable
internal data class OpStatusDto(
    val id: Long = 0,
    val kind: String = "",
    val status: String = "",
    val total: Long = 0,
    val done: Long = 0,
    val failed: Long = 0,
    val error: String? = null,
)

@Serializable
internal data class CreateShareRequest(
    val path: String,
    val password: Boolean? = null,
    val expires_at: String? = null,
    val max_downloads: Int? = null,
)

@Serializable
internal data class CreateShareResponse(
    val share: CreatedShareDto = CreatedShareDto(),
    val expiry_clamped: Boolean = false,
)

@Serializable
internal data class CreatedShareDto(
    val id: Long = 0,
    val token: String = "",
    val url: String = "",
    val kind: String = "",
    val has_pin: Boolean = false,
    val password_pin: String? = null,
    val expires_at: String? = null,
    val max_downloads: Int? = null,
    val expiry_clamped: Boolean = false,
)

@Serializable
internal data class MySharesDto(
    val items: List<MyShareItemDto> = emptyList(),
    val total: Long = 0,
)

@Serializable
internal data class MyShareItemDto(
    val share: MyShareDto = MyShareDto(),
    val node_path: String = "",
    val storage_name: String = "",
    val url: String = "",
)

@Serializable
internal data class MyShareDto(
    val id: Long = 0,
    val token: String = "",
    val has_pin: Boolean = false,
    val expires_at: String? = null,
    val max_downloads: Int? = null,
    val download_count: Int = 0,
    val state: String = "",
    val created_at: String? = null,
    val kind: String = "",
)

@Serializable
internal data class OkResponse(val ok: Boolean = false)

@Serializable
internal data class NotificationPageDto(
    val items: List<NotificationDto> = emptyList(),
    val total: Long = 0,
)

@Serializable
internal data class NotificationDto(
    val id: Long = 0,
    val event: String = "",
    val severity: String = "",
    val title: String = "",
    val body: String = "",
    val meta: JsonElement? = null,
    val target: NotificationTargetDto? = null,
    val opens: Boolean? = null,
    val created_at: String? = null,
    val read_at: String? = null,
)

@Serializable
internal data class NotificationTargetDto(
    val kind: String = "",
    val storage: String? = null,
    val path: String? = null,
    val id: String? = null,
)

@Serializable
internal data class UnreadCountDto(val count: Int = 0)

@Serializable
internal data class PushStatusDto(
    val available: Boolean = false,
    val reason: String? = null,
    val public_key: String? = null,
    val devices: List<PushDeviceDto> = emptyList(),
)

@Serializable
internal data class PushDeviceDto(
    val id: Long = 0,
    val endpoint_hash: String = "",
    val label: String = "",
    val service: String? = null,
    val created_at: String? = null,
    val last_ok_at: String? = null,
)

@Serializable
internal data class PushSubscribeRequest(
    val endpoint: String,
    val keys: PushKeysDto,
    val label: String,
)

@Serializable
internal data class PushKeysDto(
    val p256dh: String,
    val auth: String,
)
