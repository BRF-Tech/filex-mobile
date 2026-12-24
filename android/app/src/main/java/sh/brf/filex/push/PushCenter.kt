package sh.brf.filex.push

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import com.getcapacitor.JSObject
import io.github.mgarmash.filex.model.AccountId
import java.io.IOException
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.json.JSONObject
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import sh.brf.filex.FilexNativePlugin
import sh.brf.filex.MainActivity
import sh.brf.filex.R
import sh.brf.filex.Words
import sh.brf.filex.sync.FolderSync
import sh.brf.filex.sync.FolderSyncException
import sh.brf.filex.sync.PrefsStore
import sh.brf.filex.transfer.ServerCalls
import sh.brf.filex.transfer.ServerException

/**
 * The server's notifications while the app is closed, through UnifiedPush: an
 * app the person chose (ntfy, Sunup, ...) keeps one connection for the whole
 * phone, and the server sends there. No Google service and nothing of the
 * app's makers in between. What travels is encrypted for this phone (Web
 * Push, RFC 8291): the distributor sees that a message came, not what it says.
 *
 * One registration per account, under the account's id here. The address the
 * distributor gives is told to the server with the account's own key, which a
 * locked account has only while its lock is open: an address that comes
 * meanwhile waits for that.
 */
class PushCenter private constructor(private val context: Context) {
    private val sync get() = FolderSync.get(context)
    private val prefs = PrefsStore(context, "filex.push")
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val calls get() = ServerCalls(sync.http, sync.userAgent)
    private val work = Executors.newSingleThreadExecutor()
    private val lock = Object()

    init {
        channel()
    }

