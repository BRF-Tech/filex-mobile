package io.github.mgarmash.filex.api

import java.time.Instant

data class CreatedShare(
    val id: Long,
    val token: String,
    val url: String,
    val kind: String,
    val hasPin: Boolean,
    val passwordPin: String?,
    val expiresAt: Instant?,
    val maxDownloads: Int?,
    val expiryClamped: Boolean,
)

data class MyShare(
    val id: Long,
    val token: String,
    val url: String,
    val kind: String,
    val nodePath: String,
    val storageName: String,
    val hasPin: Boolean,
    val expiresAt: Instant?,
    val maxDownloads: Int?,
    val downloadCount: Int,
    val state: String,
    val createdAt: Instant?,
)

data class SharePage(
    val items: List<MyShare>,
    val total: Long,
)
