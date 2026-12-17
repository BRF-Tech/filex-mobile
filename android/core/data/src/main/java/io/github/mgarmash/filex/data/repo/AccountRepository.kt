package io.github.mgarmash.filex.data.repo

import io.github.mgarmash.filex.api.FilexApi
import io.github.mgarmash.filex.api.FilexApiException
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.api.UnauthorizedException
import io.github.mgarmash.filex.api.auth.PkceAttempt
import io.github.mgarmash.filex.data.db.AccountDao
import io.github.mgarmash.filex.data.db.AccountRow
import io.github.mgarmash.filex.data.db.encodeServerInfoJson
import io.github.mgarmash.filex.data.db.toServerAccount
import io.github.mgarmash.filex.data.secure.TokenStore
import io.github.mgarmash.filex.data.settings.PendingAuth
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.model.Account
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.ServerAccount
import io.github.mgarmash.filex.model.ServerInfo
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.X509Certificate
import java.util.UUID
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

typealias FilexApiFactory = (baseUrl: String, tokenProvider: () -> String?) -> FilexApi

sealed interface AuthState {
    data object SignedOut : AuthState
    data class SignedIn(val accountId: AccountId, val account: Account, val serverInfo: ServerInfo) : AuthState
    data class Reauthenticate(val accountId: AccountId, val account: Account) : AuthState
}

enum class ServerCheckErrorKind {
    INVALID_URL,
    UNREACHABLE,
    TLS,
    NOT_FILEX,
}

data class ServerCheckFailure(
    val kind: ServerCheckErrorKind,
    val serverUrl: String,
    val tlsIssuer: String? = null,
    val detail: String? = null,
)

sealed interface ServerCheckResult {
    data class Success(
        val serverUrl: String,
        val serverInfo: ServerInfo,
        val oldServerWarning: Boolean,
    ) : ServerCheckResult

    data class Failure(val failure: ServerCheckFailure) : ServerCheckResult
}

sealed interface AuthResult {
    data class Success(val accountId: AccountId) : AuthResult
    data object TokenRejected : AuthResult
    data object DifferentUser : AuthResult
    data object DuplicateAccount : AuthResult
    data object StateMismatch : AuthResult
    data object AttemptExpired : AuthResult
    data class ServerCheckFailed(val failure: ServerCheckFailure) : AuthResult
    data class Failed(val detail: String?) : AuthResult
}

private data class CredentialState(
    val hasToken: Boolean,
    val reauthenticate: Boolean,
)