    fun channel() {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, Words.text(context, R.string.push_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    fun on(account: String): Boolean = prefs.get("on|$account") == "1"

    fun distributors(): List<String> = UnifiedPush.getDistributors(context)

    fun state(account: String): JSObject {
        val on = on(account)
        val reason = when {
            on && !allowed() -> "permission"
            on -> prefs.get("why|$account")
            else -> prefs.get("why|$account") ?: if (distributors().isEmpty()) "no-distributor" else null
        }
        return JSObject()
            .put("supported", true)
            .put("enabled", on)
            .put("reason", reason ?: JSONObject.NULL)
            .put("distributor", (if (on) UnifiedPush.getSavedDistributor(context) else null)?.let(::appName) ?: JSONObject.NULL)
    }

    fun allowed(): Boolean =
        (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            manager.areNotificationsEnabled()

    /** Remembers why it is not on; the switch stays off. [since]: [FolderSync.signOuts] when the person asked. */
    fun refused(account: String, reason: String, since: Int = sync.signOuts(account)) =
        sync.ifSignedIn(account, since) { prefs.put(mapOf("on|$account" to null, "why|$account" to reason)) }

    /** Whether the server sends to UnifiedPush at all, and the key it signs with. Throws when it cannot be asked. */
    @Throws(FolderSyncException::class)
    fun offer(server: String, token: String): String? {
        try {
            val kinds = calls.json("GET", server, "api/files/capabilities", token)["push_kinds"] as? JsonArray
            if (kinds.orEmpty().none { (it as? JsonPrimitive)?.contentOrNull == KIND }) return null
            val push = calls.json("GET", server, "api/notifications/push", token)
            if ((push["available"] as? JsonPrimitive)?.booleanOrNull != true) return null
            return (push["public_key"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        } catch (error: ServerException) {
            if (error.status == 401) throw FolderSyncException("refused", error.message.orEmpty())
            if (error.status >= 500) throw FolderSyncException("unreachable", error.message.orEmpty())
            return null
        } catch (error: IOException) {
            throw FolderSyncException("unreachable", error.message ?: "server unreachable")
        }
    }

    /**
     * Asks the chosen distributor (already saved) for an address and waits a
     * little for the server to have it; what comes later is taken as well.
     * Throws when the person signed out [since].
     */
    fun register(account: String, server: String, token: String, publicKey: String, since: Int = sync.signOuts(account)) {
        val id = runBlocking { sync.ensureAccount(account, server, token, since = since) }
        try {
            sync.ifSignedIn(account, since) {
                prefs.put(mapOf("on|$account" to "1", "why|$account" to null, "vapid|$account" to publicKey.ifEmpty { null }))
                UnifiedPush.register(context, id.value, context.getString(R.string.app_name), publicKey.ifEmpty { null })
            }
        } catch (error: UnifiedPush.VapidNotValidException) {
            refused(account, "failed", since)
            return
        }
        val end = System.currentTimeMillis() + WAIT_MS
        synchronized(lock) {
            while (on(account) && prefs.get("sub|$account") == null && prefs.get("why|$account") == null) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
        }
        sync.ifSignedIn(account, since) {
            if (prefs.get("sub|$account") == null && prefs.get("why|$account") == null) prefs.put(mapOf("why|$account" to "failed"))
        }
    }

    /** The person turns it off in the settings. */
    fun turnOff(account: String, server: String?, token: String?) =
        letGo(account, sync.ifSignedIn(account, sync.signOuts(account)) { clear(account) }, server, token)

    /** Off here first: an answer that is still on its way finds it off, and gives its subscription back. Answers the one there was. */
    private fun clear(account: String): String? {
        val subscription = prefs.get("sub|$account")
        prefs.put(prefs.keys().filter { it.endsWith("|$account") }.associateWith { null })
        return subscription
    }

    private fun letGo(account: String, subscription: String?, server: String?, token: String?) {
        wake()
        sync.accountId(account)?.let { UnifiedPush.unregister(context, it.value) }
        if (subscription != null && server != null && token != null) giveBack(subscription, server, token)
    }

    /** Sign-out, before the account's key goes: the server forgets this phone, the distributor the app. */
    fun forget(account: String, token: String?) {
        if (prefs.keys().none { it.endsWith("|$account") }) return
        val id = sync.accountId(account)
        // Not under the account's lock: while it is signed out nothing else writes for it.
        letGo(account, clear(account), id?.let { sync.server(it) }, token)
        if (id != null) {
            for (shown in manager.activeNotifications) {
                if (shown.tag?.startsWith("push-${id.value}-") == true) manager.cancel(shown.tag, shown.id)
            }
        }
    }

    /** The account's key is at hand: what waited for it goes, and the distributor is asked again (it may have been replaced). */
    fun opened(account: String, server: String, token: String) {
        if (!on(account)) return
        val since = sync.signOuts(account)
        work.execute {
            runCatching {
                subscribe(account, server, token, since)
                sync.ifSignedIn(account, since) {
                    val id = sync.accountId(account)
                    if (id != null && on(account)) UnifiedPush.register(context, id.value, context.getString(R.string.app_name), prefs.get("vapid|$account"))
                }
            }.onFailure { Log.i(TAG, "not renewed: ${it.javaClass.simpleName}") }
        }
    }

    // --- the distributor's side (PushReceiver) -------------------------------

    fun newEndpoint(endpoint: PushEndpoint, instance: String) {
        val account = accountOf(instance) ?: return
        val keys = endpoint.pubKeySet
        if (!on(account) || keys == null) return
        val since = sync.signOuts(account)
        later(account, since, { prefs.put(mapOf("url|$account" to endpoint.url, "p256dh|$account" to keys.pubKey, "auth|$account" to keys.auth)) }) {
            val server = sync.accountId(account)?.let { sync.server(it) } ?: return@later
            // Behind the lock there is no key to tell the server with: it waits for opened().
            val token = FilexNativePlugin.tokenAtHand(context, account) ?: return@later
            subscribe(account, server, token, since)
        }
    }

    /** The distributor gave no address, or took it back: said in the settings; the server is told when it can be. */
    fun lost(instance: String) {
        val account = accountOf(instance) ?: return
        if (!on(account)) return
        val since = sync.signOuts(account)
        later(account, since, { prefs.put(mapOf("why|$account" to "failed", "url|$account" to null)) }) {
            wake()
            val server = sync.accountId(account)?.let { sync.server(it) } ?: return@later
            val token = FilexNativePlugin.tokenAtHand(context, account) ?: return@later
            val subscription = prefs.get("sub|$account") ?: return@later
            sync.ifSignedIn(account, since) { prefs.put(mapOf("sub|$account" to null, "sent|$account" to null)) }
            giveBack(subscription, server, token)
        }
    }

    /**
     * What the distributor said is [noted] and then told on, off the main
     * thread: a sign-out can hold the account for as long as the server takes.
     * Nothing of it when the person signed out [since], or turned it off.
     */
    private fun later(account: String, since: Int, noted: () -> Unit, told: () -> Unit) = work.execute {
        runCatching {
            if (sync.ifSignedIn(account, since) { on(account).also { if (it) noted() } }) told()
        }.onFailure { Log.i(TAG, "not told on: ${it.javaClass.simpleName}") }
    }

    /**
     * An account behind the app's lock shows that something came and nothing
     * of what: the notification would lie there after the account is locked
     * again. On the phone's lock screen no account says more.
     */
    fun show(instance: String, news: PushedNews) {
        val account = accountOf(instance) ?: return
        if (!on(account) || !allowed()) return
        val secret = FilexNativePlugin.sealedWithLock(context, account)
        val tag = "push-$instance-" + news.tag.ifEmpty { news.id.toString() }
        fun generic() = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(Words.text(context, R.string.push_hidden))
        val open = Intent(context, MainActivity::class.java)
            // Its own address keeps one notification's intent apart from another's.
            .setData(Uri.fromParts("filex-notification", tag, null))
            .putExtra(EXTRA_ACCOUNT, account)
            .putExtra(EXTRA_ID, news.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        // Its own builder each time: build() hands back the builder's one
        // notification, which must not become its own public version.
        val builder = if (secret) {
            generic()
        } else {
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(news.title.ifEmpty { context.getString(R.string.app_name) })
                .setContentText(news.body)
                .setStyle(Notification.BigTextStyle().bigText(news.body))
                .setSubText(account.substringAfterLast('|'))
        }
        manager.notify(
            tag, NOTIFICATION,
            builder
                .setCategory(Notification.CATEGORY_SOCIAL)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(generic().build())
                .setOnlyAlertOnce(!news.again)
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(context, 2, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .build(),
        )
    }

    // --- the server's side ---------------------------------------------------

    /** Tells the server the address it does not have yet; a refusal is said in the settings. */
    private fun subscribe(account: String, server: String, token: String, since: Int) {
        val url = prefs.get("url|$account") ?: return
        val p256dh = prefs.get("p256dh|$account") ?: return
        val auth = prefs.get("auth|$account") ?: return
        // The very same registration is there already.
        val whole = "$url $p256dh $auth"
        if (prefs.get("sent|$account") == whole && prefs.get("sub|$account") != null) return
        val before = prefs.get("sub|$account")
        val body = buildJsonObject {
            put("kind", KIND)
            put("endpoint", url)
            putJsonObject("keys") {
                put("p256dh", p256dh)
                put("auth", auth)
            }
            put("label", "filex Android - ${Build.MODEL}")
        }
        try {
            val answer = calls.json("POST", server, SUBSCRIPTIONS, token, body)
            val id = (answer["id"] as? JsonPrimitive)?.longOrNull ?: throw IOException("no id")
            // Signed out, or turned off, while the server was asked: it is not wanted any more.
            val wanted = runCatching {
                sync.ifSignedIn(account, since) {
                    on(account).also { if (it) prefs.put(mapOf("sub|$account" to id.toString(), "sent|$account" to whole, "why|$account" to null)) }
                }
            }.getOrDefault(false)
            if (!wanted) giveBack(id.toString(), server, token)
            else if (before != null && before != id.toString()) giveBack(before, server, token)
        } catch (error: ServerException) {
            runCatching { sync.ifSignedIn(account, since) { if (on(account)) prefs.put(mapOf("why|$account" to "failed")) } }
            Log.i(TAG, "the server refused the address: HTTP ${error.status}")
        } catch (error: IOException) {
            // Told again when the account is opened next.
            Log.i(TAG, "the server was not told: ${error.javaClass.simpleName}")
        } finally {
            wake()
        }
    }

    /** The server ends a subscription with the key that made it, too: one it does not know is gone. */
    private fun giveBack(subscription: String, server: String, token: String) {
        try {
            calls.json("DELETE", server, "$SUBSCRIPTIONS/$subscription", token)
        } catch (error: ServerException) {
            if (error.status != 401 && error.status != 404) Log.w(TAG, "a subscription could not be ended: HTTP ${error.status}")
        } catch (error: IOException) {
            Log.w(TAG, "a subscription could not be ended: ${error.javaClass.simpleName}")
        }
    }

    private fun wake() = synchronized(lock) { lock.notifyAll() }

    private fun accountOf(instance: String): String? =
        runCatching { AccountId(instance) }.getOrNull()?.let { sync.accountKey(it) }

    private fun appName(name: String): String = runCatching {
        val manager = context.packageManager
        manager.getApplicationLabel(manager.getApplicationInfo(name, 0)).toString()
    }.getOrDefault(name)

    companion object {
        const val CHANNEL = "server-notifications"
        const val EXTRA_ACCOUNT = "sh.brf.filex.notification.account"
        const val EXTRA_ID = "sh.brf.filex.notification.id"
        const val NOTIFICATION = 41
        private const val KIND = "unifiedpush"
        private const val SUBSCRIPTIONS = "api/notifications/push/subscriptions"
        private const val TAG = "filex-push"
        private const val WAIT_MS = 20_000L

        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: PushCenter? = null

        @JvmStatic
        fun get(context: Context): PushCenter = instance ?: synchronized(this) {
            instance ?: PushCenter(context.applicationContext).also { instance = it }
        }
    }
}
