package sh.brf.filex.sync

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import io.github.mgarmash.filex.api.FilexApiException
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.data.db.AccountRow
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.PinKind
import io.github.mgarmash.filex.data.db.PinRow
import io.github.mgarmash.filex.data.db.PinStatus
import io.github.mgarmash.filex.data.repo.PinRepository
import io.github.mgarmash.filex.data.repo.PinResult
import io.github.mgarmash.filex.data.repo.UnpinResult
import io.github.mgarmash.filex.data.syncstore.SyncRunner
import io.github.mgarmash.filex.model.Account
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.model.RemoteEntry
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.RunMode
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import sh.brf.filex.BuildConfig
import sh.brf.filex.FilexNativePlugin
import sh.brf.filex.LocalNetwork
import sh.brf.filex.backup.BackupCenter
import sh.brf.filex.push.PushCenter
import sh.brf.filex.transfer.BackgroundOptions
import sh.brf.filex.transfer.UploadCenter

/**
 * Folders kept on this phone, synced both ways in the background (the engine
 * in android/core), and shown in the Files app.
 *
 * The page names an account by its key in src/account.ts (`server|email`);
 * the engine by a UUID with a row in its own database. This maps the one to
 * the other, holds each folder's own server key (SyncKeys) and answers the
 * plugin (FilexNativePlugin: keepFolder, folderPins, ...). Every call here
 * blocks; the plugin calls from its own thread.
 */
class FolderSync private constructor(context: Context) {
    val context: Context = context.applicationContext

