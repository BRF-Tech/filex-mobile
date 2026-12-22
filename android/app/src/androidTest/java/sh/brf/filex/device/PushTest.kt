package sh.brf.filex.device

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.crypto.tink.apps.fixed_webpush.WebPushHybridEncrypt
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.unifiedpush.android.connector.UnifiedPush
import sh.brf.filex.push.PushCenter

/**
 * Push through UnifiedPush, end to end on the phone: a distributor
 * (TestDistributor), the subscription as the server gets it, a message
 * encrypted for it, the notification it becomes. The filex server is a
 * stand-in here: the published one does not offer `unifiedpush` yet.
 */
@RunWith(AndroidJUnit4::class)
class PushTest {
    private val server = MockWebServer()
    private val seen = CopyOnWriteArrayList<Pair<String, String>>()
    private var kinds = """["webpush","unifiedpush"]"""
    private val center get() = PushCenter.get(DeviceEnv.context)
    private val base get() = server.url("/").toString().trimEnd('/')
    private val account get() = "$base|push@example.org"

    @Before
    fun setUp() {
        grantNotifications()
        shell("am broadcast --include-stopped-packages -n sh.brf.filex.test/sh.brf.filex.device.TestDistributor -a wake")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val line = "${request.method} ${request.path}"
                seen.add(line to request.body.readUtf8())
                if (request.getHeader("Authorization") != "Bearer fx_open") return MockResponse().setResponseCode(401)
                val body = when (line) {
                    "GET /api/auth/me" -> """{"user":{"id":7,"email":"push@example.org","username":"push"}}"""
                    "GET /api/files/capabilities" -> """{"push_kinds":$kinds}"""
                    "GET /api/notifications/push" -> """{"available":true,"public_key":"$VAPID","devices":0}"""
                    "POST /api/notifications/push/subscriptions" -> return MockResponse().setResponseCode(201).setBody("""{"id":31}""")
                    "DELETE /api/notifications/push/subscriptions/31" -> return MockResponse().setResponseCode(204)
                    else -> return MockResponse().setResponseCode(404).setBody("{}")
                }
                return MockResponse().setBody(body)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { DeviceEnv.sync.forget(account, "fx_open") }
        tokens().edit().clear().commit()
        server.shutdown()
        UnifiedPush.removeDistributor(DeviceEnv.context)
    }

    private fun tokens() = DeviceEnv.context.getSharedPreferences("filex.tokens", Context.MODE_PRIVATE)

    private fun turnOn(): JsonObject {
        assertEquals(listOf("sh.brf.filex.test"), center.distributors())
        assertEquals(VAPID, center.offer(base, "fx_open"))
        UnifiedPush.saveDistributor(DeviceEnv.context, "sh.brf.filex.test")
        center.register(account, base, "fx_open", VAPID)
        // The address came while no page held the key: told to the server when the account is opened.
        center.opened(account, base, "fx_open")
        val sent = eventually("the subscription on the server", 40) {
            seen.firstOrNull { it.first == "POST /api/notifications/push/subscriptions" }
        }
        return Json.parseToJsonElement(sent.second).jsonObject
    }

    /** What the filex server does with a subscription: the message encrypted for the phone, sent to the address. */
    private fun push(subscription: JsonObject, news: String) {
        val keys = subscription.getValue("keys").jsonObject
        val b64 = Base64.getUrlDecoder()
        val sealed = WebPushHybridEncrypt.Builder()
            .withAuthSecret(b64.decode(keys.getValue("auth").jsonPrimitive.content))
            .withRecipientPublicKey(b64.decode(keys.getValue("p256dh").jsonPrimitive.content))
            .build()
            .encrypt(news.toByteArray(Charsets.UTF_8), null)
        deliver(subscription, sealed)
    }

    private fun deliver(subscription: JsonObject, bytes: ByteArray) {
        val token = subscription.getValue("endpoint").jsonPrimitive.content.removePrefix(TestDistributor.ENDPOINT)
        DeviceEnv.context.sendBroadcast(
            Intent("org.unifiedpush.android.connector.MESSAGE").setPackage(DeviceEnv.context.packageName)
                .putExtra("token", token).putExtra("bytesMessage", bytes).putExtra("id", "m"),
        )
    }

    private fun shown(): List<StatusBarNotification> = notifications().activeNotifications.filter { it.id == PushCenter.NOTIFICATION }

    private fun StatusBarNotification.words(): String =
        listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUB_TEXT)
            .joinToString(" ") { notification.extras.getCharSequence(it)?.toString().orEmpty() }

    @Test
    fun aMessageForThisPhoneBecomesANotificationAndSignOutEndsIt() {
        val subscription = turnOn()
        assertEquals("unifiedpush", subscription.getValue("kind").jsonPrimitive.content)
        assertTrue(subscription.getValue("endpoint").jsonPrimitive.content.startsWith(TestDistributor.ENDPOINT))
        eventually("told as on") {
            val now = center.state(account)
            if (now.getBoolean("enabled") && now.isNull("reason")) true else null
        }

        push(subscription, """{"v":1,"id":7,"title":"Ada shared a file","body":"Budget.xlsx","tag":"share-7"}""")
        val one = eventually("the notification", 60) { shown().firstOrNull() }
        assertTrue(one.words(), one.words().contains("Ada shared a file") && one.words().contains("Budget.xlsx"))
        val lockScreen = requireNotNull(one.notification.publicVersion)
        assertFalse(lockScreen.extras.toString(), "${lockScreen.extras.getCharSequence(Notification.EXTRA_TEXT)}".contains("Budget"))

        // Not encrypted for this phone: not from the server, nothing shows.
        deliver(subscription, """{"v":1,"id":8,"title":"forged","body":"forged","tag":"forged"}""".toByteArray())
        Thread.sleep(4_000)
        assertEquals(1, shown().size)

        DeviceEnv.sync.forget(account, "fx_open")
        assertTrue("the server was told", seen.any { it.first == "DELETE /api/notifications/push/subscriptions/31" })
        assertFalse(center.state(account).getBoolean("enabled"))
        eventually("its notifications are gone") { if (shown().isEmpty()) true else null }
    }

    @Test
    fun aLockedAccountsNotificationSaysNothingOfWhat() {
        val subscription = turnOn()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(account.toByteArray())
        tokens().edit().putString("t." + Base64.getUrlEncoder().withoutPadding().encodeToString(digest), "bio:AA:AA").commit()
        push(subscription, """{"v":1,"id":9,"title":"Ada shared a file","body":"Budget.xlsx","tag":"share-9"}""")
        val one = eventually("the notification", 60) { shown().firstOrNull() }
        for (word in listOf("Ada", "Budget", "example.org")) assertFalse(one.words(), one.words().contains(word))
    }

    @Test
    fun aServerWithoutItIsNotAsked() {
        kinds = """["webpush"]"""
        assertNull(center.offer(base, "fx_open"))
        center.refused(account, "server")
        val state = center.state(account)
        assertFalse(state.getBoolean("enabled"))
        assertEquals("server", state.getString("reason"))
        assertTrue(seen.none { it.first.startsWith("POST") })
    }

    private companion object {
        /** Any well-formed P-256 public key: 65 bytes, 0x04 first. */
        val VAPID: String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(65) { if (it == 0) 4 else it.toByte() })
    }
}
