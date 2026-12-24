package sh.brf.filex.sync

import android.content.Context
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
 * locks.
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
                if (!sync.shows(id)) {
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
                                        context.getString(R.string.files_opening, entry.path.name),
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

    private fun copies(id: AccountId) = File(File(context.cacheDir, "server-files"), id.value)

    private fun copyOf(id: AccountId, path: RemotePath, signature: String) = File(copies(id), digest("$path\n$signature"))

    /** Fetched copies stay under 512 MB together; the ones not opened longest go first. */
    private fun makeRoom(bytes: Long) {
        val all = File(context.cacheDir, "server-files").listFiles().orEmpty().flatMap { it.listFiles().orEmpty().asList() }
            .filter { !it.name.endsWith(".part") }.sortedBy { it.lastModified() }
        var held = all.sumOf { it.length() }
        for (file in all) {
            if (held + bytes <= MAX_COPIES) return
            held -= file.length()
            file.delete()
        }
    }

    // --- changes ---------------------------------------------------------

    /** An empty file, on the server at once: whether the person may make one there is known before the app writes it. */
    fun create(id: AccountId, folder: RemotePath, name: String): RemotePath {
        val (server, token) = key(id)
        val empty = File.createTempFile("new", null, context.cacheDir)
        try {
            for (n in 0..50) {
                val there = look(id, folder, maxAge = 0)
                if (there.readOnly || there.encrypted) throw FileNotFoundException("nothing can be put there")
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
        if (look(id, folder, maxAge = 0).entries.any { it.path.name.equals(name, ignoreCase = true) }) throw FileNotFoundException("document already exists")
        runBlocking { client(server, token, long = false).mkdir(made) }
        changed(id, folder)
        return made
    }

    fun rename(id: AccountId, path: RemotePath, name: String): RemotePath {
        val (server, token) = key(id)
        val to = path.parent().child(name)
        if (to == path) return to
        if (look(id, path.parent(), maxAge = 0).entries.any { it.path == to }) throw FileNotFoundException("document already exists")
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
        runBlocking { client(server, token, long = false).delete(path) }
        edits.forget(id, path)
        changed(id, path.parent())
    }

    /**
     * A copy for an app to write into. [keep]: it starts with what the file
     * holds now, else empty. [through] sends it.
     */
    internal fun edit(id: AccountId, path: RemotePath, keep: Boolean, signal: CancellationSignal?): Edits.Edit {
        val waiting = edits.latest(id, path)
        val now = if (waiting == null) entry(id, path, maxAge = 0) ?: throw FileNotFoundException("not on the server") else null
        if (now != null && (now.dir || look(id, path.parent()).let { it.readOnly || it.encrypted })) throw FileNotFoundException("the file cannot be written")
        val from = if (keep) fetch(id, path, signal) else null
        return edits.begin(id, path, base = waiting?.let { "$AFTER${it.id}" } ?: requireNotNull(now).signature, from = from)
    }

    internal fun through(edit: Edits.Edit) {
        later.execute {
            if (edits.close(edit)) schedule()
        }
    }

    /** An account's key is at hand again, or the app started: saves that waited go on. [now]: also when the next try is hours away. */
    fun resume(now: Boolean = false) {
        later.execute { if (edits.any()) schedule(now) }
    }

    private fun schedule(now: Boolean = false) {
        val network = if (BackgroundOptions.wifiOnly(context)) NetworkType.UNMETERED else NetworkType.CONNECTED
        val request = OneTimeWorkRequestBuilder<ServerEditWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        // A run going now may have passed this one already; behind a failed one a new one starts.
        val work = WorkManager.getInstance(context)
        val waits = now && work.getWorkInfosForUniqueWork(WORK).get().none { it.state == WorkInfo.State.RUNNING }
        work.enqueueUniqueWork(WORK, if (waits) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, request).result.get()
    }

    /** Sends every save that is through, oldest first. False: something is left to try again. */
    suspend fun send(): Boolean = withContext(Dispatchers.IO) {
        var clear = true
        for (id in edits.ready()) {
            // Read now: the save before it may have moved what it replaces.
            val edit = edits.read(id)?.takeIf { !it.open } ?: continue
            val account = sync.accountKey(edit.account)
            if (account == null) {
                edits.done(edit, null)
                continue
            }
            // Behind the lock again: it goes when the person opens the account (resume).
            if (FilexNativePlugin.tokenAtHand(context, account) == null) continue
            // Android keeps the app from the server: the person is told, once (LocalNetwork).
            if (sync.server(edit.account)?.let { LocalNetwork.stops(context, account, it) } == true) {
                clear = false
                continue
            }
            try {
                sendOne(edit)
                notifier.outcomeGone("save-${edit.id}")
            } catch (error: IOException) {
                clear = false
                val lost = error !is FilexApiException && error !is ServerException
                if (!lost) {
                    notifier.outcome(
                        "save-${edit.id}", context.getString(R.string.sync_failed_title, edit.path.name),
                        context.getString(R.string.files_save_failed), R.string.files_public_problem, needsPerson = true,
                    )
                }
            }
        }
        clear && !edits.anyOpen()
    }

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
        val before = edit.base.takeIf { it.startsWith(AFTER) }?.removePrefix(AFTER)
        if (before != null && edits.read(before) != null) throw IOException("the save before this one is still waiting")
        // It got through just as this one began, so what it made there is not
        // known: "none" has the server's file compared, and kept when it differs.
        var base = if (before != null) "none" else edit.base
        for (turn in 0..3) {
            try {
                val sent = uploader.upload(folder, edit.path.name, FileUploadSource(edit.content), edit.content.path, edit.content.lastModified(), base, bookmarks)
                changed(edit.account, folder)
                val now = sent.entry?.let { "${it.size}:${it.lastModified}" } ?: runCatching { entry(edit.account, edit.path, maxAge = 0)?.signature }.getOrNull()
                // The copy just sent is the one the server has now: opening it again fetches nothing.
                if (now != null) copyOf(edit.account, edit.path, now).let { copy -> copy.parentFile?.mkdirs(); edit.content.copyTo(copy, overwrite = true) }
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

    private suspend fun putBeside(uploader: Uploader, bookmarks: RoomUploadBookmarkStore, id: AccountId, folder: RemotePath, name: String, file: File) {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        for (n in 1..50) {
            val free = if (n == 1) name else "${name.substring(0, dot)} ($n)${name.substring(dot)}"
            if (look(id, folder, maxAge = 0).entries.any { it.path.name.equals(free, ignoreCase = true) }) continue
            try {
                uploader.upload(folder, free, FileUploadSource(file), "$id beside $folder/$free", file.lastModified(), "none", bookmarks)
                return
            } catch (taken: PreconditionFailedException) {
                continue
            }
        }
        throw IOException("no free name for the server's copy")
    }

    // --- the account goes ------------------------------------------------

    /** Locked: the copies fetched of it go. A save that is through waits for the lock to open. */
    fun locked(id: AccountId) {
        copies(id).deleteRecursively()
        listings.keys.removeAll { it.startsWith(id.value) }
    }

    /** Signed out. */
    fun forget(id: AccountId) {
        locked(id)
        edits.forget(id, null)
    }

    companion object {
        private const val FRESH_MS = 10_000L

        /** With [quick]'s 14 s still under the 20 s the Files app waits. */
        private const val LOOKUP_SECONDS = 4L
        private const val MAX_LISTINGS = 500
        private const val MAX_COPIES = 512L shl 20
        private const val SHOW_AFTER_NS = 2_000_000_000L
        private const val WORK = "server-edits"
        internal const val AFTER = "after:"

        /** The tag of the conflict notification; kept folders count from 1. */
        private const val CONFLICTS = 0L
        private val later = Executors.newSingleThreadExecutor()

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
data class ServerEntry(val path: RemotePath, val dir: Boolean, val size: Long, val modified: Long, val mime: String?) {
    /** What an upload's `expect` names this version by. */
    val signature: String get() = "$size:$modified"
}

data class ServerFolder(
    val entries: List<ServerEntry>,
    val readOnly: Boolean,
    /** End-to-end encrypted, or inside a vault: only the page can read it, it holds the key. */
    val encrypted: Boolean,
) {
    companion object {
        fun parse(folder: RemotePath, answer: JsonObject): ServerFolder {
            fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
            fun JsonObject.number(name: String) = (this[name] as? JsonPrimitive)?.longOrNull ?: 0L
            val rows = (answer["files"] as? JsonArray) ?: throw IOException("unreadable listing")
            return ServerFolder(
                entries = rows.mapNotNull { it as? JsonObject }.mapNotNull { row ->
                    val name = row.text("basename")?.takeIf { it.isNotEmpty() && it != "." && it != ".." && !it.contains('/') } ?: return@mapNotNull null
                    val dir = row.text("type") == "dir"
                    ServerEntry(folder.child(name), dir, if (dir) 0 else row.number("size"), row.number("last_modified"), row.text("mime_type")?.takeIf { it.isNotEmpty() })
                },
                readOnly = (answer["read_only"] as? JsonPrimitive)?.booleanOrNull ?: false,
                encrypted = !answer.text("e2e_root").isNullOrEmpty() || !answer.text("e2e_vault_root").isNullOrEmpty(),
            )
        }
    }
}

/** Sends the saves; tried again, later each time, until each is on the server. */
class ServerEditWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (FolderSync.get(applicationContext).files.send()) Result.success() else Result.retry()
}
