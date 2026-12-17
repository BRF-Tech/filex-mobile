package io.github.mgarmash.filex.data.repo

import android.content.Context
import android.os.Build
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.toServerAccount
import io.github.mgarmash.filex.data.diagnostics.Redactor
import io.github.mgarmash.filex.data.settings.SettingsStore
import java.io.File
import java.net.URI
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

data class WorkStateSummary(
    val id: String,
    val state: String,
    val runAttemptCount: Int,
    val nextScheduleTimeMillis: Long?,
    val tags: List<String>,
)

/** Builds secret-free diagnostic reports in cacheDir/diag. */
class DiagnosticsRepository(
    private val context: Context,
    private val databaseProvider: () -> FilexDatabase,
    private val settingsStore: SettingsStore,
    private val workStateProvider: suspend () -> List<WorkStateSummary> = { emptyList() },
    private val appVersionName: String,
    private val appVersionCode: Int,
    private val buildType: String,
    private val redactor: Redactor = Redactor,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    suspend fun exportReport(): File = withContext(Dispatchers.IO) {
        val report = buildReport()
        val directory = File(context.cacheDir, "diag").apply { mkdirs() }
        File(directory, "filex-diagnostics-${nowMillis()}.txt").apply {
            writeText(report, Charsets.UTF_8)
        }
    }

    internal suspend fun buildReport(): String {
        val db = databaseProvider()
        val pins = db.pinDao().observeAll().first()
        val transfers = db.transferDao().observeQueue().first()
        val logs = db.logEventDao().loadAll().takeLast(MAX_LOG_EVENTS)
        val issueCounts = pins.associate { pin -> pin.id to db.syncIssueDao().count(pin.accountId, pin.id) }
        val workStates = runCatching { workStateProvider() }.getOrElse {
            listOf(
                WorkStateSummary(
                    id = "unavailable",
                    state = it.javaClass.simpleName,
                    runAttemptCount = 0,
                    nextScheduleTimeMillis = null,
                    tags = emptyList(),
                ),
            )
        }

        val lines = mutableListOf<String>()
        lines += "filex diagnostic report"
        lines += "generated_at=${Instant.ofEpochMilli(nowMillis())}"
        lines += ""
        lines += "[App]"
        lines += "version_name=$appVersionName"
        lines += "version_code=$appVersionCode"
        lines += "build_type=$buildType"
        lines += "android_release=${Build.VERSION.RELEASE}"
        lines += "android_sdk=${Build.VERSION.SDK_INT}"
        lines += "device_model=${Build.MODEL}"
        lines += "device_manufacturer=${Build.MANUFACTURER}"
        lines += ""
        lines += "[Account]"
        val accounts = db.accountDao().observeAll().first()
            .filter { it.serverUrl.isNotBlank() }
            .map { it.toServerAccount() }
        val primaryAccount = accounts.maxByOrNull { it.lastUsedAt }
        lines += "account_count=${accounts.size}"
        lines += "server_host=${primaryAccount?.serverUrl?.let(::hostOnly) ?: "none"}"
        lines += "server_release=${primaryAccount?.serverInfo?.release ?: "unknown"}"
        lines += "server_version=${primaryAccount?.serverInfo?.version ?: "unknown"}"
        lines += "account_email=${primaryAccount?.email?.let(::maskEmail) ?: "none"}"
        lines += ""
        lines += "[Settings]"
        lines += "sync_interval=${settingsStore.syncInterval.first()}"
        lines += "wifi_only=${settingsStore.wifiOnly.first()}"
        lines += "charging_only=${settingsStore.chargingOnly.first()}"
        lines += "parallel_transfers=${settingsStore.transfers.first()}"
        lines += "view_cache_limit_bytes=${settingsStore.viewCacheLimitBytes.first()}"
        lines += "theme=${settingsStore.theme.first()}"
        lines += "notification_categories=${settingsStore.notificationCategories.first().map { it.id }.sorted().joinToString(",")}"
        lines += "unified_push_enabled=${accounts.any { account -> db.pushRegistrationDao().get(account.id)?.enabled == true }}"
        lines += "diagnostics_http_logging=${settingsStore.diagnosticsHttpLogging.first()}"
        lines += ""
        lines += "[WorkManager]"
        if (workStates.isEmpty()) {
            lines += "no_work_records"
        } else {
            workStates.sortedBy { it.id }.forEach { work ->
                lines += buildString {
                    append("work id=").append(work.id)
                    append(" state=").append(work.state)
                    append(" attempts=").append(work.runAttemptCount)
                    append(" next_schedule_ms=").append(work.nextScheduleTimeMillis ?: -1L)
                    if (work.tags.isNotEmpty()) {
                        append(" tags=").append(work.tags.sorted().joinToString(","))
                    }
                }
            }
        }
        lines += ""
        lines += "[Favorites]"
        if (pins.isEmpty()) {
            lines += "no_pins"
        } else {
            pins.forEach { pin ->
                lines += "pin id=${pin.id} kind=${pin.kind} offline_enabled=${pin.offlineEnabled} status=${pin.status} " +
                    "last_success_at=${pin.lastSuccessAt ?: -1L} " +
                    "holding=${pin.holding} held_count=${pin.heldCount} " +
                    "local_bytes=${pin.localBytes} issues=${issueCounts[pin.id] ?: 0L} " +
                    "last_run=${sanitizeRunSummary(pin.lastRunJson)}"
            }
        }
        lines += ""
        lines += "[Transfer queue]"
        if (transfers.isEmpty()) {
            lines += "empty"
        } else {
            transfers.groupingBy { transfer -> "${transfer.direction}/${transfer.state}" }
                .eachCount()
                .toSortedMap()
                .forEach { (key, count) -> lines += "$key=$count" }
            lines += "total=${transfers.size}"
        }
        lines += ""
        lines += "[Log events: last ${logs.size}]"
        logs.forEach { event ->
            lines += "${event.at} ${event.level} ${event.tag}: ${event.message}"
        }

        return lines.joinToString("\n") { line ->
            redactor.redact(line).replace("\r", "\\r").replace("\n", "\\n")
        } + "\n"
    }

    private fun hostOnly(serverUrl: String): String = runCatching {
        URI(serverUrl).host ?: "unknown"
    }.getOrDefault("unknown")

    private fun maskEmail(email: String): String {
        val at = email.indexOf('@')
        if (at <= 0 || at == email.lastIndex) return "***"
        return email.first() + "***" + email.substring(at)
    }

    private fun sanitizeRunSummary(raw: String?): String {
        if (raw.isNullOrBlank()) return "none"
        val parsed = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return "unavailable"
        val allowed = buildJsonObject {
            for (key in RUN_SUMMARY_KEYS) {
                parsed[key]?.let { put(key, it) }
            }
        }
        return allowed.toString()
    }

    private companion object {
        const val MAX_LOG_EVENTS = 500
        val RUN_SUMMARY_KEYS = listOf(
            "planned",
            "applied",
            "uploaded",
            "downloaded",
            "removedHere",
            "removedServer",
            "conflicts",
            "identical",
            "held",
            "failed",
            "durationMs",
            "status",
        )
    }
}
