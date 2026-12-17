package io.github.mgarmash.filex.data.migration

import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.data.db.AccountRow
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.PushRegistrationRow
import io.github.mgarmash.filex.data.db.encodeServerInfoJson
import io.github.mgarmash.filex.data.repo.TransferRepository
import io.github.mgarmash.filex.data.secure.TokenStore
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.data.settings.UnifiedPushRegistration
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import io.github.mgarmash.filex.model.RemotePath
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

sealed interface AccountMigrationResult {
    data class Completed(val accountCount: Int) : AccountMigrationResult
    data class Failure(val reason: String) : AccountMigrationResult
}

private class VisibleMigrationFailure(val reason: String) : Exception(reason)

/**
 * Completes the v2→v3 account migration outside Room. Every step is idempotent because a crash
 * may happen between the database transaction, credential re-encryption, mirror moves and the
 * completion marker.
 */
class AccountMigrationManager(
    private val database: FilexDatabase,
    private val settingsStore: SettingsStore,
    private val tokenStore: TokenStore,
    private val filesDir: File,
    private val cacheDir: File,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val accountDao = database.accountDao()
    private val pushRegistrationDao = database.pushRegistrationDao()
    private val transferDao = database.transferDao()

    suspend fun migrate(): AccountMigrationResult {
        if (settingsStore.accountMigrationCleanupDone.first()) {
            return AccountMigrationResult.Completed(accountDao.count().toInt())
        }
        if (settingsStore.accountMigrationCompleted.first()) {
            cleanupLegacyInputsBestEffort()
            return AccountMigrationResult.Completed(accountDao.count().toInt())
        }

        return try {
            val result = performMigration()
            settingsStore.setAccountMigrationFailure(null)
            settingsStore.markAccountMigrationCompleted()
            cleanupLegacyInputsBestEffort()
            result
        } catch (error: CancellationException) {
            throw error
        } catch (error: VisibleMigrationFailure) {
            settingsStore.setAccountMigrationFailure(error.reason)
            AccountMigrationResult.Failure(error.reason)
        } catch (error: Exception) {
            val reason = error.message ?: error.javaClass.simpleName
            settingsStore.setAccountMigrationFailure(reason)
            AccountMigrationResult.Failure(reason)
        }
    }

    private suspend fun performMigration(): AccountMigrationResult {
        val legacyServerUrl = settingsStore.serverUrl.first()
        val legacyProfile = settingsStore.account.first()
        val legacyServerInfo = settingsStore.serverInfo.first()
        val legacyPush = settingsStore.unifiedPushRegistration.first()
        val legacyAccountRow = accountDao.get(LEGACY_ACCOUNT_ID)
        val ownedRows = accountDao.countOwnedRows(LEGACY_ACCOUNT_ID)
        val hasLegacyToken = tokenStore.hasLegacyToken()
        val hasScopedToken = tokenStore.hasToken(LEGACY_ACCOUNT_ID)
        val hasAnyLegacyInput = legacyServerUrl != null || legacyProfile != null || legacyServerInfo != null ||
            hasLegacyToken || legacyPush.hasAnyValue()

        if (legacyServerUrl == null || legacyProfile == null || legacyServerInfo == null || (!hasLegacyToken && !hasScopedToken)) {
            if (!hasAnyLegacyInput && ownedRows == 0L) {
                if (legacyAccountRow != null) accountDao.delete(LEGACY_ACCOUNT_ID)
                return AccountMigrationResult.Completed(0)
            }
            if (ownedRows == 0L && legacyAccountRow == null && !hasAnyLegacyInput) {
                return AccountMigrationResult.Completed(0)
            }
            throw VisibleMigrationFailure("legacy account metadata is missing or inconsistent; existing data was preserved")
        }

        val normalizedServerUrl = try {
            FilexClient.normalizeBaseUrl(legacyServerUrl)
        } catch (error: IllegalArgumentException) {
            throw VisibleMigrationFailure("legacy server URL is invalid; existing data was preserved")
        }

        val now = nowMillis()
        accountDao.upsert(
            AccountRow(
                id = LEGACY_ACCOUNT_ID,
                serverUrl = normalizedServerUrl,
                userId = legacyProfile.userId,
                email = legacyProfile.email,
                username = legacyProfile.username,
                locale = legacyProfile.locale,
                displayName = legacyAccountRow?.displayName,
                serverInfoJson = encodeServerInfoJson(legacyServerInfo.serverInfo),
                serverInfoFetchedAt = legacyServerInfo.fetchedAt,
                createdAt = legacyAccountRow?.createdAt?.takeIf { it > 0L } ?: now,
                lastUsedAt = now,
            ),
        )

        val migratedToken = tokenStore.migrateLegacyToken(LEGACY_ACCOUNT_ID)
        if (!migratedToken && !tokenStore.hasToken(LEGACY_ACCOUNT_ID)) {
            throw VisibleMigrationFailure("legacy token is missing; existing data was preserved")
        }

        if (legacyPush.hasAnyValue()) {
            pushRegistrationDao.upsert(
                PushRegistrationRow(
                    accountId = LEGACY_ACCOUNT_ID,
                    enabled = legacyPush.enabled,
                    distributor = legacyPush.distributor,
                    endpointHash = legacyPush.endpointHash,
                    deviceId = legacyPush.deviceId,
                    registeredAt = legacyPush.registeredAt,
                    reauthRequired = legacyPush.reauthRequired,
                    upInstance = LEGACY_UP_INSTANCE,
                ),
            )
        }

        moveLegacyPins()
        recomputeUnfinishedManagedDownloads()
        clearUnscopedViewCache()
        return AccountMigrationResult.Completed(accountDao.count().toInt())
    }

    private fun moveLegacyPins() {
        val pinsRoot = File(filesDir, "pins")
        if (!pinsRoot.exists()) return
        val accountRoot = File(pinsRoot, LEGACY_ACCOUNT_ID.value)
        val children = pinsRoot.listFiles().orEmpty()
            .filter { it.name != LEGACY_ACCOUNT_ID.value }
            .sortedBy { it.name }
        for (source in children) {
            val destination = File(accountRoot, source.name)
            if (destination.exists()) {
                throw VisibleMigrationFailure(
                    "pin mirror migration conflict for storage '${source.name}'; both copies were left untouched",
                )
            }
            if (!accountRoot.exists() && !accountRoot.mkdirs()) {
                throw IOException("cannot create the account pin mirror root")
            }
            try {
                Files.move(source.toPath(), destination.toPath())
            } catch (error: IOException) {
                throw IOException("cannot move pin mirror storage '${source.name}'", error)
            }
        }
    }

    private suspend fun recomputeUnfinishedManagedDownloads() {
        val rows = transferDao.unfinishedManagedDownloads(LEGACY_ACCOUNT_ID)
        val now = nowMillis()
        for (row in rows) {
            val remote = try {
                RemotePath.parse(row.remotePath)
            } catch (error: IllegalArgumentException) {
                throw VisibleMigrationFailure("transfer ${row.id} has an invalid remote path; existing data was preserved")
            }
            val scoped = TransferRepository.viewCacheFile(cacheDir, LEGACY_ACCOUNT_ID, remote, row.displayName)
            transferDao.resetManagedDownloadTarget(LEGACY_ACCOUNT_ID, row.id, scoped.absolutePath, now)
        }
    }

    private fun clearUnscopedViewCache() {
        val openRoot = File(cacheDir, "open")
        openRoot.listFiles().orEmpty().forEach { child ->
            if (child.name != LEGACY_ACCOUNT_ID.value) {
                child.deleteRecursively()
            }
        }
    }

    private suspend fun cleanupLegacyInputsBestEffort() {
        if (settingsStore.accountMigrationCleanupDone.first()) return
        val settingsResult = runCatching { settingsStore.clearLegacyAccountMigrationInputs() }
        val tokenResult = runCatching { tokenStore.clearLegacyArtifacts() }
        if (settingsResult.isSuccess && tokenResult.isSuccess) {
            runCatching { settingsStore.markAccountMigrationCleanupDone() }
        }
    }

    companion object {
        /** Value of UnifiedPush `INSTANCE_DEFAULT`; kept local so :core:data does not depend on the connector. */
        const val LEGACY_UP_INSTANCE = "default"
    }
}

private fun UnifiedPushRegistration.hasAnyValue(): Boolean =
    enabled || distributor != null || endpointHash != null || deviceId != null || registeredAt != null || reauthRequired