    /** The engine's mirrors live under `files/sync/pins`, apart from the single offline files (`files/pins`). */
    val syncDir = File(this.context.filesDir, "sync")
    val database: FilexDatabase by lazy { FilexDatabase.get(this.context) }
    val pins: PinRepository by lazy { PinRepository(syncDir, database) }
    val keys = SyncKeys(PrefsStore(this.context, KEYS), KeystoreSealer())
    val notifier = SyncNotifier(this.context).also { it.channels() }
    val lock = LockState(clock = { SystemClock.elapsedRealtime() })
    val userAgent = "filex-android/${BuildConfig.VERSION_NAME}"
    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }
    /** The rest of the server in the Files app. */
    val files: ServerFiles by lazy { ServerFiles(this) }
    internal val credentials by lazy { FolderCredentials(http, userAgent) }
    private val registry = PrefsStore(this.context, REGISTRY)

    // --- accounts -------------------------------------------------------

    /** The accounts' rows here are written and taken away one at a time: no server is asked meanwhile. */
    private val rows = Mutex()

    private val signOuts = SignOuts()

    /** Taken before a longer piece of work for the account, for [ensureAccount] and [whileSignedIn]. */
    fun signOuts(account: String): Int = signOuts.count(account)

    fun accountId(account: String): AccountId? =
        registry.get("id." + digest(account))?.let { runCatching { AccountId(it) }.getOrNull() }

    fun accountKey(id: AccountId): String? = registry.get("a.${id.value}")

    fun server(id: AccountId): String? = registry.get("s.${id.value}")

    /**
     * An account the page has opened: the Files app can list it from now on
     * (FolderDocumentsProvider), without a folder kept. Its row in the
     * engine's database comes with the first one, or the first save
     * ([ensureAccount]). ⚠ A new id
     * each time: what another app was given of the account before it was signed
     * out names the old one, and opens nothing again. Only an account that left
     * something behind ([isLeft]) has its id again: what waits is under it.
     */
    fun know(account: String, server: String) {
        val known = accountId(account)
        if (known != null) {
            registry.put(mapOf(leftName(known) to null))
        } else {
            val id = UUID.randomUUID().toString().lowercase(Locale.ROOT)
            registry.put(mapOf("id." + digest(account) to id, "a.$id" to account, "s.$id" to server))
        }
        files.resume(again = true)
    }

    /**
     * The person signed in, which can be after the server ended every key this phone had (signed out here, or
     * the phone disconnected there): the kept folders get new ones once the account is open ([renewFolders]).
     */
    fun signedIn(account: String) {
        accountId(account)?.let { registry.put(mapOf(againName(it) to "1")) }
    }

    /** Signed out with something that is not on the server: it waits here for the same account, without a key. */
    fun isLeft(id: AccountId): Boolean = registry.get(leftName(id)) != null

    fun isLeft(account: String): Boolean = accountId(account)?.let { isLeft(it) } == true

    /** The signed-out accounts something of waits here, as the page names them. */
    fun leftBehind(): JSObject {
        val accounts = JSArray()
        for (id in knownAccounts()) if (isLeft(id)) accountKey(id)?.let { accounts.put(it) }
        return JSObject().put("accounts", accounts)
    }

    fun knownAccounts(): List<AccountId> =
        registry.keys().filter { it.startsWith("a.") }.mapNotNull { runCatching { AccountId(it.removePrefix("a.")) }.getOrNull() }

    /** Whether the Files app shows the account's whole server, not only its kept folders. */
    fun showsServer(id: AccountId): Boolean =
        registry.get("noserver.${id.value}") == null && accountKey(id)?.let { FilexNativePlugin.hasKey(context, it) } == true

    fun filesApp(account: String): JSObject =
        JSObject().put("supported", true).put("enabled", accountId(account)?.let { registry.get("noserver.${it.value}") } == null)

    fun setFilesApp(account: String, on: Boolean): JSObject {
        val id = accountId(account) ?: throw FolderSyncException("failed", "unknown account")
        registry.put(mapOf("noserver.${id.value}" to if (on) null else "1"))
        // What waits to be sent stays: it is the only copy.
        if (!on) files.locked(id)
        rootsChanged()
        return filesApp(account)
    }

    /** Every account with something of its own here, as the page names it. */
    fun accountKeys(): List<String> = registry.keys().filter { it.startsWith("a.") }.mapNotNull { registry.get(it) }

    /**
     * The page's account in the engine's database, made on first use from
     * `/api/auth/me`. [known]: the id the caller works for; [since]: the
     * [signOuts] when it began. ⚠ The person can sign out while the server
     * answers: nothing of the account is written after that.
     */
    internal suspend fun ensureAccount(
        account: String,
        server: String,
        token: String,
        known: AccountId? = accountId(account),
        since: Int = signOuts(account),
    ): AccountId {
        if (known != null && database.accountDao().get(known) != null) return known
        val me = try {
            FilexClient(
                FilexClient.Config(
                    baseUrl = server,
                    tokenProvider = { token },
                    userAgent = userAgent,
                    okHttp = http,
                ),
            ).me()
        } catch (error: Exception) {
            if ((error as? FilexApiException)?.status == 401) throw FolderSyncException("refused", "the server did not accept the account's key")
            throw FolderSyncException("unreachable", error.message ?: "server unreachable")
        }
        return signOuts.keep(account, since) {
            rows.withLock {
                val now = accountId(account)
                if (known != null && now != known) throw FolderSyncException("failed", "the account was signed out meanwhile")
                // Two calls for a new account at once: the first one's row stands.
                now?.takeIf { database.accountDao().get(it) != null } ?: writeAccount(account, server, me, now)
            }
        }
    }

    /**
     * What was made for the account while the server was asked is written down
     * by [work], unless the person signed out [since]: [forget] takes away what
     * was written before it began, and nothing is written after. A key that was
     * [minted] meanwhile is given back, also when it cannot be stored; [ended] once
     * the server has taken it. ⚠ Sign-out waits for [work]: nothing slow, and no
     * server, in it.
     */
    internal suspend fun <T> whileSignedIn(
        account: String,
        since: Int,
        server: String,
        token: String,
        minted: FolderCredentials.Minted? = null,
        ended: () -> Unit = {},
        work: suspend () -> T,
    ): T {
        try {
            return signOuts.keep(account, since, work)
        } catch (error: Throwable) {
            if (minted != null) {
                val outcome = credentials.revoke(server, minted.token, minted.id, token)
                if (outcome == Revocation.REVOKED) ended()
                else Log.w(TAG, "a new key could not be given back: ${outcome.name.lowercase(Locale.ROOT)}")
            }
            throw error
        }
    }

    /** [whileSignedIn] for what has no key to give back. */
    fun <T> ifSignedIn(account: String, since: Int, work: () -> T): T = runBlocking { signOuts.keep(account, since) { work() } }

    private suspend fun writeAccount(account: String, server: String, me: Account, known: AccountId?): AccountId {
        val dao = database.accountDao()
        // One person has one row for a server, also when their address there changed since.
        val id = dao.getByServerAndUser(server, me.userId)?.id ?: known
            ?: AccountId(UUID.randomUUID().toString().lowercase(Locale.ROOT))
        val moved = known?.takeIf { it != id }
        val now = System.currentTimeMillis()
        dao.upsert(
            AccountRow(
                id = id,
                serverUrl = server,
                userId = me.userId,
                email = me.email,
                username = me.username,
                locale = me.locale,
                displayName = null,
                serverInfoJson = null,
                serverInfoFetchedAt = null,
                createdAt = now,
                lastUsedAt = now,
            ),
        )
        registry.put(mapOf("id." + digest(account) to id.value, "a.${id.value}" to account, "s.${id.value}" to server))
        if (moved != null) {
            registry.put(mapOf("noserver.${id.value}" to registry.get("noserver.${moved.value}"), "noserver.${moved.value}" to null))
            files.reassign(moved, id)
            registry.put(mapOf("a.${moved.value}" to null, "s.${moved.value}" to null))
            rootsChanged()
        }
        return id
    }

    /** Whether the account is behind the app's lock: its key is sealed with the fingerprint key. */
    fun isLocked(id: AccountId): Boolean = accountKey(id)?.let { FilexNativePlugin.sealedWithLock(context, it) } ?: false

    /** Whether the Files app may show the account now (LockState). */
    fun shows(id: AccountId): Boolean {
        val key = accountKey(id) ?: return false
        if (isLeft(id)) return false
        return lock.shows(key, isLocked(id))
    }

    // --- the page's calls ------------------------------------------------

    /** Saves another app made through the Files app that are not on the server. */
    fun waitingSaves(account: String): JSObject {
        val saves = JSArray()
        for (edit in accountId(account)?.let { files.waiting(it) }.orEmpty()) {
            saves.put(
                JSObject().put("id", edit.id).put("name", edit.path.name).put("path", edit.path.toString())
                    .put("unfinished", edit.doubt != null).put("refused", edit.refused != null).put("made", edit.made),
            )
        }
        return JSObject().put("saves", saves)
    }

    /** What signing out would lose: changes in the kept folders, and the uploads that wait. ⚠ A folder that cannot be looked at makes it `unknown`, not none. */
    fun unsentChanges(account: String): JSObject = runBlocking {
        val each = accountId(account)?.let { id -> folderPins(id).map { pins.unsent(id, it.id) } }.orEmpty()
        JSObject().put("uploads", each.sumOf { it ?: 0 }).put("queued", UploadCenter.get(context).waiting(account)).put("unknown", each.any { it == null })
    }

    fun waitingSave(account: String, save: String): File? = accountId(account)?.let { files.waitingOne(it, save) }?.content

    fun dropSave(account: String, save: String) {
        accountId(account)?.let { files.letGo(it, save) }
    }

    fun keep(account: String, server: String, token: String, path: String, device: String): JSObject = runBlocking {
        val folder = runCatching { RemotePath.parse(path) }.getOrNull()
            ?: throw FolderSyncException("failed", "not a folder path")
        val since = signOuts(account)
        val id = ensureAccount(account, server, token, since = since)
        val result = JSObject()
        val kept = pins.exactPin(id, path)?.takeIf { it.offlineEnabled }
        if (kept != null) {
            if (keys.read(id.value, kept.id, server) == null) mintFor(account, since, id, kept.id, server, token, folder, device)
            return@runBlocking result.put("outcome", "already").put("pinId", kept.id)
        }
        pins.coveringPin(id, path)?.let { return@runBlocking result.put("outcome", "covered").put("parent", it.remotePath) }
        // ⚠ The key first: the new folder takes in those kept inside it, with changes that may be only
        // here, so once it is written down it is not taken back.
        sweepKeys(account, token)
        val minted = credentials.mint(server, token, folder, FolderCredentials.label(device, folder))
        val pinned = whileSignedIn(account, since, server, token, minted, ended = { dropNew(id, server, minted) }) {
            pinWith(minted, id, server, folder)
        }
        // Folders inside this one are synced with it from now on: their keys go.
        for (inner in pinned.absorbedPinIds) letGoKey(id, inner, server, token, orLater = true)
        FolderSchedule.enqueue(context, id, pinned.pinId, RunMode.MANUAL)
        FolderSchedule.ensurePeriodic(context, wanted = true)
        rootsChanged()
        result.put("outcome", "kept").put("pinId", pinned.pinId)
    }

    /**
     * Written under a slot of its own before the folder is, so that [sweepKeys] finds it when the app
     * ends in between. ⚠ When it fails the slot stays until the server has ended the key ([dropNew]).
     */
    private suspend fun pinWith(minted: FolderCredentials.Minted, id: AccountId, server: String, folder: RemotePath): PinResult.Pinned {
        val taken = keys.pins(id.value).toSet()
        val slot = NEW_KEYS.first { it !in taken }
        keys.put(id.value, slot, server, minted.token, minted.id)
        val entry = RemoteEntry(folder, EntryType.DIR, size = 0, lastModified = 0, nodeId = 0, mimeType = null, thumbUrl = null)
        val pinned = pins.pin(id, entry)
        if (pinned !is PinResult.Pinned) throw FolderSyncException("failed", (pinned as? PinResult.Error)?.message ?: "kept meanwhile")
        // Should this fail, the folder stays, says that it has no key and asks for one (resume).
        keys.put(id.value, pinned.pinId, server, minted.token, minted.id, from = slot)
        return pinned
    }

    /** The server ended a new key: its slot is free. */
    private fun dropNew(id: AccountId, server: String, minted: FolderCredentials.Minted) {
        for (slot in keys.pins(id.value)) {
            if (slot in NEW_KEYS && keys.read(id.value, slot, server)?.token == minted.token) keys.remove(id.value, slot)
        }
    }

    /**
     * Ends keys that no folder has: made for one the app did not come to write down, or of one that was
     * taken into another folder or let go, and the app ended before the server was told.
     */
    internal suspend fun sweepKeys(account: String, token: String) {
        val id = accountId(account) ?: return
        val server = server(id) ?: return
        val since = signOuts(account)
        // Nothing is being written now, so what is under these slots was left there.
        val left = signOuts.keep(account, since) {
            val kept = folderPins(id).map { it.id }.toSet()
            keys.pins(id.value).filter { it in NEW_KEYS || (it > 0 && it !in kept) }.associateWith { keys.read(id.value, it, server) }
        }
        for ((slot, key) in left) {
            if (key != null && credentials.revoke(server, key.token, key.serverId, token) != Revocation.REVOKED) continue
            // ⚠ The folder can have been kept again meanwhile, under the same number and with a key of its own.
            signOuts.keep(account, since) {
                if (keys.read(id.value, slot, server)?.token == key?.token) forgetKey(id, slot)
            }
        }
    }

    private suspend fun mintFor(account: String, since: Int, id: AccountId, pinId: Long, server: String, token: String, folder: RemotePath, device: String) {
        val minted = credentials.mint(server, token, folder, FolderCredentials.label(device, folder))
        whileSignedIn(account, since, server, token, minted) { keys.put(id.value, pinId, server, minted.token, minted.id) }
    }

    /**
     * Revokes a folder's key where it can and forgets it here, with the folder's work and notifications.
     * [orLater]: a key the server still takes stays for [sweepKeys].
     */
    private fun letGoKey(id: AccountId, pinId: Long, server: String?, accountToken: String?, orLater: Boolean = false): Revocation {
        FolderSchedule.cancel(context, id, pinId)
        val key = server?.let { keys.read(id.value, pinId, it) }
        val outcome = if (key == null || server == null) Revocation.REVOKED
        else credentials.revoke(server, key.token, key.serverId, accountToken)
        forgetKey(id, pinId, keepKey = orLater && outcome != Revocation.REVOKED)
        return outcome
    }

    private fun forgetKey(id: AccountId, pinId: Long, keepKey: Boolean = false) {
        if (!keepKey) keys.remove(id.value, pinId)
        registry.put(mapOf(holdName(pinId) to null, approvedName(pinId) to null))
        notifier.clearAll(pinId)
    }

    fun list(account: String): JSObject = runBlocking {
        val folders = JSArray()
        val id = accountId(account)
        if (id != null) {
            val server = server(id)
            for (pin in folderPins(id)) {
                val row = JSObject()
                    .put("pinId", pin.id)
                    .put("path", pin.remotePath)
                    .put("name", RemotePath.parse(pin.remotePath).let { it.name.ifEmpty { it.storage } })
                    .put("status", pin.status.name.lowercase(Locale.ROOT))
                    .put("bytes", pin.localBytes)
                    .put("heldUploads", if (pin.holding) pin.heldCount else 0)
                    .put("heldDeletes", registry.get(holdName(pin.id))?.toIntOrNull() ?: 0)
                    .put("hasKey", server != null && keys.read(id.value, pin.id, server) != null)
                pin.statusDetail?.let { row.put("detail", it) }
                pin.lastSuccessAt?.let { row.put("lastSync", it) }
                folders.put(row)
            }
        }
        JSObject().put("folders", folders)
    }

    fun syncNow(account: String, pinId: Long?) = runBlocking {
        val id = accountId(account) ?: return@runBlocking
        for (pin in folderPins(id)) {
            if (pinId != null && pin.id != pinId) continue
            pins.markQueued(id, pin.id)
            // The person asked for it now: over any network.
            FolderSchedule.enqueue(context, id, pin.id, RunMode.MANUAL, replaceWhenIdle = true, anyNetwork = true)
        }
    }

    /** Folder sync, the uploads and the camera backup of every account, on a network that is not metered, or on any. */
    fun setWifiOnly(on: Boolean) = runBlocking {
        if (BackgroundOptions.wifiOnly(context) == on) return@runBlocking
        BackgroundOptions.setWifiOnly(context, on)
        FolderSchedule.networkChanged(context, database.pinDao().observeAll().first().filter { it.offlineEnabled && it.kind == PinKind.DIR })
        UploadCenter.get(context).networkChanged()
        BackupCenter.get(context).networkChanged()
        files.networkChanged()
    }

    /** The local network is allowed again (LocalNetwork): what stopped for it starts again. */
    fun goOn() = runBlocking {
        for (pin in database.pinDao().observeAll().first().filter { it.offlineEnabled && it.kind == PinKind.DIR }) {
            if (pin.status != PinStatus.SYNCING) pins.markQueued(pin.accountId, pin.id)
            FolderSchedule.enqueue(context, pin.accountId, pin.id, RunMode.SCHEDULED)
        }
        BackupCenter.get(context).goOn()
        files.resume(again = false)
    }

    /** Lets a folder go; `pending` when changes made here are not on the server yet and [discard] is false. */
    fun release(account: String, server: String, token: String?, pinId: Long, discard: Boolean): JSObject = runBlocking {
        val id = accountId(account) ?: return@runBlocking JSObject().put("removed", true).put("revoked", "revoked")
        FolderSchedule.cancel(context, id, pinId)
        when (val result = pins.unpin(id, pinId, discard)) {
            is UnpinResult.NeedsDecision -> {
                FolderSchedule.enqueue(context, id, pinId, RunMode.SCHEDULED)
                JSObject().put("removed", false).put("uploads", result.uploads).put("deletes", result.deletes)
            }
            is UnpinResult.Error -> throw FolderSyncException("failed", result.message)
            UnpinResult.Removed, UnpinResult.Missing -> {
                val outcome = letGoKey(id, pinId, server, token)
                if (folderPins(id).isEmpty()) FolderSchedule.ensurePeriodic(context, wanted = anyFolders())
                rootsChanged()
                JSObject().put("removed", true).put("revoked", outcome.name.lowercase(Locale.ROOT))
            }
        }
    }

    /** A new key for a folder whose key the server no longer accepts. */
    fun resume(account: String, server: String, token: String, pinId: Long, device: String) = runBlocking {
        val since = signOuts(account)
        val id = accountId(account) ?: throw FolderSyncException("failed", "unknown account")
        val pin = folderPins(id).firstOrNull { it.id == pinId } ?: throw FolderSyncException("failed", "unknown folder")
        keys.read(id.value, pinId, server)?.let { old -> credentials.revoke(server, old.token, old.serverId, token) }
        mintFor(account, since, id, pinId, server, token, RemotePath.parse(pin.remotePath), device)
        notifier.clear(pinId, SyncNotifier.Problem.KEY)
        pins.markQueued(id, pinId)
        FolderSchedule.enqueue(context, id, pinId, RunMode.MANUAL, replaceWhenIdle = true)
    }

    /** New keys for the kept folders of an account the person has [signedIn] to: what waited there goes on. */
    internal suspend fun renewFolders(account: String, token: String, device: String) {
        val id = accountId(account) ?: return
        val server = server(id) ?: return
        if (registry.get(againName(id)) == null) return
        var again = false
        for (pin in folderPins(id)) {
            try {
                resume(account, server, token, pin.id, device)
            } catch (error: FolderSyncException) {
                // Out of reach or busy: the next time. Turned down for this folder: it says so, and offers the same.
                if (error.code == "unreachable" || error.code == "busy") again = true
                Log.i(TAG, "no new key for a kept folder: ${error.code}")
            }
        }
        if (!again) registry.put(mapOf(againName(id) to null))
    }

    /**
     * The person's answer to a held pass: `upload` the files that are only
     * here (the engine's first-pass hold), `delete` on the server what was
     * deleted here (DeleteGuard), or `restore` it from the server.
     */
    fun settle(account: String, pinId: Long, action: String) = runBlocking {
        val id = accountId(account) ?: throw FolderSyncException("failed", "unknown account")
        val pin = folderPins(id).firstOrNull { it.id == pinId } ?: throw FolderSyncException("failed", "unknown folder")
        when (action) {
            "upload" -> {
                pins.clearHold(id, pinId)
                notifier.clear(pinId, SyncNotifier.Problem.UPLOADS)
            }
            "delete" -> registry.put(mapOf(approvedName(pinId) to (registry.get(holdName(pinId)) ?: "0")))
            "restore" -> {
                val root = SyncRunner.localRoot(syncDir, id, RemotePath.parse(pin.remotePath), isFile = false)
                root.mkdirs()
                val baseline = database.baselineDao().load(id, pinId)
                val gone = DeleteGuard.missing(baseline, root).map { it.rel }.toSet()
                // Without their rows the engine sees them as new on the server and downloads them.
                database.baselineDao().replaceAll(id, pinId, baseline.filter { it.rel !in gone })
                registry.put(mapOf(holdName(pinId) to null, approvedName(pinId) to null))
                notifier.clear(pinId, SyncNotifier.Problem.DELETES)
            }
            else -> throw FolderSyncException("failed", "unknown action")
        }
        pins.markQueued(id, pinId)
        FolderSchedule.enqueue(context, id, pinId, RunMode.MANUAL, replaceWhenIdle = true)
    }

    /**
     * Sign-out: every folder key revoked where the server can, the copies and the account's rows gone.
     * [keep]: ⚠ not what only this phone has. Uploads and saves that wait and folders with changes stay,
     * without a key and out of the Files app, until the same account signs in ([know], [signedIn]) or the
     * person deletes them (this again, without [keep]).
     */
    @JvmOverloads
    fun forget(account: String, token: String?, keep: Boolean = false): JSObject = runBlocking {
        // From here on nothing that is still being made for the account is written down (whileSignedIn).
        signOuts.signOut(account) { takeAway(account, token, keep) }
    }

    /** Lets go of the account's folders that are the same on the server; true when others stay. */
    private suspend fun keepUnsent(id: AccountId): Boolean {
        var stays = false
        for (pin in database.pinDao().observeForAccount(id).first()) {
            FolderSchedule.cancel(context, id, pin.id)
            when (pins.unpin(id, pin.id, discardLocalChanges = false)) {
                UnpinResult.Removed, UnpinResult.Missing -> Unit
                // Not looked at is not "nothing there".
                is UnpinResult.NeedsDecision, is UnpinResult.Error -> {
                    stays = true
                    database.pinDao().updateStatus(id, pin.id, PinStatus.AUTH_REQUIRED, null)
                }
            }
        }
        return stays
    }

    private suspend fun takeAway(account: String, token: String?, keep: Boolean): JSObject {
        // The camera backup and the uploads stop first: their keys are among the account's below.
        BackupCenter.get(context).forget(account)
        val uploads = UploadCenter.get(context)
        if (!keep) uploads.forget(account)
        PushCenter.get(context).forget(account, token)
        var revoked = 0
        var left = 0
        val id = accountId(account)
        if (id == null) {
            LocalNetwork.forget(context, account)
            return JSObject().put("revoked", 0).put("left", 0)
        }
        val server = server(id)
        val all = database.pinDao().observeForAccount(id).first().map { it.id }.toSet() + keys.pins(id.value)
        // First, so that nothing is tried without a key meanwhile.
        if (keep) registry.put(mapOf(leftName(id) to "1"))
        val stays = keep && (keepUnsent(id) || uploads.waiting(account) > 0 || files.waiting(id).isNotEmpty())
        for (pinId in all) {
            if (letGoKey(id, pinId, server, token) == Revocation.REVOKED) revoked++ else left++
        }
        rows.withLock {
            if (stays) files.locked(id) else files.forget(id)
            FolderDocumentsProvider.takeBack(context, id, all, everything = knownAccounts().all { it == id })
            if (!stays) {
                database.accountDao().delete(id)
                File(File(syncDir, "pins"), id.value).deleteRecursively()
                registry.put(
                    mapOf(
                        "id." + digest(account) to null, "a.${id.value}" to null, "s.${id.value}" to null, "noserver.${id.value}" to null,
                        leftName(id) to null, againName(id) to null,
                    ),
                )
            }
        }
        lock.closed(account)
        LocalNetwork.forget(context, account)
        FolderSchedule.ensurePeriodic(context, wanted = anyFolders())
        rootsChanged()
        return JSObject().put("revoked", revoked).put("left", left)
    }

    // --- shared with the worker and the provider --------------------------

    suspend fun folderPins(id: AccountId): List<PinRow> =
        database.pinDao().observeForAccount(id).first().filter { it.offlineEnabled && it.kind == PinKind.DIR }

    suspend fun anyFolders(): Boolean =
        database.pinDao().observeAll().first().any { it.offlineEnabled && it.kind == PinKind.DIR }

    fun heldDeletes(pinId: Long): Int = registry.get(holdName(pinId))?.toIntOrNull() ?: 0
    fun approvedDeletes(pinId: Long): Int = registry.get(approvedName(pinId))?.toIntOrNull() ?: 0
    fun setHeldDeletes(pinId: Long, count: Int?) = registry.put(mapOf(holdName(pinId) to count?.toString()))
    fun clearDeleteHold(pinId: Long) = registry.put(mapOf(holdName(pinId) to null, approvedName(pinId) to null))

    fun localRoot(pin: PinRow): File = SyncRunner.localRoot(syncDir, pin.accountId, RemotePath.parse(pin.remotePath), pin.kind == PinKind.FILE)

    /** What the Files app fetched of accounts that are behind their lock now goes. */
    fun sweepLocked() {
        for (id in knownAccounts()) if (!shows(id)) files.locked(id)
    }

    /** The Files app reads the roots again (an account was locked, unlocked or a folder kept or let go). */
    fun rootsChanged() {
        context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(FolderDocumentsProvider.authority(context)), null)
    }

    private fun leftName(id: AccountId) = "left.${id.value}"
    private fun againName(id: AccountId) = "again.${id.value}"
    private fun holdName(pinId: Long) = "hold.$pinId"
    private fun approvedName(pinId: Long) = "approved.$pinId"

    companion object {
        private const val KEYS = "filex.sync.keys"
        private const val REGISTRY = "filex.sync"

        /** Slots for keys whose folder is not written yet, between the camera backup's and the uploads'. */
        internal val NEW_KEYS = -2L downTo UploadCenter.FIRST_SLOT + 1

        // Holds only the application context, which lives as long as the process.
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: FolderSync? = null
        private const val TAG = "filex-sync"

        @JvmStatic
        fun get(context: Context): FolderSync = instance ?: synchronized(this) {
            instance ?: FolderSync(context).also { instance = it }
        }

        private fun digest(value: String): String =
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))
    }
}
