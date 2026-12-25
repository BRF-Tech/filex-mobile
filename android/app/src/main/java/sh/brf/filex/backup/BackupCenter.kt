package sh.brf.filex.backup

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.getcapacitor.JSObject
import io.github.mgarmash.filex.api.FilexApiException
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import java.io.IOException
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import sh.brf.filex.BuildConfig
import sh.brf.filex.LocalNetwork
import sh.brf.filex.sync.FolderCredentials
import sh.brf.filex.sync.FolderSync
import sh.brf.filex.sync.FolderSyncException
import sh.brf.filex.sync.PrefsStore
import sh.brf.filex.sync.Revocation
import sh.brf.filex.transfer.BackgroundNotifier
import sh.brf.filex.transfer.BackgroundStore
import sh.brf.filex.transfer.ServerCalls
import sh.brf.filex.transfer.ServerException

data class BackupSettings(
    val enabled: Boolean = false,
    val folder: String = "",
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    val includeVideos: Boolean = false,
)

/**
 * The camera-roll backup of each account: its settings, its state for the
 * page, and its folder's key. The key is the folder sync's pattern
 * (sync/SyncKeys): one the server confines to the backup's folder, here
 * without the right to delete, sealed with the Keystore key that asks for no
 * fingerprint, so an account behind the app's lock is backed up too.
 */
class BackupCenter private constructor(private val context: Context) {
    val roll = CameraRoll(context)
    val notifier = BackgroundNotifier(context).also { it.channels() }
    private val sync get() = FolderSync.get(context)
    private val store get() = BackgroundStore.get(context)
    private val prefs = PrefsStore(context, "filex.backup")
    private val running = HashSet<String>()
    private val ending = HashSet<String>()
    private var lastTold = 0L

    /** The page's listener (the plugin), while there is a page. */
    @Volatile
    var listener: ((JSObject) -> Unit)? = null

    fun settings(account: String): BackupSettings = BackupSettings(
        // A build without the backup (app/build.gradle, cameraBackup) leaves an earlier one's alone.
        enabled = BuildConfig.CAMERA_BACKUP && prefs.get("on|$account") == "1",
        folder = prefs.get("folder|$account").orEmpty(),
        wifiOnly = prefs.get("wifi|$account") != "0",
        chargingOnly = prefs.get("charging|$account") == "1",
        includeVideos = prefs.get("videos|$account") == "1",
    )

    /** "Only on Wi-Fi" for everything in the background changed (transfer/BackgroundOptions). */
    fun networkChanged() {
        for (account in accounts()) {
            BackupSchedule.arm(context, account, settings(account))
            tell(account, always = true)
        }
    }

    /** The local network is allowed again (LocalNetwork): what stopped for it starts, and no longer says so. */
    fun goOn() {
        for (account in accounts()) if (prefs.get("error|$account") == LocalNetwork.REASON) prefs.put(mapOf("error|$account" to null))
        networkChanged()
    }

    fun accounts(): List<String> = prefs.keys().filter { it.startsWith("on|") }.map { it.removePrefix("on|") }.filter { settings(it).enabled }

    /** The state the page shows; the folder is a suggestion until the backup is first turned on. */
    fun state(account: String, server: String? = null, token: String? = null): JSObject {
        val settings = settings(account)
        val folder = if (BuildConfig.CAMERA_BACKUP) settings.folder.ifEmpty { suggest(account, server, token) } else ""
        val access = roll.access()
        val shots = if (settings.enabled) pending(account, settings) else emptyList()
        val waiting = access == CameraRoll.Access.NONE || (shots.isNotEmpty() && !BackupSchedule.conditionsMet(context, settings))
        val state = when {
            !settings.enabled -> "off"
            synchronized(running) { account in running } -> "running"
            prefs.get("error|$account") != null -> "error"
            waiting -> "waiting"
            else -> "idle"
        }
        return JSObject()
            .put("accountId", account)
            .put("enabled", settings.enabled)
            .put("folder", folder)
            .put("wifiOnly", settings.wifiOnly)
            .put("chargingOnly", settings.chargingOnly)
            .put("includeVideos", settings.includeVideos)
            .put("supported", BuildConfig.CAMERA_BACKUP)
            .put("lastRun", prefs.get("ran|$account")?.toLongOrNull() ?: JSONObject.NULL)
            .put("pending", shots.size)
            .put("uploaded", if (settings.folder.isEmpty()) 0 else store.sent(account, settings.folder).size)
            .put("failed", if (settings.folder.isEmpty()) 0 else store.givenUp(account, settings.folder).size)
            .put("access", access.name.lowercase())
            .put("state", state)
            .put("keyLeft", keyLeft(account))
            .put("localNetwork", state == "error" && prefs.get("error|$account") == LocalNetwork.REASON)
    }

