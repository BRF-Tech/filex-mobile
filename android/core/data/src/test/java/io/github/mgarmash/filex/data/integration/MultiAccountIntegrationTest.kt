package io.github.mgarmash.filex.data.integration

import io.github.mgarmash.filex.api.FilexApi
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.api.UnauthorizedException
import io.github.mgarmash.filex.api.upload.Uploader
import io.github.mgarmash.filex.data.AccountWipe
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.NotifStateRow
import io.github.mgarmash.filex.data.db.PinKind
import io.github.mgarmash.filex.data.db.PinRow
import io.github.mgarmash.filex.data.db.TransferDirection
import io.github.mgarmash.filex.data.db.TransferPurpose
import io.github.mgarmash.filex.data.db.TransferRow
import io.github.mgarmash.filex.data.db.TransferState
import io.github.mgarmash.filex.data.db.newTestDatabase
import io.github.mgarmash.filex.data.repo.AccountRepository
import io.github.mgarmash.filex.data.repo.NotificationRepository
import io.github.mgarmash.filex.data.repo.RoomUploadBookmarkStore
import io.github.mgarmash.filex.data.settings.NotificationCategory
import io.github.mgarmash.filex.data.settings.SettingsStore
import io.github.mgarmash.filex.data.syncstore.ApiRemoteFs
import io.github.mgarmash.filex.data.syncstore.SyncRunner
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.RemoteFs
import io.github.mgarmash.filex.sync.RunMode
import io.github.mgarmash.filex.sync.RunStatus
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class MultiAccountIntegrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var db: FilexDatabase
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var storeScope: CoroutineScope
    private lateinit var settings: SettingsStore
    private val cleanup = mutableListOf<Pair<SyncIntegrationFixture, RemotePath>>()

    @Before
    fun setUp() {
        db = newTestDatabase(RuntimeEnvironment.getApplication())
        filesDir = temp.newFolder("files")
        cacheDir = temp.newFolder("cache")
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        settings = integrationSettingsStore(temp.newFile("settings.preferences_pb"), storeScope)
    }

    @After
    fun tearDown() {
        runBlocking {
            cleanup.forEach { (fixture, path) ->
                runCatching { fixture.api.delete(path) }
            }
        }
        db.close()
        storeScope.cancel()
    }

    @Test
    fun sameRemotePathPinnedOnBothServersKeepsDivergingMirrorsAndBaselinesIsolated() = runBlocking {
        val pair = preparePinnedPair(contentA = "server one\n", contentB = "server two has different bytes\n")
        val (first, second) = pair

        val resultA = async(Dispatchers.Default) { first.runner.run(first.accountId, first.pinId, RunMode.MANUAL) }
        val resultB = async(Dispatchers.Default) { second.runner.run(second.accountId, second.pinId, RunMode.MANUAL) }
        assertEquals(RunStatus.SUCCESS, resultA.await().status)
        assertEquals(RunStatus.SUCCESS, resultB.await().status)

        val mirrorA = File(first.localRoot, "shared.txt")
        val mirrorB = File(second.localRoot, "shared.txt")
        assertNotEquals(mirrorA.absolutePath, mirrorB.absolutePath)
        assertTrue(mirrorA.absolutePath.contains(first.accountId.value))
        assertTrue(mirrorB.absolutePath.contains(second.accountId.value))
        assertEquals("server one\n", mirrorA.readText())
        assertEquals("server two has different bytes\n", mirrorB.readText())
        assertEquals(1L, db.baselineDao().count(first.accountId, first.pinId))
        assertEquals(1L, db.baselineDao().count(second.accountId, second.pinId))
        assertTrue(db.baselineDao().load(first.accountId, first.pinId).all { it.accountId == first.accountId })
        assertTrue(db.baselineDao().load(second.accountId, second.pinId).all { it.accountId == second.accountId })

        first.fixture.putRemoteFile(first.root.child("shared.txt"), "server one updated\n".toByteArray())
        assertEquals(RunStatus.SUCCESS, first.runner.run(first.accountId, first.pinId, RunMode.MANUAL).status)
        assertEquals(RunStatus.SUCCESS, second.runner.run(second.accountId, second.pinId, RunMode.MANUAL).status)

        assertEquals("server one updated\n", mirrorA.readText())
        assertEquals("server two has different bytes\n", mirrorB.readText())
        assertEquals("server one updated\n", String(first.fixture.readRemoteFile(first.root.child("shared.txt"))))
        assertEquals("server two has different bytes\n", String(second.fixture.readRemoteFile(second.root.child("shared.txt"))))
    }

    @Test
    fun simultaneousSyncRunsAndTransfersStayOnTheirOwningServers() = runBlocking {
        val pair = preparePinnedPair(contentA = syncPayload("a", 256 * 1024), contentB = syncPayload("b", 256 * 1024))
        val (first, second) = pair
        val transferRootA = uniqueRoot("transfer-a")
        val transferRootB = uniqueRoot("transfer-b")
        first.api.mkdir(transferRootA)
        second.api.mkdir(transferRootB)
        cleanup.add(first.fixture to transferRootA)
        cleanup.add(second.fixture to transferRootB)
        val downloadA = transferRootA.child("download.bin")
        val downloadB = transferRootB.child("download.bin")
        val downloadBytesA = syncPayload("download-a", 128 * 1024).toByteArray()
        val downloadBytesB = syncPayload("download-b", 128 * 1024).toByteArray()
        first.fixture.putRemoteFile(downloadA, downloadBytesA)
        second.fixture.putRemoteFile(downloadB, downloadBytesB)

        val gateA = DownloadGate()
        val gateB = DownloadGate()
        val runnerA = gatedRunner(first, gateA)
        val runnerB = gatedRunner(second, gateB)
        val syncA = async(Dispatchers.Default) { runnerA.run(first.accountId, first.pinId, RunMode.MANUAL) }
        val syncB = async(Dispatchers.Default) { runnerB.run(second.accountId, second.pinId, RunMode.MANUAL) }
        withTimeout(15_000) {
            gateA.started.await()
            gateB.started.await()
        }

        val transferJobA = async(Dispatchers.Default) {
            first.api.uploadMultipart(
                transferRootA,
                "upload.bin",
                BytesUploadSource(syncPayload("upload-a", 128 * 1024).toByteArray()),
                "none",
            ) {}
            assertEquals(downloadBytesA.toList(), downloadBytes(first.api, downloadA).toList())
        }
        val transferJobB = async(Dispatchers.Default) {
            second.api.uploadMultipart(
                transferRootB,
                "upload.bin",
                BytesUploadSource(syncPayload("upload-b", 128 * 1024).toByteArray()),
                "none",
            ) {}
            assertEquals(downloadBytesB.toList(), downloadBytes(second.api, downloadB).toList())
        }
        transferJobA.await()
        transferJobB.await()
        gateA.release.complete(Unit)
        gateB.release.complete(Unit)

        assertEquals(RunStatus.SUCCESS, syncA.await().status)
        assertEquals(RunStatus.SUCCESS, syncB.await().status)
        assertEquals(syncPayload("a", 256 * 1024), File(first.localRoot, "shared.txt").readText())
        assertEquals(syncPayload("b", 256 * 1024), File(second.localRoot, "shared.txt").readText())
        assertTrue(first.fixture.remoteExists(transferRootA.child("upload.bin")))
        assertTrue(second.fixture.remoteExists(transferRootB.child("upload.bin")))
    }

    @Test
    fun stoppedServerDoesNotAffectHealthyAccountAndNeverDeletesEitherMirror() = runBlocking {
        val pair = preparePinnedPair(contentA = "offline a\n", contentB = "offline b\n")
        val (first, second) = pair
        assertEquals(RunStatus.SUCCESS, first.runner.run(first.accountId, first.pinId, RunMode.MANUAL).status)
        assertEquals(RunStatus.SUCCESS, second.runner.run(second.accountId, second.pinId, RunMode.MANUAL).status)
        val baselineBefore = db.baselineDao().load(first.accountId, first.pinId)
        first.fixture.putRemoteFile(first.root.child("added-after-baseline.txt"), "added a".toByteArray())
        second.fixture.putRemoteFile(second.root.child("added-after-baseline.txt"), "added b".toByteArray())

        first.server.stopContainer()
        try {
            val stopped = first.runner.run(first.accountId, first.pinId, RunMode.MANUAL)
            assertEquals(RunStatus.ERROR, stopped.status)
            assertEquals(baselineBefore, db.baselineDao().load(first.accountId, first.pinId))
            assertFalse(File(first.localRoot, "added-after-baseline.txt").exists())
            assertEquals("offline a\n", File(first.localRoot, "shared.txt").readText())

            val healthy = second.runner.run(second.accountId, second.pinId, RunMode.MANUAL)
            assertEquals(RunStatus.SUCCESS, healthy.status)
            assertEquals("added b", File(second.localRoot, "added-after-baseline.txt").readText())
        } finally {
            first.server.startContainer()
            first.server.waitHealthy(first.api)
        }

        val recovered = first.runner.run(first.accountId, first.pinId, RunMode.MANUAL)
        assertEquals(RunStatus.SUCCESS, recovered.status)
        assertEquals("added a", File(first.localRoot, "added-after-baseline.txt").readText())
        assertEquals("offline a\n", File(first.localRoot, "shared.txt").readText())
        assertEquals("offline b\n", File(second.localRoot, "shared.txt").readText())
    }

    @Test
    fun unauthorizedResponseIsAttributedOnlyToTheOwningAccountConnection() = runBlocking {
        val serverA = IntegrationServer.require()
        val serverB = IntegrationServer.require("FILEX_IT2")
        val unauthorizedA = AtomicInteger()
        val unauthorizedB = AtomicInteger()
        val badClientA = FilexClient(
            FilexClient.Config(
                baseUrl = serverA.baseUrl,
                tokenProvider = { "not-a-valid-token" },
                userAgent = "filex-android/multi-account-integration",
                okHttp = serverA.http,
                onUnauthorized = { unauthorizedA.incrementAndGet() },
            ),
        )
        val healthyClientB = FilexClient(
            FilexClient.Config(
                baseUrl = serverB.baseUrl,
                tokenProvider = { serverB.token },
                userAgent = "filex-android/multi-account-integration",
                okHttp = serverB.http,
                onUnauthorized = { unauthorizedB.incrementAndGet() },
            ),
        )

        try {
            badClientA.me()
            fail("a bad token must fail as unauthorized")
        } catch (_: UnauthorizedException) {
        }
        val profileB = healthyClientB.me()

        assertEquals(1, unauthorizedA.get())
        assertEquals(0, unauthorizedB.get())
        assertEquals("admin@local", profileB.email)
    }

    @Test
    fun overlappingBellIdsHaveIndependentPollingAndMarkReadState() = runBlocking {
        val pair = preparePinnedPair(contentA = "bell a\n", contentB = "bell b\n")
        val (first, second) = pair
        settings.setNotificationCategories(NotificationCategory.entries.toSet())
        val repository = NotificationRepository(
            notifStateDaoProvider = { db.notifStateDao() },
            shownNotificationDaoProvider = { db.shownNotificationDao() },
            settingsStore = settings,
            apiProvider = { accountId ->
                when (accountId) {
                    first.accountId -> first.api
                    second.accountId -> second.api
                    else -> null
                }
            },
        )

        alignBellIds(first.fixture, second.fixture)
        val marker = UUID.randomUUID().toString().replace("-", "")
        first.fixture.putRemoteFile(first.root.child("bell-$marker.txt"), "bell first".toByteArray())
        second.fixture.putRemoteFile(second.root.child("bell-$marker.txt"), "bell second".toByteArray())
        val bellIdA = latestBellId(first.api)
        val bellIdB = latestBellId(second.api)
        assertEquals(bellIdA, bellIdB)
        assertTrue(bellIdA > 0L)
        val now = System.currentTimeMillis()
        db.notifStateDao().save(NotifStateRow(first.accountId, bellIdA - 1, now))
        db.notifStateDao().save(NotifStateRow(second.accountId, bellIdB - 1, now))

        val shownA = repository.poll(first.accountId)
        val shownB = repository.poll(second.accountId)

        assertEquals(listOf(bellIdA), shownA.map { it.row.id })
        assertEquals(listOf(bellIdB), shownB.map { it.row.id })
        assertTrue(db.shownNotificationDao().exists(first.accountId, bellIdA))
        assertTrue(db.shownNotificationDao().exists(second.accountId, bellIdB))

        repository.markRead(first.accountId, bellIdA)

        val rowA = bellRow(first.api, bellIdA)
        val rowB = bellRow(second.api, bellIdB)
        assertNotNull(rowA.readAt)
        assertNull(rowB.readAt)
    }

    @Test
    fun selectiveSignOutWithQueuedAndRunningTransfersRemovesOnlyThatAccount() = runBlocking {
        val serverA = IntegrationServer.require()
        val serverB = IntegrationServer.require("FILEX_IT2")
        val accountA = newAccountId()
        val accountB = newAccountId()
        db.accountDao().upsert(integrationAccountRow(accountA, serverA.baseUrl))
        db.accountDao().upsert(integrationAccountRow(accountB, serverB.baseUrl))
        val tokenStore = integrationTokenStore(temp.newFile("tokens.preferences_pb"), storeScope)
        tokenStore.save(accountA, "token-a")
        tokenStore.save(accountB, "token-b")
        insertTransfer(accountA, TransferState.QUEUED, remotePath = "Files://queued-a.bin")
        insertTransfer(accountA, TransferState.RUNNING, remotePath = "Files://running-a.bin")
        val transferB = insertTransfer(accountB, TransferState.QUEUED, remotePath = "Files://queued-b.bin")
        val pinA = db.pinDao().insert(PinRow(accountId = accountA, remotePath = "Files://pins-a", kind = PinKind.DIR, createdAt = 1L))
        val pinB = db.pinDao().insert(PinRow(accountId = accountB, remotePath = "Files://pins-b", kind = PinKind.DIR, createdAt = 1L))
        val mirrorA = File(filesDir, "pins/${accountA.value}/Files/pins-a/local.txt")
        val mirrorB = File(filesDir, "pins/${accountB.value}/Files/pins-b/local.txt")
        mirrorA.parentFile?.mkdirs()
        mirrorB.parentFile?.mkdirs()
        mirrorA.writeText("account a")
        mirrorB.writeText("account b")
        val cacheA = File(cacheDir, "open/${accountA.value}/cached.bin")
        cacheA.parentFile?.mkdirs()
        cacheA.writeText("cache a")
        settings.setLastShareAccount(accountA)
        val events = mutableListOf<String>()
        val repository = AccountRepository(
            settingsStore = settings,
            tokenStore = tokenStore,
            apiFactory = { _, _ -> error("sign-out must not need a server client") },
            accountDaoProvider = { db.accountDao() },
            cancelWork = { events += "cancel:${it.value}" },
            beforeSignOut = { events += "push:${it.value}" },
            wipeLocalData = { accountId ->
                events += "wipe:${accountId.value}"
                AccountWipe(db, tokenStore, filesDir, cacheDir).wipeAccount(accountId)
            },
            scope = storeScope,
        )

        repository.signOut(accountA)

        assertEquals(
            listOf("cancel:${accountA.value}", "push:${accountA.value}", "wipe:${accountA.value}"),
            events,
        )
        assertNull(db.accountDao().get(accountA))
        assertNotNull(db.accountDao().get(accountB))
        assertNull(tokenStore.read(accountA))
        assertEquals("token-b", tokenStore.read(accountB))
        assertNull(db.pinDao().get(accountA, pinA))
        assertNotNull(db.pinDao().get(accountB, pinB))
        assertNotNull(db.transferDao().get(accountB, transferB))
        assertFalse(mirrorA.exists())
        assertFalse(cacheA.exists())
        assertEquals("account b", mirrorB.readText())
        assertNull(settings.lastShareAccountId.first())
        assertTrue(serverB.client().health())
    }

    private suspend fun preparePinnedPair(contentA: String, contentB: String): Pair<PinnedAccount, PinnedAccount> {
        val serverA = IntegrationServer.require()
        val serverB = IntegrationServer.require("FILEX_IT2")
        val root = uniqueRoot("shared")
        val apiA = serverA.client()
        val apiB = serverB.client()
        apiA.mkdir(root)
        apiB.mkdir(root)
        val fixtureA = SyncIntegrationFixture(serverA, apiA, root)
        val fixtureB = SyncIntegrationFixture(serverB, apiB, root)
        fixtureA.putRemoteFile(root.child("shared.txt"), contentA.toByteArray())
        fixtureB.putRemoteFile(root.child("shared.txt"), contentB.toByteArray())
        cleanup.add(fixtureA to root)
        cleanup.add(fixtureB to root)
        val first = insertPinnedAccount(serverA, apiA, fixtureA, root)
        val second = insertPinnedAccount(serverB, apiB, fixtureB, root)
        return first to second
    }

    private suspend fun insertPinnedAccount(
        server: IntegrationServer,
        api: FilexApi,
        fixture: SyncIntegrationFixture,
        root: RemotePath,
    ): PinnedAccount {
        val accountId = newAccountId()
        db.accountDao().upsert(integrationAccountRow(accountId, server.baseUrl))
        val pinId = db.pinDao().insert(
            PinRow(
                accountId = accountId,
                remotePath = root.toString(),
                kind = PinKind.DIR,
                createdAt = System.currentTimeMillis(),
            ),
        )
        val runner = runnerFor(server, api, accountId)
        return PinnedAccount(
            server = server,
            api = api,
            fixture = fixture,
            accountId = accountId,
            pinId = pinId,
            runner = runner,
            root = root,
            localRoot = SyncRunner.localRoot(filesDir, accountId, root, isFile = false),
        )
    }

    private fun runnerFor(
        server: IntegrationServer,
        api: FilexApi,
        accountId: AccountId,
        remoteOverride: RemoteFs? = null,
    ): SyncRunner {
        val uploader = Uploader(api, server.baseUrl, sleeper = {})
        return SyncRunner(
            filesDir = filesDir,
            database = db,
            api = api,
            uploader = uploader,
            bookmarks = RoomUploadBookmarkStore(db.uploadBookmarkDao(), accountId),
            settings = settings,
            remoteOverride = remoteOverride,
        )
    }

    private fun gatedRunner(account: PinnedAccount, gate: DownloadGate): SyncRunner {
        val uploader = Uploader(account.api, account.server.baseUrl, sleeper = {})
        val bookmarks = RoomUploadBookmarkStore(db.uploadBookmarkDao(), account.accountId)
        val delegate = ApiRemoteFs(account.api, uploader, bookmarks)
        val gated = object : RemoteFs by delegate {
            override suspend fun download(
                path: RemotePath,
                size: Long,
                dest: File,
                resumeFrom: Long,
                progress: (Long) -> Unit,
            ) {
                gate.started.complete(Unit)
                gate.release.await()
                delegate.download(path, size, dest, resumeFrom, progress)
            }
        }
        return runnerFor(account.server, account.api, account.accountId, remoteOverride = gated)
    }

    private suspend fun insertTransfer(accountId: AccountId, state: TransferState, remotePath: String): Long =
        db.transferDao().insert(
            TransferRow(
                accountId = accountId,
                direction = TransferDirection.DOWN,
                remotePath = remotePath,
                localUri = File(cacheDir, remotePath.substringAfterLast('/')).absolutePath,
                displayName = remotePath.substringAfterLast('/'),
                size = 1L,
                bytesDone = 0L,
                state = state,
                error = null,
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
                workId = "work-${state.name.lowercase()}",
                purpose = TransferPurpose.USER,
                mime = "application/octet-stream",
                remoteSig = "1:1",
                expect = null,
            ),
        )

    private suspend fun downloadBytes(api: FilexApi, path: RemotePath): ByteArray {
        val parent = api.list(path.parent())
        val entry = parent.entries.first { it.path == path }
        val output = ByteArrayOutputStream()
        api.download(path, entry.size, 0) { input -> input.copyTo(output) }
        return output.toByteArray()
    }

    private suspend fun latestBellId(api: FilexApi): Long =
        api.notifications(unreadOnly = false, limit = 1, offset = 0).items.maxOfOrNull { it.id } ?: 0L

    private suspend fun bellRow(api: FilexApi, id: Long) =
        api.notifications(unreadOnly = false, limit = 100, offset = 0).items.first { it.id == id }

    private suspend fun alignBellIds(first: SyncIntegrationFixture, second: SyncIntegrationFixture) {
        repeat(40) {
            val idA = latestBellId(first.api)
            val idB = latestBellId(second.api)
            if (idA == idB) return
            val marker = UUID.randomUUID().toString().replace("-", "")
            if (idA < idB) {
                first.putRemoteFile(first.root.child("align-$marker.txt"), "align".toByteArray())
            } else {
                second.putRemoteFile(second.root.child("align-$marker.txt"), "align".toByteArray())
            }
        }
        fail("could not align overlapping bell ids on the two disposable servers")
    }

    private fun uniqueRoot(prefix: String): RemotePath =
        RemotePath.parse("Files://it-$prefix-" + UUID.randomUUID().toString().replace("-", ""))

    private fun newAccountId(): AccountId = AccountId(UUID.randomUUID().toString())

    private fun syncPayload(marker: String, size: Int): String {
        val unit = "$marker:"
        return buildString(size) {
            while (length < size) append(unit)
        }.substring(0, size)
    }

    private data class PinnedAccount(
        val server: IntegrationServer,
        val api: FilexApi,
        val fixture: SyncIntegrationFixture,
        val accountId: AccountId,
        val pinId: Long,
        val runner: SyncRunner,
        val root: RemotePath,
        val localRoot: File,
    )

    private class DownloadGate {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }
}
