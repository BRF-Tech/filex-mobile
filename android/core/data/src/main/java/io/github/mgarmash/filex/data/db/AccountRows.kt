package io.github.mgarmash.filex.data.db

import io.github.mgarmash.filex.model.ServerAccount
import io.github.mgarmash.filex.model.ServerInfo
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

fun AccountRow.toServerAccount(): ServerAccount = ServerAccount(
    id = id,
    serverUrl = serverUrl,
    userId = userId,
    email = email,
    username = username,
    locale = locale,
    displayName = displayName,
    serverInfo = serverInfoJson?.let(::decodeServerInfoJson),
    serverInfoFetchedAt = serverInfoFetchedAt,
    createdAt = createdAt,
    lastUsedAt = lastUsedAt,
)

fun encodeServerInfoJson(info: ServerInfo): String = buildJsonObject {
    put("release", info.release)
    put("version", info.version)
    put("chunkSize", info.chunkSize)
    put("maxUploadSize", info.maxUploadSize)
    info.shareMaxTtlDays?.let { put("shareMaxTtlDays", it) }
    put("searchEnabled", info.searchEnabled)
}.toString()

fun decodeServerInfoJson(raw: String): ServerInfo? = runCatching {
    val obj = Json.parseToJsonElement(raw).jsonObject
    ServerInfo(
        release = obj.requiredString("release"),
        version = obj.requiredString("version"),
        chunkSize = obj.requiredLong("chunkSize"),
        maxUploadSize = obj.requiredLong("maxUploadSize"),
        shareMaxTtlDays = obj.optionalInt("shareMaxTtlDays"),
        searchEnabled = obj.requiredBoolean("searchEnabled"),
    )
}.getOrNull()

private fun JsonObject.requiredString(name: String): String =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw IllegalArgumentException("Missing string field")

private fun JsonObject.requiredLong(name: String): Long =
    this[name]?.jsonPrimitive?.longOrNull ?: throw IllegalArgumentException("Missing long field")

private fun JsonObject.optionalInt(name: String): Int? =
    this[name]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull

private fun JsonObject.requiredBoolean(name: String): Boolean =
    this[name]?.jsonPrimitive?.booleanOrNull ?: throw IllegalArgumentException("Missing boolean field")