    /** What the camera roll holds and the server does not yet, without what was given up on. */
    fun pending(account: String, settings: BackupSettings): List<Shot> {
        val sent = store.sent(account, settings.folder)
        val givenUp = store.givenUp(account, settings.folder)
        return roll.shots(settings.includeVideos).filter { sent[it.media] != it.stamp && givenUp[it.media] != it.stamp }
    }

    private fun suggest(account: String, server: String?, token: String?): String {
        prefs.get("suggested|$account")?.let { return it }
        if (server == null || token == null) return ""
        val since = sync.signOuts(account)
        val storage = try {
            runBlocking { client(server, token).storages() }.firstOrNull()
        } catch (offline: IOException) {
            null
        } ?: return ""
        val folder = RemotePath(storage, "Camera").child(device()).toString()
        return try {
            sync.ifSignedIn(account, since) { prefs.put(mapOf("suggested|$account" to folder)) }
            folder
        } catch (gone: FolderSyncException) {
            ""
        }
    }

    /** Turns it on (a folder, a key of its own, the work), changes it, or turns it off (the key goes). */
    fun set(account: String, server: String, token: String, wanted: BackupSettings) = runBlocking {
        val since = sync.signOuts(account)
        val before = settings(account)
        if (!wanted.enabled) {
            sync.ifSignedIn(account, since) { save(account, wanted.copy(folder = wanted.folder.ifEmpty { before.folder })) }
            BackupSchedule.cancel(context, account)
            sync.accountId(account)?.let { dropKey(it, account, since, server, token) }
            prefs.put(mapOf("error|$account" to null))
            notifier.outcomeGone(tag(account))
            return@runBlocking
        }
        val folder = runCatching { RemotePath.parse(wanted.folder) }.getOrNull()
            ?: throw FolderSyncException("failed", "not a folder path")
        val id = sync.ensureAccount(account, server, token, since = since)
        var minted: FolderCredentials.Minted? = null
        val key = sync.keys.read(id.value, KEY_SLOT, server)
        // The same folder saved again: a key the server ended gets a new one.
        if (!before.enabled || before.folder != folder.toString() || key == null || sync.credentials.isRefused(server, key.token)) {
            prepare(server, token, folder)
            dropKey(id, account, since, server, token)
            val label = FolderCredentials.label(Build.MODEL.orEmpty().ifEmpty { "Android" }, folder, "camera backup")
            minted = sync.credentials.mint(server, token, folder, label, FolderCredentials.uploadScopes(folder))
        }
        sync.whileSignedIn(account, since, server, token, minted) {
            minted?.let { sync.keys.put(id.value, KEY_SLOT, server, it.token, it.id) }
            save(account, wanted.copy(folder = folder.toString()))
            prefs.put(mapOf("error|$account" to null))
            notifier.outcomeGone(tag(account))
            BackupSchedule.arm(context, account, settings(account))
        }
    }

    /** The folder is there, writable and not encrypted (only the page holds an encrypted folder's key). */
    private suspend fun prepare(server: String, token: String, folder: RemotePath) {
        val calls = ServerCalls(sync.http, sync.userAgent)
        try {
            calls.ensureFolder(client(server, token), server, token, folder)
            val view = calls.folder(server, token, folder)
            if (view.encrypted) throw FolderSyncException("encrypted", "the folder is encrypted")
            if (view.readOnly) throw FolderSyncException("forbidden", "the folder is read-only")
        } catch (error: ServerException) {
            throw refused(error.status, error)
        } catch (error: FilexApiException) {
            throw refused(error.status, error)
        } catch (error: IOException) {
            throw FolderSyncException("unreachable", error.message ?: "server unreachable")
        }
    }

    private fun refused(status: Int, error: Exception) = FolderSyncException(
        when (status) {
            401 -> "refused"
            403 -> "forbidden"
            else -> "failed"
        },
        error.message ?: "HTTP $status",
    )

    fun now(account: String): Boolean {
        val settings = settings(account)
        if (!settings.enabled || roll.access() == CameraRoll.Access.NONE) return false
        store.forgetFailures(account)
        BackupSchedule.now(context, account)
        return true
    }

