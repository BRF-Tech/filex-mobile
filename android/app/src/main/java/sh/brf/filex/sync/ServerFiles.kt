package sh.brf.filex.sync

import android.content.Context
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.mgarmash.filex.api.FilexApiException
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.api.PreconditionFailedException
import io.github.mgarmash.filex.api.upload.FileUploadSource
import io.github.mgarmash.filex.api.upload.Uploader
import io.github.mgarmash.filex.data.repo.RoomUploadBookmarkStore
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.plan.conflictName
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import sh.brf.filex.FilexNativePlugin
import sh.brf.filex.LocalNetwork
import sh.brf.filex.LocalNetworkException
import sh.brf.filex.R
import sh.brf.filex.Words
import sh.brf.filex.transfer.BackgroundNotifier
import sh.brf.filex.transfer.BackgroundOptions
import sh.brf.filex.transfer.ServerCalls
import sh.brf.filex.transfer.ServerException

/**
 * The whole server in the Files app, beside the kept folders: listed as it is
 * browsed, a file fetched when it is opened, a save sent when the app that
 * wrote it is through.
 *
 * It works with the account's own key where that is at hand without asking
 * the person (FilexNativePlugin.tokenAtHand): stored without the lock, or
 * open in the app. No other key is made or stored for it. A locked account is
 * not here at all (FolderSync.shows), and what was fetched of it goes when it
 * locks. A save that has not reached the server stays, also then: it is the
 * only copy.
 */
class ServerFiles(private val sync: FolderSync) {
    private val context: Context = sync.context

    /** ⚠ The Files app ends a provider that keeps a listing for 20 s: this answers, or gives up, before. */
    private val quick = sync.http.newBuilder().connectTimeout(8, TimeUnit.SECONDS).callTimeout(14, TimeUnit.SECONDS).build()

    /** A file takes the time it takes; 30 s without a byte end it. */
    private val patient = sync.http.newBuilder().readTimeout(30, TimeUnit.SECONDS).build()
    private val calls = ServerCalls(quick, sync.userAgent)
    private val notifier = BackgroundNotifier(context).also { it.channels() }
    internal val edits = Edits(File(sync.syncDir, "edits"))
    private val listings = ConcurrentHashMap<String, Pair<Long, ServerFolder>>()
    private val fetching = ConcurrentHashMap<String, Any>()

    // --- the server ------------------------------------------------------

    /**
     * The server and the key: every call here begins with it. Android 17 would
     * let one to a server on the local network run into its timeout without the
     * permission; it is not begun, and the Files app shows the reason.
     */
    private fun key(id: AccountId): Pair<String, String> {
        val account = sync.accountKey(id)
        val server = sync.server(id)
        val token = account?.let { FilexNativePlugin.tokenAtHand(context, it) }
        if (server == null || token == null) throw ServerException(401, "the account's key is not at hand")
        if (LocalNetwork.blocked(context, server, LOOKUP_SECONDS)) throw LocalNetworkException()
        return server to token
    }

    private fun client(server: String, token: String, long: Boolean) = FilexClient(
        FilexClient.Config(baseUrl = server, tokenProvider = { token }, userAgent = sync.userAgent, okHttp = if (long) patient else quick),
    )

    fun storages(id: AccountId): List<String> {
        val (server, token) = key(id)
        return runBlocking { client(server, token, long = false).storages() }
    }

    /** A folder's listing, at most [maxAge] ms old. */
    fun look(id: AccountId, folder: RemotePath, maxAge: Long = FRESH_MS): ServerFolder {
        val name = "${id.value}\n$folder"
        listings[name]?.let { (at, known) -> if (System.nanoTime() / 1_000_000 - at < maxAge) return known }
        val (server, token) = key(id)
        val answer = calls.json("GET", server, "api/files/manager", token, query = mapOf("action" to "index", "path" to folder.toString()))
        val read = ServerFolder.parse(folder, answer)
        if (listings.size > MAX_LISTINGS) listings.clear()
        listings[name] = System.nanoTime() / 1_000_000 to read
        return read
    }

    /** What was last seen of a folder, for when the server does not answer. */
    fun lastSeen(id: AccountId, folder: RemotePath): ServerFolder? = listings["${id.value}\n$folder"]?.second