/** Account directory and authentication facade. Every credential and server operation is account-scoped. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountRepository(
    private val settingsStore: SettingsStore,
    private val tokenStore: TokenStore,
    private val apiFactory: FilexApiFactory,
    private val accountDaoProvider: () -> AccountDao,
    private val cancelWork: suspend (AccountId) -> Unit = {},
    private val wipeLocalData: suspend (AccountId) -> Unit = {},
    private val beforeSignOut: suspend (AccountId) -> Unit = {},
    private val onSignedIn: suspend (AccountId, FilexApi) -> Unit = { _, _ -> },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val accountIdGenerator: () -> AccountId = { AccountId(UUID.randomUUID().toString()) },
    scope: CoroutineScope,
) {
    private val credentialStates = MutableStateFlow<Map<AccountId, CredentialState>>(emptyMap())
    private val _browserAuthResults = MutableSharedFlow<AuthResult>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val _signingOutAccountIds = MutableStateFlow<Set<AccountId>>(emptySet())

    /** Accounts currently being removed. Enqueue entry points must treat them as unavailable. */
    val signingOutAccountIds: StateFlow<Set<AccountId>> = _signingOutAccountIds.asStateFlow()

    private val accountRows = accountDaoProvider().observeAll()
        .map { rows -> rows.filter { it.serverUrl.isNotBlank() }.map(AccountRow::toServerAccount) }

    private val _initialized = MutableStateFlow(false)
    val initialized: StateFlow<Boolean> = _initialized.asStateFlow()

    val onboardingDone: StateFlow<Boolean> = settingsStore.onboardingDone
        .stateIn(scope, SharingStarted.Eagerly, false)

    val pendingAuth: Flow<PendingAuth?> = settingsStore.pendingAuth

    /** Browser-attempt completions, including callbacks completed outside any onboarding composable. */
    val browserAuthResults = _browserAuthResults.asSharedFlow()

    init {
        scope.launch {
            val accounts = accountDaoProvider().observeAll().first().filter { it.serverUrl.isNotBlank() }
            credentialStates.value = accounts.associate { row ->
                row.id to CredentialState(
                    hasToken = tokenStore.read(row.id) != null,
                    reauthenticate = false,
                )
            }
            _initialized.value = true
        }
    }

    fun observeAccounts(): Flow<List<ServerAccount>> = accountRows

    fun observeAuthState(accountId: AccountId): Flow<AuthState> = combine(
        accountRows,
        credentialStates,
    ) { accounts, credentials ->
        authStateFor(accounts.firstOrNull { it.id == accountId }, credentials[accountId])
    }

    fun observeAuthStates(): Flow<Map<AccountId, AuthState>> = combine(
        accountRows,
        credentialStates,
    ) { accounts, credentials ->
        accounts.associate { account -> account.id to authStateFor(account, credentials[account.id]) }
    }

    suspend fun rename(accountId: AccountId, displayName: String?) {
        val row = accountDaoProvider().get(accountId) ?: throw IllegalArgumentException("account does not exist")
        accountDaoProvider().upsert(row.copy(displayName = displayName?.trim()?.takeUnless { it.isEmpty() }))
    }

    suspend fun markUnauthorized(accountId: AccountId) {
        credentialStates.update { current ->
            val existing = current[accountId] ?: CredentialState(hasToken = true, reauthenticate = false)
            current + (accountId to existing.copy(reauthenticate = true))
        }
    }

    suspend fun refreshServerInfo(accountId: AccountId) {
        val row = accountDaoProvider().get(accountId) ?: return
        try {
            val serverInfo = apiFactory(row.serverUrl, tokenProvider(accountId)).capabilities()
            accountDaoProvider().upsert(
                row.copy(
                    serverInfoJson = encodeServerInfoJson(serverInfo),
                    serverInfoFetchedAt = nowMillis(),
                ),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: UnauthorizedException) {
            markUnauthorized(accountId)
        } catch (error: IOException) {
            // Capabilities are refreshed opportunistically; the cached copy remains authoritative.
        }
    }

    suspend fun refreshAccount(accountId: AccountId) {
        val row = accountDaoProvider().get(accountId) ?: return
        try {
            val client = apiFactory(row.serverUrl, tokenProvider(accountId))
            val profile = client.me()
            val serverInfo = client.capabilities()
            accountDaoProvider().upsert(
                row.copy(
                    userId = profile.userId,
                    email = profile.email,
                    username = profile.username,
                    locale = profile.locale,
                    serverInfoJson = encodeServerInfoJson(serverInfo),
                    serverInfoFetchedAt = nowMillis(),
                ),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: UnauthorizedException) {
            markUnauthorized(accountId)
        } catch (error: IOException) {
            // A pull-to-refresh network failure leaves the cached account visible.
        }
    }

    suspend fun checkServer(rawUrl: String): ServerCheckResult {
        val normalized = try {
            FilexClient.normalizeBaseUrl(rawUrl)
        } catch (error: IllegalArgumentException) {
            return ServerCheckResult.Failure(
                ServerCheckFailure(
                    kind = ServerCheckErrorKind.INVALID_URL,
                    serverUrl = rawUrl.trim(),
                    detail = error.message,
                ),
            )
        }
        val client = apiFactory(normalized) { null }

        val healthy = try {
            client.health()
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            return ServerCheckResult.Failure(classifyServerFailure(error, normalized))
        }
        if (!healthy) {
            return ServerCheckResult.Failure(
                ServerCheckFailure(ServerCheckErrorKind.NOT_FILEX, normalized),
            )
        }

        val serverInfo = try {
            client.capabilities()
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            return ServerCheckResult.Failure(classifyServerFailure(error, normalized))
        }
        return ServerCheckResult.Success(
            serverUrl = normalized,
            serverInfo = serverInfo,
            oldServerWarning = isReleaseBefore062(serverInfo.release),
        )
    }

    suspend fun beginAddAccount(serverUrl: String): PendingAuth {
        val normalized = FilexClient.normalizeBaseUrl(serverUrl)
        return beginBrowserAuth(normalized, accountId = null)
    }

    suspend fun beginReauthenticate(accountId: AccountId): PendingAuth {
        val row = accountDaoProvider().get(accountId) ?: throw IllegalArgumentException("account does not exist")
        return beginBrowserAuth(row.serverUrl, accountId)
    }

    private suspend fun beginBrowserAuth(serverUrl: String, accountId: AccountId?): PendingAuth {
        val attempt = PkceAttempt.generate()
        val pending = PendingAuth(
            state = attempt.state,
            verifier = attempt.verifier,
            serverUrl = serverUrl,
            createdAt = nowMillis(),
            accountId = accountId,
        )
        settingsStore.setPendingAuth(pending)
        return pending
    }

    suspend fun completeBrowserSignIn(state: String, code: String): AuthResult {
        val pending = settingsStore.pendingAuth.first() ?: return AuthResult.StateMismatch
        if (pending.state != state) return AuthResult.StateMismatch
        if (isPendingAuthExpired(pending)) {
            settingsStore.setPendingAuth(null)
            return AuthResult.AttemptExpired
        }

        val result = try {
            val token = apiFactory(pending.serverUrl) { null }
                .exchangeDesktopCode(state = state, code = code.trim(), verifier = pending.verifier)
            validateAndSaveToken(pending.serverUrl, token, pending.accountId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            AuthResult.Failed(error.message)
        } finally {
            settingsStore.setPendingAuth(null)
        }
        _browserAuthResults.tryEmit(result)
        return result
    }

    suspend fun signInWithToken(serverUrl: String, token: String, reauthenticateAccountId: AccountId? = null): AuthResult =
        validateAndSaveToken(serverUrl, token.trim(), reauthenticateAccountId)

    private suspend fun validateAndSaveToken(serverUrl: String, token: String, reauthenticateAccountId: AccountId?): AuthResult {
        if (token.isEmpty()) return AuthResult.TokenRejected
        val check = checkServer(serverUrl)
        val success = when (check) {
            is ServerCheckResult.Failure -> return AuthResult.ServerCheckFailed(check.failure)
            is ServerCheckResult.Success -> check
        }

        val client = apiFactory(success.serverUrl) { token }
        val profile = try {
            client.me()
        } catch (error: CancellationException) {
            throw error
        } catch (error: UnauthorizedException) {
            return AuthResult.TokenRejected
        } catch (error: IOException) {
            return AuthResult.Failed(error.message)
        }

        val dao = accountDaoProvider()
        val existingForReauth = reauthenticateAccountId?.let { dao.get(it) }
        if (reauthenticateAccountId != null && existingForReauth == null) {
            return AuthResult.Failed("account does not exist")
        }
        if (existingForReauth != null && existingForReauth.userId != profile.userId) {
            return AuthResult.DifferentUser
        }

        val existingIdentity = dao.getByServerAndUser(success.serverUrl, profile.userId)
        if (reauthenticateAccountId == null && existingIdentity != null) {
            return AuthResult.DuplicateAccount
        }
        val accountId = reauthenticateAccountId ?: existingIdentity?.id ?: accountIdGenerator()
        val existing = existingForReauth ?: existingIdentity
        val now = nowMillis()
        dao.upsert(
            AccountRow(
                id = accountId,
                serverUrl = success.serverUrl,
                userId = profile.userId,
                email = profile.email,
                username = profile.username,
                locale = profile.locale,
                displayName = existing?.displayName,
                serverInfoJson = encodeServerInfoJson(success.serverInfo),
                serverInfoFetchedAt = now,
                createdAt = existing?.createdAt?.takeIf { it > 0L } ?: now,
                lastUsedAt = now,
            ),
        )
        tokenStore.save(accountId, token)
        credentialStates.update { current ->
            current + (accountId to CredentialState(hasToken = true, reauthenticate = false))
        }
        settingsStore.setOnboardingDone(true)

        try {
            onSignedIn(accountId, client)
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            // Notification baseline setup must not turn a valid sign-in into a failure.
        }
        return AuthResult.Success(accountId)
    }

    suspend fun clearPendingAuth() {
        settingsStore.setPendingAuth(null)
    }

    fun isPendingAuthExpired(pendingAuth: PendingAuth): Boolean =
        nowMillis() - pendingAuth.createdAt >= PENDING_AUTH_TTL_MILLIS

    suspend fun signOut(accountId: AccountId) {
        if (_signingOutAccountIds.value.contains(accountId)) return
        _signingOutAccountIds.update { current -> current + accountId }
        try {
            try {
                try {
                    cancelWork(accountId)
                } finally {
                    beforeSignOut(accountId)
                }
            } finally {
                tokenStore.clear(accountId)
                wipeLocalData(accountId)
            }
        } finally {
            if (settingsStore.lastShareAccountId.first() == accountId) {
                settingsStore.setLastShareAccount(null)
            }
            settingsStore.clearServerLocation(accountId)
            credentialStates.update { current -> current - accountId }
            _signingOutAccountIds.update { current -> current - accountId }
        }
    }

    fun isSigningOut(accountId: AccountId): Boolean = _signingOutAccountIds.value.contains(accountId)

    private fun authStateFor(account: ServerAccount?, credentialState: CredentialState?): AuthState {
        if (account == null) return AuthState.SignedOut
        val profile = Account(
            userId = account.userId,
            email = account.email,
            username = account.username,
            locale = account.locale,
        )
        val serverInfo = account.serverInfo
        return if (serverInfo != null && credentialState?.hasToken == true && !credentialState.reauthenticate) {
            AuthState.SignedIn(account.id, profile, serverInfo)
        } else {
            AuthState.Reauthenticate(account.id, profile)
        }
    }

    private fun tokenProvider(accountId: AccountId): () -> String? = {
        runBlocking { tokenStore.read(accountId) }
    }

    private fun classifyServerFailure(error: IOException, serverUrl: String): ServerCheckFailure {
        if (error.hasCause<SSLHandshakeException>()) {
            return ServerCheckFailure(
                kind = ServerCheckErrorKind.TLS,
                serverUrl = serverUrl,
                tlsIssuer = certificateIssuer(error),
                detail = error.message,
            )
        }
        if (error is FilexApiException) {
            return ServerCheckFailure(
                kind = ServerCheckErrorKind.NOT_FILEX,
                serverUrl = serverUrl,
                detail = error.message,
            )
        }
        val unreachable = error.hasCause<UnknownHostException>() ||
            error.hasCause<ConnectException>() ||
            error.hasCause<SocketTimeoutException>() ||
            error.hasCause<NoRouteToHostException>()
        return ServerCheckFailure(
            kind = if (unreachable) ServerCheckErrorKind.UNREACHABLE else ServerCheckErrorKind.NOT_FILEX,
            serverUrl = serverUrl,
            detail = error.message,
        )
    }

    private fun certificateIssuer(error: Throwable): String? {
        var current: Throwable? = error
        while (current != null) {
            val validator = current as? CertPathValidatorException
            if (validator != null) {
                val certificate = validator.certPath?.certificates?.lastOrNull() as? X509Certificate
                return certificate?.issuerX500Principal?.name
            }
            current = current.cause
        }
        return null
    }

    private inline fun <reified T : Throwable> Throwable.hasCause(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            if (current is T) return true
            current = current.cause
        }
        return false
    }

    companion object {
        const val PENDING_AUTH_TTL_MILLIS: Long = 10L * 60L * 1000L

        fun isReleaseBefore062(release: String): Boolean {
            val parts = release.removePrefix("v")
                .split('.')
                .map { part -> part.takeWhile { it.isDigit() }.toIntOrNull() }
            val major = parts.getOrNull(0) ?: return false
            val minor = parts.getOrNull(1) ?: 0
            return major == 0 && minor < 62
        }
    }
}
