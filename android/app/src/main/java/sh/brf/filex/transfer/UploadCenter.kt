package sh.brf.filex.transfer

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.getcapacitor.JSObject
import io.github.mgarmash.filex.api.FilexApiException
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import sh.brf.filex.LocalNetwork
import sh.brf.filex.R
import sh.brf.filex.Words
import sh.brf.filex.sync.FolderCredentials
import sh.brf.filex.sync.FolderSync
import sh.brf.filex.sync.FolderSyncException
import sh.brf.filex.sync.Revocation

/**
 * Uploads a person started ("Share to filex", "Upload in the background"),
 * which go on with the app closed, killed or locked. Each batch has a key of
 * its own, as a kept folder has: confined by the server to the folder it goes
 * to, without the right to delete, valid 30 days at most and revoked when the
 * batch is through. The account's key is used once, to ask for it.
 *
 * What is left to do is in BackgroundStore; UploadSchedule has Android run
 * [drain] (a user-initiated job on Android 14 and later, WorkManager below).
 */
class UploadCenter private constructor(private val context: Context) {
    private val notifier = BackgroundNotifier(context).also { it.channels() }
    private val sync get() = FolderSync.get(context)
    private val store get() = BackgroundStore.get(context)
    private val outbox = File(context.filesDir, "outbox")
    private val running = Mutex()

    /** Held while a batch gets its key and its rows, so no sweep takes the key in between. */
    private val keys = Mutex()

    /** Account and slot of the keys the server turned down: tried again once they are renewed, not each time the app comes to the front. */
    private val turnedDown = ConcurrentHashMap.newKeySet<Pair<String, Long>>()
    private val background = Executors.newSingleThreadExecutor()

    /** The page's listener (the plugin), while there is a page. */
    @Volatile
    var listener: ((JSObject) -> Unit)? = null

    /** The app is in front: the page says how an upload ended, a notification need not. */
    @Volatile
    var visible = false

    private data class Incoming(val source: String, val name: String, val size: Long, val modified: Long)

    /** Shared files the app copied into its cache: moved to the outbox, where the cache's sweep does not reach. */
    fun take(account: String, server: String, token: String, path: String, files: List<File>): JSObject =
        enqueue(account, server, token, path) {
            files.map { file ->
                val dir = File(outbox, UUID.randomUUID().toString())
                check(dir.mkdirs()) { "no outbox" }
                val moved = File(dir, file.name)
                val was = file.lastModified()
                if (!file.renameTo(moved)) {
                    file.copyTo(moved)
                    file.delete()
                }
                file.parentFile?.delete()
                Incoming(Uri.fromFile(moved).toString(), Names.clean(file.name, "file"), moved.length(), was)
            }
        }

    /** Files picked in the system's picker: read where they are, with the access Android keeps for the app. */
    fun pick(account: String, server: String, token: String, path: String, uris: List<Uri>): JSObject =
        enqueue(account, server, token, path) {
            uris.map { uri ->
                runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                describe(uri)
            }
        }

