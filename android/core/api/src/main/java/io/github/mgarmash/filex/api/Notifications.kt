package io.github.mgarmash.filex.api

import java.time.Instant
import kotlinx.serialization.json.JsonElement

enum class NotificationTargetKind { NONE, FILE, DIR, SHARE, TRASH, APP }

data class NotificationTarget(
    val kind: NotificationTargetKind,
    val storage: String?,
    val path: String?,
    val id: String?,
)

data class BellNotification(
    val id: Long,
    val event: String,
    val severity: String,
    val title: String,
    val body: String,
    val meta: JsonElement?,
    val target: NotificationTarget,
    val opens: Boolean,
    val createdAt: Instant?,
    val readAt: Instant?,
)

data class NotificationPage(
    val items: List<BellNotification>,
    val total: Long,
)

data class PushDevice(
    val id: Long,
    val endpointHash: String,
    val label: String,
    val service: String?,
    val createdAt: Instant?,
    val lastOkAt: Instant?,
)

data class PushStatus(
    val available: Boolean,
    val reason: String?,
    val publicKey: String?,
    val devices: List<PushDevice>,
)