    fun entry(id: AccountId, path: RemotePath, maxAge: Long = FRESH_MS): ServerEntry? =
        look(id, path.parent(), maxAge).entries.firstOrNull { it.path == path }

    private fun changed(id: AccountId, folder: RemotePath) {
        listings.remove("${id.value}\n$folder")
        val shown = DocumentsContract.buildChildDocumentsUri(FolderDocumentsProvider.authority(context), FolderDocumentsProvider.serverId(id, folder))
        context.contentResolver.notifyChange(shown, null)
    }

    // --- reading ---------------------------------------------------------

    /**
     * The file's bytes on this phone: a save that is still on its way, a copy
     * of this very version fetched before, or a new one. Blocks; the caller's
     * [signal] ends it.
     */
    fun fetch(id: AccountId, path: RemotePath, signal: CancellationSignal?): File {
        edits.latest(id, path)?.let { return it.content }
        val entry = entry(id, path, maxAge = 0) ?: throw FileNotFoundException("not on the server")
        if (entry.dir) throw FileNotFoundException("document is not a file")
        val target = copyOf(id, path, entry.signature)
        synchronized(fetching.getOrPut(target.name) { Any() }) {
            if (target.isFile) {
                target.setLastModified(System.currentTimeMillis())
                return target
            }
            makeRoom(entry.size)
            target.parentFile?.mkdirs()
            val part = File(target.path + ".part")
            try {
                download(id, entry, part, signal)
                if (!part.renameTo(target)) throw IOException("could not keep the file")
                // Locked while it came: nothing of it stays.
                if (!may(id)) {
                    target.delete()
                    throw FileNotFoundException("account is not available")
                }
                return target
            } finally {
                part.delete()
                fetching.remove(target.name)
            }
        }
    }