    private fun describe(uri: Uri): Incoming {
        var name: String? = null
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0)
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        val clean = Names.clean(name, "file-${System.currentTimeMillis()}")
        val exact = runCatching { ContentSource.sizeOf(context.contentResolver, uri) }.getOrNull()
        if (exact != null) return Incoming(uri.toString(), clean, exact, 0)
        // A provider that makes the file as it is read (a cloud document): copied, an upload needs its size.
        val dir = File(outbox, UUID.randomUUID().toString())
        check(dir.mkdirs()) { "no outbox" }
        val copy = File(dir, clean)
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("no stream for $uri")
        input.use { from -> copy.outputStream().use { from.copyTo(it) } }
        return Incoming(Uri.fromFile(copy).toString(), clean, copy.length(), size.coerceAtLeast(0))
    }

    /** Asks the server about the folder first: nothing is taken from the page that could not go there. */
    private fun enqueue(account: String, server: String, token: String, path: String, files: () -> List<Incoming>): JSObject = runBlocking {
        val since = sync.signOuts(account)
        val client = FilexClient(
            FilexClient.Config(baseUrl = server, tokenProvider = { token }, userAgent = sync.userAgent, okHttp = sync.http),
        )
        val calls = ServerCalls(sync.http, sync.userAgent)
        val folder = try {
            val found = calls.resolve(client, path) ?: throw FolderSyncException("place", "not a folder to upload to")
            val view = calls.folder(server, token, found)
            if (view.encrypted) throw FolderSyncException("encrypted", "the folder is encrypted")
            if (view.readOnly) throw FolderSyncException("forbidden", "the folder is read-only")
            found
        } catch (error: ServerException) {
            throw refused(error.status, error)
        } catch (error: FilexApiException) {
            throw refused(error.status, error)
        } catch (error: IOException) {
            throw FolderSyncException("unreachable", error.message ?: "server unreachable")
        }
        val id = sync.ensureAccount(account, server, token, since = since)
        sweepKeys(account, token)
        val taken = keys.withLock {
            val slot = store.uploadsOf(account).firstOrNull { it.folder == folder.toString() }?.slot
                ?.also { renewKey(account, it, folder, server, token, since) }
                ?: run {
                    // ⚠ Also below what waits without a key: under another folder's it would be refused for good.
                    val used = sync.keys.pins(id.value) + store.uploadsOf(account).map { it.slot }
                    val free = (used.minOrNull() ?: 0L).coerceAtMost(FIRST_SLOT + 1) - 1
                    mintKey(account, id, free, folder, server, token, since)
                    free
                }
            // Taking them can last (a cloud document is copied): sign-out does not wait for that.
            val got = files()
            try {
                sync.whileSignedIn(account, since, server, token) {
                    got.onEach { store.addUpload(account, folder.toString(), it.name, it.source, it.size, it.modified, slot) }
                }
            } catch (gone: FolderSyncException) {
                for (file in got) letGo(file.source)
                throw gone
            }
        }
        if (taken.isNotEmpty()) UploadSchedule.start(context, taken.sumOf { it.size })
        tell(0, taken.size, 0, active = taken.isNotEmpty())
        JSObject().put("started", taken.size)
    }

    private suspend fun mintKey(account: String, id: AccountId, slot: Long, folder: RemotePath, server: String, token: String, since: Int) {
        val label = FolderCredentials.label(android.os.Build.MODEL.orEmpty().ifEmpty { "Android" }, folder, "upload")
        val minted = sync.credentials.mint(server, token, folder, label, FolderCredentials.uploadScopes(folder), KEY_DAYS)
        sync.whileSignedIn(account, since, server, token, minted) { sync.keys.put(id.value, slot, server, minted.token, minted.id) }
    }

    /**
     * A new key where the server no longer takes the one files wait under (a password change that signs the
     * phones out ends it), or where there is none. With [keys] held. True when what waited there can go on.
     */
    private suspend fun renewKey(account: String, slot: Long, folder: RemotePath, server: String, token: String, since: Int): Boolean {
        val id = sync.accountId(account) ?: return false
        val key = sync.keys.read(id.value, slot, server)
        val isOver = key == null || sync.credentials.isRefused(server, key.token)
        if (isOver) mintKey(account, id, slot, folder, server, token, since)
        return turnedDown.remove(account to slot) || isOver
    }

    private suspend fun renewKeys(account: String, token: String, since: Int) {
        val server = serverOf(account) ?: return
        var goesOn = false
        keys.withLock {
            for (row in store.uploadsOf(account).distinctBy { it.slot }) {
                try {
                    if (renewKey(account, row.slot, RemotePath.parse(row.folder), server, token, since)) goesOn = true
                } catch (error: FolderSyncException) {
                    Log.i(TAG, "no new key for what waits: ${error.code}")
                }
            }
        }
        if (!goesOn) return
        notifier.outcomeGone(OUTCOME)
        // Also when a run is going on: it does not try again what was turned down.
        UploadSchedule.start(context, store.uploads().sumOf { it.size })
    }

    private fun refused(status: Int, error: Exception) = FolderSyncException(
        when (status) {
            401 -> "refused"
            403 -> "forbidden"
            404 -> "place"
            else -> "failed"
        },
        error.message ?: "HTTP $status",
    )

    /**
     * The account is open. What waits under a key the server ended goes on with a new one. An older server lets
     * only the account's own key revoke another: what a batch left behind goes now that it is at hand.
     */
    fun opened(account: String, token: String) {
        val since = sync.signOuts(account)
        background.execute {
            runCatching { runBlocking { renewKeys(account, token, since) } }
            runCatching { runBlocking { sync.renewFolders(account, token, android.os.Build.MODEL.orEmpty().ifEmpty { "Android" }) } }
            runCatching { runBlocking { sweepKeys(account, token) } }
            runCatching { runBlocking { sync.sweepKeys(account, token) } }
        }
    }

    /** Whether a run is going on in this process. */
    val busy: Boolean get() = running.isLocked

    /**
     * Rows without a job (the phone restarted, the app was stopped): Android
     * gets the job again. True when all that is left waits for the local
     * network's permission (LocalNetwork).
     */
    fun resume(): Boolean {
        val left = sendable()
        if (left.isEmpty()) return false
        if (left.map { it.account }.distinct().all { account -> serverOf(account)?.let { LocalNetwork.blocked(context, it) } == true }) return true
        // Without a key it would only be turned down again: [opened] gets a new one.
        if (left.all { it.account to it.slot in turnedDown }) return false
        if (!running.isLocked) UploadSchedule.start(context, left.sumOf { it.size })
        return false
    }

    /** Not those of an account that is signed out: they wait for it (FolderSync.isLeft). */
    private fun sendable(): List<UploadRow> = store.uploads().filter { !sync.isLeft(it.account) }

    /** "Only on Wi-Fi" changed: a run going on stops, and what is left starts under the new rule. */
    fun networkChanged() {
        val left = sendable()
        if (left.isEmpty()) return
        UploadSchedule.cancel(context)
        UploadSchedule.start(context, left.sumOf { it.size })
    }

    /**
     * Sends what is left, oldest first; true when all of it is dealt with,
     * false when some waits for the network or the server (Android runs it
     * again). Files for a server on a local network the app may not reach
     * (LocalNetwork) stay where they are and are not tried: [resume] takes
     * them up once the person has allowed it, or once the server is reached
     * from another network (UploadSchedule.lookAgain). ⚠ Nor are those whose
     * key the server no longer takes, and they are not given up: the outbox
     * may hold the only copy there is. [opened] gets them a new key. [show] gets the progress notification.
     */
    suspend fun drain(show: (Notification) -> Unit): Boolean = running.withLock {
        val later = HashSet<Long>()
        val held = HashMap<String, Boolean>()
        val keyless = HashSet<Pair<String, Long>>()
        val senders = HashMap<Pair<String, Long>, Sender?>()
        var done = 0
        var failed = 0
        var lastShown = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val left = sendable().filter { it.id !in later && held[it.account] != true && it.account to it.slot !in keyless }
            val row = left.firstOrNull() ?: break
            if (held.getOrPut(row.account) { serverOf(row.account)?.let { LocalNetwork.stops(context, row.account, it) } ?: false }) continue
            val total = done + failed + left.size
            val index = done + failed + 1
            val folder = RemotePath.parse(row.folder)
            fun progress(sent: Long) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastShown < 1000) return
                lastShown = now
                show(progressNotification(folder, index, total, sent, row.size))
            }
            tell(done, total, failed, active = true)
            progress(0)
            val sender = senders.getOrPut(row.account to row.slot) { senderFor(row, folder) }
            var over = true
            try {
                val uri = Uri.parse(row.source)
                val size = ContentSource.sizeOf(context.contentResolver, uri) ?: row.size
                if (sender == null) throw ServerException(401, "no key for ${row.folder}")
                sender.send(row.name, ContentSource(context.contentResolver, uri, size), row.source, row.modified) { progress(it) }
                done++
            } catch (gone: SourceGoneException) {
                failed++
            } catch (refused: ServerException) {
                if (refused.status == 401) keyless.add(row.account to row.slot)
                if (refused.status == 401 || refused.status == 429 || refused.status >= 500) over = false else failed++
            } catch (refused: FilexApiException) {
                if (refused.status == 401) keyless.add(row.account to row.slot)
                if (refused.status == 401 || refused.status == 429 || (refused.status >= 500 && refused.status != 507)) over = false else failed++
            } catch (broken: IOException) {
                // The network, or this one file? The server answering says which.
                val reached = runCatching { sender?.look() }.isSuccess
                currentCoroutineContext().ensureActive()
                if (reached && row.tries + 1 >= BackgroundStore.MAX_TRIES) {
                    failed++
                } else {
                    if (reached) store.triedUpload(row.id)
                    over = false
                }
                Log.i(TAG, "an upload stopped: ${broken.javaClass.simpleName}, server reached: $reached")
            }
            if (over) drop(row) else if (row.account to row.slot !in keyless) later.add(row.id)
        }
        if (done + failed > 0) sweepKeys(null, null)
        if (held.containsValue(true)) UploadSchedule.lookAgain(context)
        val waiting = later.isNotEmpty()
        turnedDown.addAll(keyless)
        val stopped = sendable().count { it.account to it.slot in keyless }
        tell(done, done + failed + later.size + stopped, failed, active = waiting, refused = stopped)
        if (failed > 0 || stopped > 0) {
            val said = listOfNotNull(
                if (stopped > 0) Words.count(context, R.plurals.upload_key_text, stopped) else null,
                if (failed > 0) Words.count(context, R.plurals.upload_failed_text, failed) else null,
            )
            notifier.outcome(
                OUTCOME, Words.text(context, R.string.upload_failed_title), said.joinToString(" "), R.string.upload_public_problem, needsPerson = true,
            )
        } else if (done > 0 && !waiting && !visible) {
            notifier.outcome(
                OUTCOME, Words.text(context, R.string.upload_done_title),
                Words.count(context, R.plurals.upload_done_text, done), R.string.upload_done_title, needsPerson = false,
            )
        }
        !waiting
    }

    private fun serverOf(account: String): String? = sync.accountId(account)?.let { sync.server(it) }

    private fun senderFor(row: UploadRow, folder: RemotePath): Sender? {
        val id = sync.accountId(row.account) ?: return null
        val server = sync.server(id) ?: return null
        val key = sync.keys.read(id.value, row.slot, server) ?: return null
        return Sender(sync, id, server, key.token, folder)
    }

    fun startingNotification(): Notification {
        val row = sendable().firstOrNull() ?: return notifier.progressNotification(
            Words.text(context, R.string.upload_starting), R.string.upload_starting, 0, 0, 0, 0, cancelIntent(),
        )
        return progressNotification(RemotePath.parse(row.folder), 1, sendable().size, 0, row.size)
    }

    private fun progressNotification(folder: RemotePath, index: Int, total: Int, bytes: Long, bytesTotal: Long): Notification =
        notifier.progressNotification(
            Words.text(context, R.string.upload_progress_title, "folder" to folder.name.ifEmpty { folder.storage }),
            R.string.upload_starting, index, total, bytes, bytesTotal, cancelIntent(),
        )

    /** The progress when no user-initiated job carries it. */
    fun post(notification: Notification) = notifier.progress(PROGRESS_TAG) { notification }

    fun postDone() = notifier.progressDone(PROGRESS_TAG)

    private fun cancelIntent(): PendingIntent =
        PendingIntent.getBroadcast(context, 1, Intent(context, UploadCancel::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** The person's Cancel: what has not gone up is forgotten; what has, stays on the server. */
    fun cancelAll() {
        UploadSchedule.cancel(context)
        // ⚠ Not what another account left here when it was signed out.
        for (row in sendable()) drop(row)
        runBlocking { sweepKeys(null, null) }
        postDone()
        tell(0, 0, 0, active = false)
    }

    /** How many uploads are not through. */
    fun waiting(account: String): Int = store.uploadsOf(account).size

    /** The account goes with all it has here. The keys go with the account's others (FolderSync.forget). */
    fun forget(account: String) {
        for (row in store.uploadsOf(account)) drop(row)
        store.forget(account)
    }

    private fun drop(row: UploadRow) {
        store.removeUpload(row.id)
        letGo(row.source)
    }

    /** The outbox's copy, or the access to a file elsewhere, that no upload needs any more. */
    private fun letGo(source: String) {
        val uri = Uri.parse(source)
        if (uri.scheme == "file") {
            val file = File(uri.path.orEmpty())
            // Only the outbox's own copies.
            if (file.parentFile?.parentFile == outbox) {
                file.delete()
                file.parentFile?.delete()
            }
        } else if (store.uploads().none { it.source == source }) {
            runCatching { context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    /**
     * Revokes the upload keys no file needs any more. A server before 0.70
     * lets only the account's key do that: those wait for the next upload
     * (or the sign-out), and expire by themselves.
     */
    private suspend fun sweepKeys(account: String?, token: String?) = keys.withLock {
        val accounts = if (account != null) listOf(account) else sync.accountKeys()
        for (one in accounts) {
            val id = sync.accountId(one) ?: continue
            val server = sync.server(id) ?: continue
            for (slot in sync.keys.pins(id.value).filter { it <= FIRST_SLOT }) {
                if (store.slotInUse(one, slot)) continue
                val key = sync.keys.read(id.value, slot, server)
                if (key == null || sync.credentials.revoke(server, key.token, key.serverId, token) == Revocation.REVOKED) {
                    sync.keys.remove(id.value, slot)
                }
            }
        }
    }

    private fun tell(done: Int, total: Int, failed: Int, active: Boolean, refused: Int = 0) {
        listener?.invoke(JSObject().put("active", active).put("done", done).put("total", total).put("failed", failed).put("refused", refused))
    }

    companion object {
        private const val TAG = "filex-uploads"
        private const val PROGRESS_TAG = "uploads"
        const val OUTCOME = "uploads"

        /** Upload keys sit below this among an account's folder keys (kept folders count from 1 up). */
        const val FIRST_SLOT = -1000L
        private const val KEY_DAYS = 30

        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: UploadCenter? = null

        @JvmStatic
        fun get(context: Context): UploadCenter = instance ?: synchronized(this) {
            instance ?: UploadCenter(context.applicationContext).also { instance = it }
        }
    }
}