    /** Sign-out: no more work, nothing remembered. The key goes with the account's others (FolderSync.forget). */
    fun forget(account: String) {
        BackupSchedule.cancel(context, account)
        store.forgetBackup(account)
        prefs.put(prefs.keys().filter { it.endsWith("|$account") }.associateWith { null })
        notifier.progressDone(tag(account))
        notifier.outcomeGone(tag(account))
    }

    // --- the worker's side --------------------------------------------------

    fun started(account: String) {
        synchronized(running) { running.add(account) }
        tell(account, always = true)
    }

    /** [error] null: the pass went well. */
    fun finished(account: String, error: String?, completed: Boolean) {
        synchronized(running) { running.remove(account) }
        // Signed out meanwhile: nothing to remember.
        if (settings(account).enabled) {
            prefs.put(
                buildMap {
                    put("error|$account", error)
                    if (completed) put("ran|$account", System.currentTimeMillis().toString())
                },
            )
        }
        tell(account, always = true)
    }

    fun tell(account: String, always: Boolean = false) {
        val to = listener ?: return
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            if (!always && now - lastTold < 1000) return
            lastTold = now
        }
        to(state(account))
    }

    fun tag(account: String): String = "backup-" + (sync.accountId(account)?.value ?: "x")

    private fun save(account: String, settings: BackupSettings) = prefs.put(
        mapOf(
            "on|$account" to if (settings.enabled) "1" else "0",
            "folder|$account" to settings.folder,
            "wifi|$account" to if (settings.wifiOnly) "1" else "0",
            "charging|$account" to if (settings.chargingOnly) "1" else "0",
            "videos|$account" to if (settings.includeVideos) "1" else "0",
        ),
    )

    /**
     * Ends the backup's key on the server. One the server has not ended (it was
     * away) goes to a slot of the keys no folder has: [endLeft] tries it again,
     * and the settings say so until then.
     */
    private fun dropKey(id: AccountId, account: String, since: Int, server: String, token: String) {
        val key = sync.keys.read(id.value, KEY_SLOT, server)
        val ended = key == null || sync.credentials.revoke(server, key.token, key.serverId, token) == Revocation.REVOKED
        sync.ifSignedIn(account, since) {
            if (ended || key == null) {
                sync.keys.remove(id.value, KEY_SLOT)
            } else {
                val taken = sync.keys.pins(id.value).toSet()
                sync.keys.put(id.value, FolderSync.NEW_KEYS.first { it !in taken }, server, key.token, key.serverId, from = KEY_SLOT)
                prefs.put(mapOf("left|$account" to "1"))
            }
        }
    }

    /** A key of the backup is still valid on the server, and no longer used here. */
    private fun keyLeft(account: String): Boolean {
        if (prefs.get("left|$account") == null) return false
        val id = sync.accountId(account) ?: return false
        return sync.keys.pins(id.value).any { it in FolderSync.NEW_KEYS }
    }

    /** The account was opened in the app, or its settings are looked at: [endLeft] on a thread of its own, one at a time; the page hears how it ended. */
    fun tryLeft(account: String, token: String) {
        if (prefs.get("left|$account") == null || !synchronized(ending) { ending.add(account) }) return
        thread(name = "filex-backup-key") {
            try {
                runCatching { endLeft(account, token) }.onFailure { Log.i("filex-backup", "a key is still left: ${it.javaClass.simpleName}") }
            } finally {
                synchronized(ending) { ending.remove(account) }
            }
            runCatching { tell(account, always = true) }
        }
    }

    /** The account's key is at hand: what [dropKey] could not end is tried again. */
    fun endLeft(account: String, token: String) {
        if (prefs.get("left|$account") == null) return
        val since = sync.signOuts(account)
        runBlocking { sync.sweepKeys(account, token) }
        if (!keyLeft(account)) sync.ifSignedIn(account, since) { prefs.put(mapOf("left|$account" to null)) }
    }

    private fun client(server: String, token: String) = FilexClient(
        FilexClient.Config(baseUrl = server, tokenProvider = { token }, userAgent = sync.userAgent, okHttp = sync.http),
    )

    companion object {
        /** The backup's place among an account's folder keys: kept folders count from 1 up. */
        const val KEY_SLOT = -1L

        /** The phone's model as one folder name ("Pixel 8"). */
        fun device(): String = Build.MODEL.orEmpty().replace(Regex("[\\\\/:*?\"<>|]"), " ").replace(Regex("\\s+"), " ").trim().ifEmpty { "Android" }

        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: BackupCenter? = null

        @JvmStatic
        fun get(context: Context): BackupCenter = instance ?: synchronized(this) {
            instance ?: BackupCenter(context.applicationContext).also { instance = it }
        }
    }
}