    private fun download(id: AccountId, entry: ServerEntry, to: File, signal: CancellationSignal?) {
        val (server, token) = key(id)
        val url = "$server/api/files/manager".toHttpUrl().newBuilder()
            .addQueryParameter("action", "download").addQueryParameter("path", entry.path.toString()).build()
        val call = patient.newCall(
            Request.Builder().url(url).header("Authorization", "Bearer $token").header("User-Agent", sync.userAgent).build(),
        )
        signal?.setOnCancelListener { call.cancel() }
        val tag = "open-${entry.path.hashCode()}"
        val began = System.nanoTime()
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw ServerException(response.code, "download: HTTP ${response.code}")
                response.body.byteStream().use { from ->
                    to.outputStream().use { out ->
                        val buffer = ByteArray(256 * 1024)
                        var done = 0L
                        while (true) {
                            val n = from.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            done += n
                            // A file that is here in a moment needs no notification.
                            if (System.nanoTime() - began > SHOW_AFTER_NS) {
                                notifier.progress(tag) {
                                    notifier.progressNotification(
                                        Words.text(context, R.string.files_opening, "name" to entry.path.name),
                                        R.string.files_public_progress, 0, 1, done, entry.size,
                                    )
                                }
                            }
                        }
                        if (entry.size >= 0 && done != entry.size) throw IOException("${entry.size} bytes were listed, $done came")
                    }
                }
            }
        } catch (error: IOException) {
            if (signal?.isCanceled == true) throw OperationCanceledException()
            throw error
        } finally {
            signal?.setOnCancelListener(null)
            notifier.progressDone(tag)
        }
    }

    /** Whether the Files app may have anything of the account's now. */
    private fun may(id: AccountId) = sync.shows(id) && sync.showsServer(id)

    private fun copies(id: AccountId) = File(File(context.cacheDir, "server-files"), id.value)

    private fun copyOf(id: AccountId, path: RemotePath, signature: String) = File(copies(id), digest("$path\n$signature"))

    /** Fetched copies stay under 512 MB together; the ones not opened longest go first. */
    private fun makeRoom(bytes: Long) {
        val (parts, whole) = File(context.cacheDir, "server-files").listFiles().orEmpty().flatMap { it.listFiles().orEmpty().asList() }
            .partition { it.name.endsWith(".part") }
        // Left by a process that ended while it fetched.
        for (part in parts) if (!fetching.containsKey(part.name.removeSuffix(".part"))) part.delete()
        val all = whole.sortedBy { it.lastModified() }
        var held = all.sumOf { it.length() }
        for (file in all) {
            if (held + bytes <= MAX_COPIES) return
            held -= file.length()
            file.delete()
        }
    }

    // --- changes ---------------------------------------------------------

    /** Says no before anything is written: the account may not, or only the page can (an encrypted folder). */
    private fun mayChange(folder: ServerFolder, entry: ServerEntry? = null) {
        if (folder.encrypted) throw FileNotFoundException(Words.text(context, R.string.files_encrypted))
        if (folder.readOnly || !(entry?.writable ?: folder.writable)) throw ServerException(403, "nothing can be changed there")
    }

    /** An empty file, on the server at once: whether the person may make one there is known before the app writes it. */
    fun create(id: AccountId, folder: RemotePath, name: String): RemotePath {
        val (server, token) = key(id)
        val empty = File.createTempFile("new", null, context.cacheDir)
        try {
            for (n in 0..50) {
                val there = look(id, folder, maxAge = 0)
                mayChange(there)
                val free = sh.brf.filex.transfer.Names.numbered(name, n)
                if (there.entries.any { it.path.name.equals(free, ignoreCase = true) }) continue
                try {
                    runBlocking { client(server, token, long = false).uploadMultipart(folder, free, FileUploadSource(empty), "none") {} }
                    return folder.child(free)
                } catch (taken: PreconditionFailedException) {
                    continue
                }
            }
            throw FileNotFoundException("no free name")
        } finally {
            empty.delete()
            changed(id, folder)
        }
    }

    fun makeFolder(id: AccountId, folder: RemotePath, name: String): RemotePath {
        val (server, token) = key(id)
        val made = folder.child(name)
        val there = look(id, folder, maxAge = 0)
        mayChange(there)
        if (there.entries.any { it.path.name.equals(name, ignoreCase = true) }) throw FileNotFoundException("document already exists")
        runBlocking { client(server, token, long = false).mkdir(made) }
        changed(id, folder)
        return made
    }

    fun rename(id: AccountId, path: RemotePath, name: String): RemotePath {
        val (server, token) = key(id)
        val to = path.parent().child(name)
        if (to == path) return to
        val there = look(id, path.parent(), maxAge = 0)
        mayChange(there, there.entries.firstOrNull { it.path == path })
        if (there.entries.any { it.path == to }) throw FileNotFoundException("document already exists")
        calls.json(
            "POST", server, "api/files/manager", token,
            body = buildJsonObject { put("path", path.parent().toString()); put("item", path.toString()); put("name", name) },
            query = mapOf("action" to "rename"),
        )
        edits.moved(id, path, to)
        changed(id, path.parent())
        return to
    }

    /** To the server's own trash. */
    fun delete(id: AccountId, path: RemotePath) {
        val (server, token) = key(id)
        val there = look(id, path.parent())
        mayChange(there, there.entries.firstOrNull { it.path == path })
        runBlocking { client(server, token, long = false).delete(path) }
        edits.forget(id, path)
        changed(id, path.parent())
    }

    /**
     * A copy for an app to write into. [keep]: it starts with what the file
     * holds now, else empty; [clears]: the app asked for it empty (Edits.begin).
     * [hand] gives it to the app.
     */
    internal fun edit(id: AccountId, path: RemotePath, keep: Boolean, clears: Boolean, signal: CancellationSignal?): Edits.Edit {
        val waiting = edits.latest(id, path)
        val now = if (waiting == null) entry(id, path, maxAge = 0) ?: throw FileNotFoundException("not on the server") else null
        if (now?.dir == true) throw FileNotFoundException("document is not a file")
        // With a save that waits the server may be away; what was last seen has to do then.
        val folder = try { look(id, path.parent()) } catch (error: IOException) { if (waiting == null) throw error else lastSeen(id, path.parent()) }
        if (folder != null) mayChange(folder, folder.entries.firstOrNull { it.path == path })
        val from = if (keep) fetch(id, path, signal) else null
        return edits.begin(id, path, base = waiting?.let { "$AFTER${it.id}" } ?: requireNotNull(now).signature, from = from, clears = clears)
    }

    /**
     * The file for the app to write into. Closed by the app it is a save; let
     * go of in any other way it is what there is of one (Edits.abandon).
     */
    internal fun hand(edit: Edits.Edit, mode: Int): ParcelFileDescriptor {
        val watch = Watch(edit)
        watches[edit.id] = watch
        watch.startWatching()
        // This process may end while the app writes: a later run finds what is left.
        plan(AGAIN, ExistingWorkPolicy.KEEP, afterMs = OPEN_MS)
        return try {
            ParcelFileDescriptor.open(edit.content, mode, Handler(Looper.getMainLooper())) { error ->
                // Taken over whole (detachFd): only the system sees that one closed.
                if (error is ParcelFileDescriptor.FileDescriptorDetachedException) watch.whenClosed { ended(edit, Edits.Doubt.HANDED) }
                else ended(edit, if (error == null) null else Edits.Doubt.CUT)
            }
        } catch (error: IOException) {
            unwatch(edit)
            edits.drop(edit)
            throw error
        }
    }

    private fun ended(edit: Edits.Edit, doubt: Edits.Doubt?) {
        unwatch(edit)
        later.execute {
            if (if (doubt == null) edits.close(edit) else edits.abandon(edit, doubt)) schedule()
        }
    }

    private fun unwatch(edit: Edits.Edit) {
        watches.remove(edit.id)?.stopWatching()
    }

    /** Notices the last writer of a file close it, whichever app that is. */
    @Suppress("DEPRECATION") // The one with a File needs Android 10.
    private class Watch(edit: Edits.Edit) : FileObserver(edit.content.path, CLOSE_WRITE) {
        private var closed = false
        private var then: (() -> Unit)? = null

        override fun onEvent(event: Int, path: String?) {
            val next = synchronized(this) { closed = true; then.also { then = null } }
            next?.invoke()
        }

        fun whenClosed(work: () -> Unit) {
            val now = synchronized(this) { if (!closed) then = work; closed }
            if (now) work()
        }
    }

    /**
     * What waits is sent now, however far off the next try was. [again]: the
     * refused ones too (the app was opened, or the person asked).
     */
    fun resume(again: Boolean) {
        later.execute { if (edits.any()) schedule(again) }
    }

    /** "Only on Wi-Fi" changed: a run going on stops, and what is left goes under the new rule. */
    fun networkChanged() {
        later.execute {
            if (!edits.any()) return@execute
            WorkManager.getInstance(context).cancelUniqueWork(AGAIN)
            plan(WORK, ExistingWorkPolicy.REPLACE)
        }
    }

    private fun schedule(again: Boolean = false) {
        plan(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, again = again)
        plan(LATE, ExistingWorkPolicy.KEEP, afterMs = LATE_MS)
    }

    /**
     * Three jobs, none of which ever waits in the other's way: [WORK] at once,
     * [AGAIN] after a try that did not get through, and [LATE], which needs no
     * network and tells the person of what still waits.
     */
    private fun plan(name: String, policy: ExistingWorkPolicy, afterMs: Long = 0, turn: Int = 0, again: Boolean = false) {
        val network = if (BackgroundOptions.wifiOnly(context)) NetworkType.UNMETERED else NetworkType.CONNECTED
        val request = OneTimeWorkRequestBuilder<ServerEditWorker>()
            .setInputData(workDataOf("what" to name, "turn" to turn, "again" to again))
            .setInitialDelay(afterMs, TimeUnit.MILLISECONDS)
            .apply { if (name != LATE) setConstraints(Constraints.Builder().setRequiredNetworkType(network).build()) }
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(name, policy, request).result.get()
    }

    /** One run of [plan]'s jobs. */
    internal suspend fun run(what: String, turn: Int, again: Boolean) = withContext(Dispatchers.IO) {
        if (what == LATE) {
            if (tellLate()) plan(LATE, ExistingWorkPolicy.APPEND_OR_REPLACE, afterMs = LATE_MS)
            return@withContext
        }
        val left = !send(again)
        val wait = when {
            left -> (TRY_MS shl turn.coerceAtMost(10)).coerceAtMost(LONGEST_MS)
            edits.anyOpen() -> OPEN_MS
            else -> return@withContext
        }
        // Behind this one when it is that job itself, which replacing would end.
        val policy = if (what == AGAIN) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
        plan(AGAIN, policy, afterMs = wait, turn = if (left) turn + 1 else 0)
    }

    /** True: some are not late yet. */
    private fun tellLate(): Boolean {
        val open = edits.waiting().filter { it.refused == null && !it.told }
        val (late, young) = open.partition { System.currentTimeMillis() - it.made >= LATE_MS }
        for (edit in late) {
            // A locked account's file has no name outside the app.
            val title = if (sync.shows(edit.account)) Words.text(context, R.string.sync_failed_title, "folder" to edit.path.name) else Words.text(context, R.string.files_late_title)
            notifier.outcome("save-${edit.id}", title, Words.text(context, R.string.files_late), R.string.files_public_problem, needsPerson = true)
            edits.told(edit.id)
        }
        return young.isNotEmpty()
    }

    /**
     * Sends every save that is through, oldest first; one that does not get
     * through does not hold up the others. False: something is left to try
     * again. What the server refused is not: it waits for the person, or for
     * [again].
     */
    suspend fun send(again: Boolean = false): Boolean = sending.withLock {
        withContext(Dispatchers.IO) {
            var clear = true
            for (id in edits.ready()) {
                // Read now: the save before it may have moved what it replaces.
                val edit = edits.read(id)?.takeIf { !it.open } ?: continue
                if (edit.refused != null && !again) continue
                val account = sync.accountKey(edit.account) ?: continue
                // Behind the lock again: it goes when the person opens the account (resume).
                if (FilexNativePlugin.tokenAtHand(context, account) == null) continue
                // Android keeps the app from the server: the person is told, once (LocalNetwork).
                if (sync.server(edit.account)?.let { LocalNetwork.stops(context, account, it) } == true) {
                    clear = false
                    continue
                }
                try {
                    // A large upload is written down in the engine's database, under the
                    // account's row there; one that never kept a folder has none yet.
                    val (server, token) = key(edit.account)
                    if (sync.ensureAccount(account, server, token, known = edit.account) != edit.account) throw IOException("the account has another id now")
                    val beside = if (edit.doubt != null) sendBeside(edit) else null.also { sendOne(edit) }
                    notifier.outcomeGone("save-${edit.id}")
                    // Not of an account that went, or got another id, while it was sent.
                    if (beside != null && sync.accountKey(edit.account) != null) {
                        notifier.outcome(
                            unfinishedTag(edit.account) + digest("${edit.path.parent().child(beside)}"), Words.text(context, R.string.sync_failed_title, "folder" to edit.path.name),
                            Words.text(context, R.string.files_unfinished, "name" to beside), R.string.files_public_problem, needsPerson = true,
                        )
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // Locked while it went: that was the phone's no, not the server's.
                    if (FilexNativePlugin.tokenAtHand(context, account) == null) continue
                    val status = refusal(error)
                    if (status == null) {
                        clear = false
                        continue
                    }
                    // Signed out meanwhile: there is nobody to tell, and no save.
                    if (edits.read(edit.id) == null) continue
                    edits.refuse(edit.id, status)
                    if (edit.refused == null) {
                        notifier.outcome(
                            "save-${edit.id}", Words.text(context, R.string.sync_failed_title, "folder" to edit.path.name),
                            Words.text(context, R.string.files_save_failed), R.string.files_public_problem, needsPerson = true,
                        )
                    }
                }
            }
            clear
        }
    }

    /**
     * What an app left without finishing: next to the file, which stays as it
     * is. Returns its name, chosen once (Edits.beside): a try that ended after
     * the upload finds its own copy there and makes no second one.
     *
     * One the app closed ([Edits.Doubt.HANDED]) replaces the copy that an
     * earlier such save of this file left, unless somebody changed it. One that
     * was cut off gets a copy of its own: it may be less than what is there.
     */
    private suspend fun sendBeside(edit: Edits.Edit): String {
        val (server, token) = key(edit.account)
        val uploader = Uploader(client(server, token, long = true), server)
        val bookmarks = RoomUploadBookmarkStore(sync.database.uploadBookmarkDao(), edit.account)
        val folder = edit.path.parent()
        val stamp = stamp(edit.content)
        val replaces = edit.doubt == Edits.Doubt.HANDED
        var name = edit.beside
        var landed = edit.landed
        var sent = false
        var uploaded = false
        for (turn in 0..50) {
            val there = look(edit.account, folder, maxAge = 0).entries
            val last = if (replaces) edits.besides(edit.account).firstOrNull { it.path == edit.path } else null
            if (name == null) {
                name = last?.takeIf { old -> there.any { it.path.name == old.name && it.signature == old.signature } }?.name
                    ?: freeName(unfinishedName(edit.path.name, ZonedDateTime.now()), there)
                edits.beside(edit.id, name)
                landed = null
            }
            val now = there.firstOrNull { it.path.name.equals(name, ignoreCase = true) }
            val whole = now != null && if (uploaded) !now.dir && now.size == edit.content.length() else holds(edit, now)
            // ⚠ In stages the server lists a file, and gives it out, before it is
            // stored. Unless it said that it was, the listing proves nothing.
            if (now != null && whole && (landed != null || !uploader.inStages(now.size))) {
                edits.landed(edit.id, now.signature)
                // Signed out meanwhile: nothing of it is written down.
                if (replaces && edits.read(edit.id) != null) edits.sentBeside(Edits.Beside(edit.account, edit.path, now.path.name, now.signature))
                sent = true
                break
            }
            if (uploaded) throw IOException("the server does not list what there is, or not all of it")
            val expect = when {
                now == null -> "none"
                whole || now.signature == landed || (last != null && last.name == now.path.name && last.signature == now.signature) -> now.signature
                landed != null -> throw listedOtherwise()
                else -> { name = null; continue }
            }
            try {
                uploader.upload(folder, name, FileUploadSource(edit.content), edit.content.path, edit.content.lastModified(), expect, bookmarks)
                uploaded = true
                landed = ""
                edits.landed(edit.id, landed)
            } catch (crossed: PreconditionFailedException) {
                name = null
            }
        }
        if (!sent) throw IOException("no free name for what there is")
        changed(edit.account, folder)
        // Kept until nobody writes to it any more; what comes then takes this copy's place.
        if (stamp(edit.content) != stamp) throw IOException("the file is still being written")
        edits.done(edit, null)
        return name ?: throw IOException("no name")
    }

    /**
     * The upload got through, and what the server lists is still something
     * else. Another try, or another name, would leave one more such file: the
     * save waits for the person ([refusal]).
     */
    private fun listedOtherwise() = ServerException(409, "the server took the save and lists something else")

    /** Whether the server's file has the very bytes of the save. */
    private fun holds(edit: Edits.Edit, there: ServerEntry): Boolean {
        if (there.dir || there.size != edit.content.length()) return false
        val theirs = File.createTempFile("theirs", null, context.cacheDir)
        try {
            download(edit.account, there, theirs, null)
            return same(theirs, edit.content)
        } finally {
            theirs.delete()
        }
    }

    private fun freeName(name: String, there: List<ServerEntry>): String {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        for (n in 1..50) {
            val free = if (n == 1) name else "${name.substring(0, dot)} ($n)${name.substring(dot)}"
            if (there.none { it.path.name.equals(free, ignoreCase = true) }) return free
        }
        throw IOException("no free name beside the file")
    }

    /** How the tags of the account's notices about unfinished copies begin. */
    private fun unfinishedTag(id: AccountId) = "unfinished-${id.value}-"

    private fun stamp(file: File) = "${file.length()}:${file.lastModified()}"

    /**
     * The rules of the kept folders (android/core SyncEngine): when the file
     * changed on the server since the app opened it, both stay: this phone's
     * under the name, the server's beside it as "(server copy ...)".
     */
    private suspend fun sendOne(edit: Edits.Edit) {
        val (server, token) = key(edit.account)
        val api = client(server, token, long = true)
        val folder = edit.path.parent()
        val uploader = Uploader(api, server)
        val bookmarks = RoomUploadBookmarkStore(sync.database.uploadBookmarkDao(), edit.account)
        // One change at a time of one file: the edit before it did not get through.
        // One the server refused is no such change: this save takes its place.
        val instead = ArrayList<Edits.Edit>()
        var base = edit.base
        while (base.startsWith(AFTER)) {
            val before = edits.read(base.removePrefix(AFTER))
            if (before != null && before.refused == null) throw IOException("the save before this one is still waiting")
            // Gone: it got through just as this one began, so what it made there is
            // not known. "none" has the server's file compared, and kept when it differs.
            base = before?.let { it.landed?.ifEmpty { null } ?: it.base } ?: "none"
            if (before != null) instead += before
        }
        for (turn in 0..3) {
            try {
                val sent = uploader.upload(folder, edit.path.name, FileUploadSource(edit.content), edit.content.path, edit.content.lastModified(), base, bookmarks)
                changed(edit.account, folder)
                val (size, now) = sent.entry?.let { it.size to "${it.size}:${it.lastModified}" } ?: entry(edit.account, edit.path, maxAge = 0)?.let { it.size to it.signature }
                    ?: throw IOException("the server does not list the save")
                // ⚠ The only copy goes when the server is seen to have it, not before.
                if (size != edit.content.length()) {
                    edits.landed(edit.id, entry(edit.account, edit.path, maxAge = 0)?.signature ?: now)
                    throw IOException("the server has $size bytes of the save")
                }
                remember(edit, now)
                for (one in instead) {
                    notifier.outcomeGone("save-${one.id}")
                    edits.done(one, null)
                }
                edits.done(edit, now)
                return
            } catch (crossed: PreconditionFailedException) {
                val there = entry(edit.account, edit.path, maxAge = 0)
                if (there == null) {
                    // Deleted there, changed here: the change stays.
                    base = "none"
                    continue
                }
                if (there.dir) throw ServerException(409, "a folder has the name now")
                // What the last try put there itself is no change of somebody else's.
                if (there.signature == edit.landed) throw listedOtherwise()
                val theirs = File.createTempFile("theirs", null, context.cacheDir)
                try {
                    download(edit.account, there, theirs, null)
                    if (!same(theirs, edit.content)) {
                        putBeside(uploader, bookmarks, edit.account, folder, conflictName(edit.path.name, ZonedDateTime.now()), theirs)
                        sync.notifier.problem(CONFLICTS, SyncNotifier.Problem.CONFLICT, folder.name.ifEmpty { folder.storage })
                    }
                } finally {
                    theirs.delete()
                }
                base = there.signature
            }
        }
        throw IOException("the file keeps changing on the server")
    }

    /** The copy just sent is the one the server has now: opening it again fetches nothing. Not of an account that locked meanwhile. */
    private fun remember(edit: Edits.Edit, signature: String) {
        if (!may(edit.account)) return
        val copy = copyOf(edit.account, edit.path, signature)
        copy.parentFile?.mkdirs()
        edit.content.copyTo(copy, overwrite = true)
        if (!may(edit.account)) copy.delete()
    }

    private suspend fun putBeside(uploader: Uploader, bookmarks: RoomUploadBookmarkStore, id: AccountId, folder: RemotePath, name: String, file: File): String {
        for (n in 1..50) {
            val free = freeName(name, look(id, folder, maxAge = 0).entries)
            try {
                uploader.upload(folder, free, FileUploadSource(file), "$id beside $folder/$free", file.lastModified(), "none", bookmarks)
                return free
            } catch (taken: PreconditionFailedException) {
                continue
            }
        }
        throw IOException("no free name for the server's copy")
    }

    // --- what waits, in the app ------------------------------------------

    internal fun waiting(id: AccountId): List<Edits.Edit> = edits.waiting(id)

    internal fun waitingOne(id: AccountId, edit: String): Edits.Edit? = edits.waiting(id).firstOrNull { it.id == edit }

    /** The person let it go. */
    fun letGo(id: AccountId, edit: String) {
        val one = waitingOne(id, edit) ?: return
        edits.done(one, null)
        notifier.outcomeGone("save-$edit")
        changed(id, one.path.parent())
    }

    // --- the account goes ------------------------------------------------

    /** Locked, or taken out of the Files app: the copies fetched of it go. A save that is through waits for the lock to open. */
    fun locked(id: AccountId) {
        copies(id).deleteRecursively()
        listings.keys.removeAll { it.startsWith(id.value) }
    }

    /** Signed out. */
    fun forget(id: AccountId) {
        locked(id)
        for (edit in edits.waiting(id)) notifier.outcomeGone("save-${edit.id}")
        notifier.outcomesGone(unfinishedTag(id))
        edits.forget(id, null)
    }

    /** The server's account has another id here now: what waits goes along. */
    fun reassign(from: AccountId, to: AccountId) {
        locked(from)
        // They name the old id, which nothing would find any more.
        notifier.outcomesGone(unfinishedTag(from))
        edits.reassign(from, to)
    }

    companion object {
        private const val FRESH_MS = 10_000L

        /** With [quick]'s 14 s still under the 20 s the Files app waits. */
        private const val LOOKUP_SECONDS = 4L
        private const val MAX_LISTINGS = 500
        private const val MAX_COPIES = 512L shl 20
        private const val SHOW_AFTER_NS = 2_000_000_000L
        private const val WORK = "server-edits"
        private const val AGAIN = "server-edits-again"
        private const val LATE = "server-edits-late"
        private const val TRY_MS = 30_000L
        private const val LONGEST_MS = 60 * 60_000L
        private const val OPEN_MS = 15 * 60_000L
        internal const val LATE_MS = 60 * 60_000L
        internal const val AFTER = "after:"

        /** The tag of the conflict notification; kept folders count from 1. */
        private const val CONFLICTS = 0L
        private val later = Executors.newSingleThreadExecutor()
        private val sending = Mutex()
        private val watches = ConcurrentHashMap<String, Watch>()

        /**
         * The status of a no that trying again does not change: no right, no
         * room, too large, the folder gone. Null for what may pass by itself.
         */
        internal fun refusal(error: Exception): Int? {
            if ((error as? FolderSyncException)?.code == "refused") return 401
            val status = (error as? ServerException)?.status ?: (error as? FilexApiException)?.status ?: return null
            return status.takeIf { it == 507 || (it in 400..499 && it !in setOf(408, 412, 423, 425, 429)) }
        }

        internal fun unfinishedName(name: String, now: ZonedDateTime): String {
            val beside = conflictName(name, now)
            val at = beside.lastIndexOf("(server copy ")
            return beside.replaceRange(at, at + "(server copy ".length, "(unfinished copy ")
        }

        internal fun digest(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        internal fun same(a: File, b: File): Boolean {
            if (a.length() != b.length()) return false
            a.inputStream().buffered().use { one ->
                b.inputStream().buffered().use { two ->
                    while (true) {
                        val x = one.read()
                        if (x != two.read()) return false
                        if (x < 0) return true
                    }
                }
            }
        }
    }
}

/** One line of a server listing. */
data class ServerEntry(val path: RemotePath, val dir: Boolean, val size: Long, val modified: Long, val mime: String?, val perm: String? = null) {
    val writable: Boolean get() = writes(perm)

    /** What an upload's `expect` names this version by. */
    val signature: String get() = "$size:$modified"
}

data class ServerFolder(
    val entries: List<ServerEntry>,
    val readOnly: Boolean,
    /** End-to-end encrypted, or inside a vault: only the page can read it, it holds the key. */
    val encrypted: Boolean,
    val perm: String? = null,
) {
    val writable: Boolean get() = writes(perm)
    val takes: Boolean get() = writable && !readOnly && !encrypted

    companion object {
        /** An older server says no level. */
        fun writes(perm: String?): Boolean = perm.isNullOrEmpty() || perm == "editor" || perm == "owner"

        fun parse(folder: RemotePath, answer: JsonObject): ServerFolder {
            fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
            fun JsonObject.number(name: String) = (this[name] as? JsonPrimitive)?.longOrNull ?: 0L
            val rows = (answer["files"] as? JsonArray) ?: throw IOException("unreadable listing")
            return ServerFolder(
                entries = rows.mapNotNull { it as? JsonObject }.mapNotNull { row ->
                    val name = row.text("basename")?.takeIf { it.isNotEmpty() && it != "." && it != ".." && !it.contains('/') } ?: return@mapNotNull null
                    val dir = row.text("type") == "dir"
                    ServerEntry(folder.child(name), dir, if (dir) 0 else row.number("size"), row.number("last_modified"), row.text("mime_type")?.takeIf { it.isNotEmpty() }, row.text("perm") ?: answer.text("perm"))
                },
                readOnly = (answer["read_only"] as? JsonPrimitive)?.booleanOrNull ?: false,
                encrypted = !answer.text("e2e_root").isNullOrEmpty() || !answer.text("e2e_vault_root").isNullOrEmpty(),
                perm = answer.text("perm"),
            )
        }
    }
}

private fun writes(perm: String?) = ServerFolder.writes(perm)

/** Sends the saves (ServerFiles.run), which plans the next try itself: a job that waits to be repeated would hold up the ones behind it. */
class ServerEditWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val what = inputData.getString("what") ?: return Result.success()
        FolderSync.get(applicationContext).files.run(what, inputData.getInt("turn", 0), inputData.getBoolean("again", false))
        return Result.success()
    }
}
