package io.github.mgarmash.filex.data.repo

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.data.db.PinKind
import io.github.mgarmash.filex.data.db.PinRow
import io.github.mgarmash.filex.data.secure.EncryptedSecret
import io.github.mgarmash.filex.data.secure.SecretCipher
import io.github.mgarmash.filex.data.secure.TokenStore
import io.github.mgarmash.filex.data.settings.PendingAuth
import io.github.mgarmash.filex.data.settings.BrowseSort
import io.github.mgarmash.filex.data.settings.BrowseSortDirection
import io.github.mgarmash.filex.data.settings.BrowseSortField
import io.github.mgarmash.filex.data.settings.NotificationCategory
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.data.settings.SyncInterval
import io.github.mgarmash.filex.data.settings.Theme
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import java.io.File
import java.security.GeneralSecurityException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AccountRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val validTokens = mutableSetOf("good-token", "browser-token", "new-token")
    private var meUserId = 7L
    private val tokenUserIds = mutableMapOf<String, Long>()
    private var lastExchangeBody: String? = null

    @Before
    fun startServer() {
        validTokens.clear()
        validTokens += setOf("good-token", "browser-token", "new-token")
        meUserId = 7L
        tokenUserIds.clear()
        lastExchangeBody = null
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val token = request.getHeader("Authorization")?.removePrefix("Bearer ")
                if (token != null && token !in validTokens) return unauthorized()
                return when (request.path?.substringBefore('?')) {
                    "/healthz" -> json(200, """{"status":"ok"}""")
                    "/api/capabilities" -> json(
                        200,
                        """{"release":"v0.62.1","version":"0.62.1","chunk_size":8388608,""" +
                            """"max_upload_size":10737418240,"share_max_ttl_days":7,"search_enabled":true}""",
                    )
                    "/api/auth/me" -> when (token) {
                        null -> unauthorized()
                        else -> json(
                            200,
                            """{"user":{"id":${tokenUserIds[token] ?: meUserId},"email":"user@example.com","username":"user","locale":"en"}}""",
                        )
                    }
                    "/api/auth/desktop/exchange" -> {
                        lastExchangeBody = request.body.readUtf8()
                        json(200, """{"token":"browser-token","email":"user@example.com"}""")
                    }
                    else -> json(404, """{"error":"not found"}""")
                }
            }
        }
        server.start()
    }

    @After
    fun stopServer() {
        server.shutdown()
    }

    @Test
    fun invalidServerUrlsAreRejectedBeforeNetworkUse() = runTest {
        val (settings, tokens) = newStores(backgroundScope)
        val repository = newRepository(backgroundScope, settings, tokens)
        advanceUntilIdle()

        val result = repository.checkServer("not a url")

        val failure = (result as ServerCheckResult.Failure).failure
        assertEquals(ServerCheckErrorKind.INVALID_URL, failure.kind)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun capabilitiesAreParsedAndServerUrlIsNormalised() = runTest {
        val (settings, tokens) = newStores(backgroundScope)
        val repository = newRepository(backgroundScope, settings, tokens)
        advanceUntilIdle()

        val result = repository.checkServer(server.url("/").toString())

        val success = result as ServerCheckResult.Success
        assertEquals(server.url("/").toString().removeSuffix("/"), success.serverUrl)
        assertEquals("v0.62.1", success.serverInfo.release)
        assertEquals(8L * 1024 * 1024, success.serverInfo.chunkSize)
        assertEquals(7, success.serverInfo.shareMaxTtlDays)
        assertTrue(success.serverInfo.searchEnabled)
        assertFalse(success.oldServerWarning)
    }

    @Test
    fun malformedCapabilitiesMeanTheEndpointIsNotFilex() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/healthz" -> json(200, """{"status":"ok"}""")
                "/api/capabilities" -> json(200, """{"unexpected":true""")
                else -> json(404, """{"error":"not found"}""")
            }
        }
        val (settings, tokens) = newStores(backgroundScope)
        val repository = newRepository(backgroundScope, settings, tokens)
        advanceUntilIdle()

        val result = repository.checkServer(server.url("/").toString())

        val failure = (result as ServerCheckResult.Failure).failure
        assertEquals(ServerCheckErrorKind.NOT_FILEX, failure.kind)
    }

    @Test
    fun browserExchangeSuccessSavesTokenAccountAndServerInfo() = runTest {
        val (settings, tokens) = newStores(backgroundScope)
        val repository = newRepository(backgroundScope, settings, tokens)
        advanceUntilIdle()
        val baseUrl = server.url("/").toString().removeSuffix("/")

        repository.beginAddAccount(baseUrl)
        val pending = settings.pendingAuth.first()!!
        val emittedResult = backgroundScope.async { repository.browserAuthResults.first() }
        val result = repository.completeBrowserSignIn(pending.state, "manual-code")

        assertAuthSuccess(result)
        assertEquals(result, emittedResult.await())
        val account = repository.observeAccounts().first().single()
        val state = repository.observeAuthState(account.id).first() as AuthState.SignedIn
        assertEquals(7L, state.account.userId)
        assertEquals("v0.62.1", state.serverInfo.release)
        assertEquals("browser-token", tokens.read(state.accountId))
        assertEquals(baseUrl, account.serverUrl)
        assertTrue(settings.onboardingDone.first())
        assertNull(settings.pendingAuth.first())
        assertTrue(lastExchangeBody.orEmpty().contains("\"state\":\"${pending.state}\""))
        assertTrue(lastExchangeBody.orEmpty().contains("\"verifier\":\"${pending.verifier}\""))
    }

    @Test
    fun callbackWithMismatchedStateIsIgnored() = runTest {
        val (settings, tokens) = newStores(backgroundScope)
        val repository = newRepository(backgroundScope, settings, tokens)
        advanceUntilIdle()
        repository.beginAddAccount(server.url("/").toString())
        val pending = settings.pendingAuth.first()!!

        val result = repository.completeBrowserSignIn("wrong-state", "manual-code")

        assertEquals(AuthResult.StateMismatch, result)
        assertEquals(pending, settings.pendingAuth.first())
        assertTrue(repository.observeAccounts().first().isEmpty())
    }

    @Test
    fun expiredBrowserAttemptIsDiscarded() = runTest {
        var now = 1_000L
        val (settings, tokens) = newStores(backgroundScope)
        val repository = newRepository(backgroundScope, settings, tokens, nowMillis = { now })
        advanceUntilIdle()
        repository.beginAddAccount(server.url("/").toString())
        val pending = settings.pendingAuth.first()!!
        now = pending.createdAt + AccountRepository.PENDING_AUTH_TTL_MILLIS

        val result = repository.completeBrowserSignIn(pending.state, "manual-code")

        assertEquals(AuthResult.AttemptExpired, result)
        assertNull(settings.pendingAuth.first())
        assertTrue(repository.observeAccounts().first().isEmpty())
    }

    @Test
    fun a401PutsASignedInAccountIntoReauthenticate() = runTest {
        val (settings, tokens) = newStores(backgroundScope)
        val repository = newRepository(backgroundScope, settings, tokens)
        advanceUntilIdle()
        assertAuthSuccess(repository.signInWithToken(server.url("/").toString(), "good-token"))
        advanceUntilIdle()
        val account = repository.observeAccounts().first().single()
        val signedIn = awaitAuthState<AuthState.SignedIn>(repository, account.id)
        val accountId = signedIn.accountId

        validTokens.remove("good-token")
        repository.refreshAccount(accountId)
        advanceUntilIdle()

        assertEquals(AuthState.Reauthenticate(accountId, signedIn.account), awaitAuthState<AuthState.Reauthenticate>(repository, accountId))
    }

    @Test
    fun a401OnOneAccountDoesNotMarkAnotherAccountForReauthentication() = runTest {
        val (settings, tokens) = newStores(backgroundScope)
        val repository = newRepository(backgroundScope, settings, tokens)
        advanceUntilIdle()
        tokenUserIds["good-token"] = 7L
        tokenUserIds["new-token"] = 8L

        assertAuthSuccess(repository.signInWithToken(server.url("/").toString(), "good-token"))
        advanceUntilIdle()
        val firstAccount = repository.observeAccounts().first().single { it.userId == 7L }
        assertAuthSuccess(repository.signInWithToken(server.url("/").toString(), "new-token"))
        advanceUntilIdle()
        val secondAccount = repository.observeAccounts().first().single { it.userId == 8L }

        validTokens.remove("good-token")
        repository.refreshAccount(firstAccount.id)
        advanceUntilIdle()

        assertTrue(repository.observeAuthState(firstAccount.id).first() is AuthState.Reauthenticate)
        val secondState = repository.observeAuthState(secondAccount.id).first()
        assertTrue(secondState is AuthState.SignedIn)
        assertEquals(secondAccount.id, (secondState as AuthState.SignedIn).accountId)
        assertEquals("new-token", tokens.read(secondAccount.id))
    }

    @Test
    fun browserReauthenticationTargetsOnlyTheRequestedAccount() = runTest {
        val (settings, tokens) = newStores(backgroundScope)
        val repository = newRepository(backgroundScope, settings, tokens)
        advanceUntilIdle()
        tokenUserIds["good-token"] = 7L
        tokenUserIds["new-token"] = 8L
        assertAuthSuccess(repository.signInWithToken(server.url("/").toString(), "good-token"))
        assertAuthSuccess(repository.signInWithToken(server.url("/").toString(), "new-token"))
        advanceUntilIdle()
        val first = repository.observeAccounts().first().single { it.userId == 7L }
        val second = repository.observeAccounts().first().single { it.userId == 8L }
        val pending = repository.beginReauthenticate(first.id)
        assertEquals(first.id, settings.pendingAuth.first()?.accountId)
        val result = repository.completeBrowserSignIn(pending.state, "manual-code")

        assertAuthSuccess(result)
        assertEquals("browser-token", tokens.read(first.id))
        assertEquals("new-token", tokens.read(second.id))
        assertTrue(repository.observeAuthState(first.id).first() is AuthState.SignedIn)
        assertTrue(repository.observeAuthState(second.id).first() is AuthState.SignedIn)
    }

    @Test
    fun reauthenticationWithADifferentUserIsRefused() = runTest {
        val (settings, tokens) = newStores(backgroundScope)
        val repository = newRepository(backgroundScope, settings, tokens)
        advanceUntilIdle()
        assertAuthSuccess(repository.signInWithToken(server.url("/").toString(), "good-token"))
        advanceUntilIdle()
        validTokens.remove("good-token")
        val signedInAccount = repository.observeAccounts().first().single()
        val signedIn = awaitAuthState<AuthState.SignedIn>(repository, signedInAccount.id)
        repository.refreshServerInfo(signedIn.accountId)
        assertTrue(awaitAuthState<AuthState.Reauthenticate>(repository, signedIn.accountId).accountId == signedIn.accountId)

        meUserId = 8L
        val result = repository.signInWithToken(server.url("/").toString(), "new-token", signedIn.accountId)

        assertEquals(AuthResult.DifferentUser, result)
        assertEquals("good-token", tokens.read(signedIn.accountId))
        assertTrue(awaitAuthState<AuthState.Reauthenticate>(repository, signedIn.accountId).accountId == signedIn.accountId)
    }

    @Test
    fun signOutCancelsWorkAndWipesAccountTokenDataAndSettings() = runTest {
        val database = newTestDatabase(RuntimeEnvironment.getApplication())
        val (settings, tokens) = newStores(backgroundScope)
        var cancelledAccount: io.github.mgarmash.filex.model.AccountId? = null
        val repository = newRepository(
            backgroundScope,
            settings,
            tokens,
            cancelWork = { cancelledAccount = it },
            wipeLocalData = { database.accountDao().delete(it) },
            database = database,
        )
        advanceUntilIdle()
        assertAuthSuccess(repository.signInWithToken(server.url("/").toString(), "good-token"))
        advanceUntilIdle()
        val signedInAccount = repository.observeAccounts().first().single()
        val signedIn = awaitAuthState<AuthState.SignedIn>(repository, signedInAccount.id)
        database.pinDao().insert(PinRow(accountId = signedIn.accountId, remotePath = "Files://", kind = PinKind.DIR, createdAt = 1L))

        repository.signOut(signedIn.accountId)
        advanceUntilIdle()

        assertEquals(signedIn.accountId, cancelledAccount)
        assertNull(tokens.read(signedIn.accountId))
        assertEquals(AuthState.SignedOut, repository.observeAuthState(signedIn.accountId).first())
        assertTrue(repository.observeAccounts().first().isEmpty())
        assertTrue(database.pinDao().observeAll().first().isEmpty())
        database.close()
    }


    @Test
    fun addingTheSameNormalizedServerAndUserIsRejectedAsDuplicate() = runTest {
        val (settings, tokens) = newStores(backgroundScope)
        val repository = newRepository(backgroundScope, settings, tokens)
        advanceUntilIdle()
        val baseUrl = server.url("/").toString()

        assertAuthSuccess(repository.signInWithToken(baseUrl, "good-token"))
        advanceUntilIdle()
        val accountId = repository.observeAccounts().first().single().id

        val duplicate = repository.signInWithToken("$baseUrl/", "new-token")

        assertEquals(AuthResult.DuplicateAccount, duplicate)
        assertEquals("good-token", tokens.read(accountId))
        assertEquals(1, repository.observeAccounts().first().size)
    }

    @Test
    fun renameUpdatesOnlyUiAccountMetadata() = runTest {
        val (settings, tokens) = newStores(backgroundScope)
        val cancelled = mutableListOf<io.github.mgarmash.filex.model.AccountId>()
        val repository = newRepository(
            backgroundScope,
            settings,
            tokens,
            cancelWork = { cancelled += it },
            nowMillis = { 1_000L },
        )
        advanceUntilIdle()
        tokenUserIds["good-token"] = 7L
        tokenUserIds["new-token"] = 8L
        assertAuthSuccess(repository.signInWithToken(server.url("/").toString(), "good-token"))
        assertAuthSuccess(repository.signInWithToken(server.url("/").toString(), "new-token"))
        advanceUntilIdle()
        val first = repository.observeAccounts().first().single { it.userId == 7L }
        val second = repository.observeAccounts().first().single { it.userId == 8L }

        repository.rename(first.id, "  Work files  ")
        repository.rename(second.id, "   ")

        val updatedFirst = repository.observeAccounts().first().single { it.id == first.id }
        val updatedSecond = repository.observeAccounts().first().single { it.id == second.id }
        assertEquals("Work files", updatedFirst.displayName)
        assertNull(updatedSecond.displayName)
        assertEquals("good-token", tokens.read(first.id))
        assertEquals("new-token", tokens.read(second.id))
        assertTrue(cancelled.isEmpty())
    }

    @Test
    fun signingOutOneAccountLeavesTheOtherAccountAndClearsOnlyItsDefaults() = runTest {
        val database = newTestDatabase(RuntimeEnvironment.getApplication())
        val (settings, tokens) = newStores(backgroundScope)
        val events = mutableListOf<String>()
        val repository = newRepository(
            backgroundScope,
            settings,
            tokens,
            cancelWork = { events += "cancel:${it.value}" },
            beforeSignOut = { events += "push:${it.value}" },
            wipeLocalData = {
                events += "wipe:${it.value}"
                database.accountDao().delete(it)
            },
            database = database,
        )
        advanceUntilIdle()
        tokenUserIds["good-token"] = 7L
        tokenUserIds["new-token"] = 8L
        assertAuthSuccess(repository.signInWithToken(server.url("/").toString(), "good-token"))
        assertAuthSuccess(repository.signInWithToken(server.url("/").toString(), "new-token"))
        advanceUntilIdle()
        val first = repository.observeAccounts().first().single { it.userId == 7L }
        val second = repository.observeAccounts().first().single { it.userId == 8L }
        settings.setLastShareAccount(second.id)
        settings.setServerLocation(second.id, "Files://Docs")
        settings.setServerLocation(first.id, "Files://Docs")
        settings.setSyncInterval(SyncInterval.M15)
        settings.setWifiOnly(true)
        settings.setTransfers(4)
        settings.setNotificationCategories(setOf(NotificationCategory.COMMENTS))
        settings.setTheme(Theme.DARK)
        settings.setBrowseSort(BrowseSort(BrowseSortField.SIZE, BrowseSortDirection.DESCENDING))

        repository.signOut(second.id)
        advanceUntilIdle()

        assertEquals(
            listOf("cancel:${second.id.value}", "push:${second.id.value}", "wipe:${second.id.value}"),
            events,
        )
        assertNull(settings.lastShareAccountId.first())
        assertTrue(settings.serverLocations.first().containsKey(first.id))
        assertFalse(settings.serverLocations.first().containsKey(second.id))
        assertNull(tokens.read(second.id))
        assertEquals("good-token", tokens.read(first.id))
        assertEquals(listOf(first.id), repository.observeAccounts().first().map { it.id })
        assertEquals(SyncInterval.M15, settings.syncInterval.first())
        assertEquals(true, settings.wifiOnly.first())
        assertEquals(4, settings.transfers.first())
        assertEquals(setOf(NotificationCategory.COMMENTS), settings.notificationCategories.first())
        assertEquals(Theme.DARK, settings.theme.first())
        assertEquals(BrowseSort(BrowseSortField.SIZE, BrowseSortDirection.DESCENDING), settings.browseSort.first())
        database.close()
    }

    private fun assertAuthSuccess(result: AuthResult) {
        assertTrue("expected sign-in success but was $result", result is AuthResult.Success)
    }

    private fun newStores(scope: CoroutineScope): Pair<SettingsStore, TokenStore> {
        val suffix = System.nanoTime()
        val settings = SettingsStore(testDataStore(File(temporaryFolder.root, "settings-$suffix.preferences_pb"), scope))
        val tokens = TokenStore(
            testDataStore(File(temporaryFolder.root, "secure-$suffix.preferences_pb"), scope),
            FakeSecretCipher(),
        )
        return settings to tokens
    }

    private fun newRepository(
        scope: CoroutineScope,
        settings: SettingsStore,
        tokens: TokenStore,
        cancelWork: suspend (io.github.mgarmash.filex.model.AccountId) -> Unit = {},
        beforeSignOut: suspend (io.github.mgarmash.filex.model.AccountId) -> Unit = {},
        wipeLocalData: suspend (io.github.mgarmash.filex.model.AccountId) -> Unit = {},
        nowMillis: () -> Long = System::currentTimeMillis,
        database: FilexDatabase = newTestDatabase(RuntimeEnvironment.getApplication()),
    ): AccountRepository {
        return AccountRepository(
        settingsStore = settings,
        tokenStore = tokens,
        apiFactory = { baseUrl, tokenProvider ->
            FilexClient(
                FilexClient.Config(
                    baseUrl = baseUrl,
                    tokenProvider = tokenProvider,
                    userAgent = "filex-android-test",
                    okHttp = OkHttpClient(),
                ),
            )
        },
        accountDaoProvider = { database.accountDao() },
        cancelWork = cancelWork,
        beforeSignOut = beforeSignOut,
        wipeLocalData = wipeLocalData,
        nowMillis = nowMillis,
        scope = scope,
    )
    }

    private suspend inline fun <reified T : AuthState> awaitAuthState(
        repository: AccountRepository,
        accountId: AccountId,
    ): T = withTimeout(3_000) {
        repository.observeAuthState(accountId).first { it is T } as T
    }

    private fun testDataStore(file: File, scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file },
        )

    private fun json(status: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(status)
        .addHeader("Content-Type", "application/json")
        .setBody(body)

    private fun unauthorized(): MockResponse = json(401, """{"error":"unauthorized"}""")

    private class FakeSecretCipher : SecretCipher {
        override fun encrypt(plaintext: ByteArray): EncryptedSecret =
            EncryptedSecret(
                ciphertext = plaintext.reversedArray() + INTEGRITY_BYTE,
                iv = byteArrayOf(1, 2, 3),
            )

        override fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray {
            if (!iv.contentEquals(byteArrayOf(1, 2, 3)) || ciphertext.lastOrNull() != INTEGRITY_BYTE) {
                throw GeneralSecurityException("fake authentication failure")
            }
            return ciphertext.copyOfRange(0, ciphertext.size - 1).reversedArray()
        }

        private companion object {
            const val INTEGRITY_BYTE: Byte = 0x55
        }
    }
}
