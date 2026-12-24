package sh.brf.filex.device

import android.content.Context
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.api.upload.UploadSource
import io.github.mgarmash.filex.data.db.PinRow
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assume
import sh.brf.filex.sync.FolderSync

/**
 * The device tests' surroundings: a throwaway filex server the emulator
 * reaches, passed as instrumentation arguments by scripts/device-test.mjs
 * (`server`, `adminEmail`, `adminPassword`). Without them every test is
 * skipped, and the driver counts a skip as a failure.
 */
object DeviceEnv {
    private val args get() = InstrumentationRegistry.getArguments()

    val server: String get() = args.getString("server").orEmpty().trimEnd('/')
    private val adminEmail: String get() = args.getString("adminEmail").orEmpty()
    private val adminPassword: String get() = args.getString("adminPassword").orEmpty()

    val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    val sync: FolderSync get() = FolderSync.get(context)

    fun requireServer() {
        Assume.assumeTrue(
            "needs a filex server: run through scripts/device-test.mjs",
            server.isNotEmpty() && adminEmail.isNotEmpty() && adminPassword.isNotEmpty(),
        )
    }

    val api: TestServer by lazy { TestServer(server) }

    /** The administrator's browser session, once per process. */
    val adminCookie: String by lazy { api.login(adminEmail, adminPassword) }
}

/** The server's HTTP API, as the browser and the tests use it. */
class TestServer(val base: String) {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    /** Status and body; `token` is a key (Bearer), `cookie` a browser session. */
    fun call(method: String, path: String, body: String? = null, token: String? = null, cookie: String? = null): Pair<Int, String> {
        val request = Request.Builder()
            .url(base + path)
            .header("Accept", "application/json")
            .header("User-Agent", "filex-device-test")
            .apply {
                if (token != null) header("Authorization", "Bearer $token")
                if (cookie != null) header("Cookie", cookie)
            }
            .method(method, body?.toRequestBody(JSON) ?: if (method == "GET" || method == "DELETE") null else ByteArray(0).toRequestBody(null))
            .build()
        http.newCall(request).execute().use { return it.code to it.body.string() }
    }

    /** A browser session: the cookies the sign-in sets. */
    fun login(email: String, password: String): String {
        val body = buildJsonObject {
            put("email", email)
            put("password", password)
        }.toString()
        val request = Request.Builder().url("$base/api/auth/login").post(body.toRequestBody(JSON)).build()
        http.newCall(request).execute().use { response ->
            val text = response.body.string()
            check(response.code == 200) { "sign-in as $email: HTTP ${response.code} ${text.take(300)}" }
            val cookies = response.headers("Set-Cookie").map { it.substringBefore(';') }.filter { it.contains('=') }
            check(cookies.isNotEmpty()) { "sign-in as $email set no cookie" }
            return cookies.joinToString("; ")
        }
    }

    fun createUser(adminCookie: String, email: String, password: String, role: String = "user") {
        val body = buildJsonObject {
            put("email", email)
            put("display_name", email.substringBefore('@'))
            put("role", role)
            put("password", password)
        }.toString()
        val (code, text) = call("POST", "/api/admin/users", body, cookie = adminCookie)
        check(code in 200..299) { "create $email: HTTP $code ${text.take(300)}" }
    }

    /**
     * The phone's key for a person, made the way the app makes it: the
     * browser half (`desktop/complete`, with the person's session) and the
     * app half (`desktop/exchange`, with the PKCE verifier).
     */
    fun pair(cookie: String, label: String): String {
        val verifier = random(32)
        val state = random(24)
        val challenge = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8)))
        val complete = buildJsonObject {
            put("state", state)
            put("challenge", challenge)
            put("label", label)
        }.toString()
        val (c1, t1) = call("POST", "/api/auth/desktop/complete", complete, cookie = cookie)
        check(c1 == 200) { "desktop/complete: HTTP $c1 ${t1.take(300)}" }
        val code = (Json.parseToJsonElement(t1) as JsonObject)["code"]!!.jsonPrimitive.content
        val exchange = buildJsonObject {
            put("state", state)
            put("code", code)
            put("verifier", verifier)
        }.toString()
        var (c2, t2) = call("POST", "/api/auth/desktop/exchange", exchange)
        // The server takes so many a minute from one address; the tests pair more people than that.
        for (turn in 1..8) {
            if (c2 != 429) break
            Thread.sleep(10_000)
            call("POST", "/api/auth/desktop/exchange", exchange).let { (code2, text2) -> c2 = code2; t2 = text2 }
        }
        check(c2 == 200) { "desktop/exchange: HTTP $c2 ${t2.take(300)}" }
        return (Json.parseToJsonElement(t2) as JsonObject)["token"]!!.jsonPrimitive.content
    }

    fun client(token: String) = FilexClient(
        FilexClient.Config(baseUrl = base, tokenProvider = { token }, userAgent = "filex-device-test", okHttp = http),
    )

    companion object {
        private val JSON = "application/json".toMediaType()
        private val rng = SecureRandom()

        fun random(bytes: Int): String = b64(ByteArray(bytes).also { rng.nextBytes(it) })
        private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}

/** A person of their own on the server, signed in on this phone the way the app does it. */
class Person private constructor(val email: String, val token: String) {
    /** The page's name for the account (src/account.ts keyOf). */
    val account: String = "${DeviceEnv.server}|$email"
    val api: FilexClient = DeviceEnv.api.client(token)
    val storage: String by lazy { runBlocking { api.storages() }.first() }

    /** Keeps a new server folder with these files on the phone and waits for its first sync. */
    fun keep(name: String, files: Map<String, ByteArray>): Kept {
        val folder = RemotePath(storage, name)
        runBlocking {
            api.mkdir(folder)
            for ((file, bytes) in files) api.uploadMultipart(folder, file, Bytes(bytes), null) {}
        }
        val result = DeviceEnv.sync.keep(account, DeviceEnv.server, token, folder.toString(), "Device test")
        assertEquals("keeping $folder", "kept", result.getString("outcome"))
        val kept = Kept(this, folder, result.getLong("pinId"))
        kept.awaitLocal("the first sync of $folder", files)
        return kept
    }

    fun upload(folder: RemotePath, name: String, bytes: ByteArray) = runBlocking {
        api.uploadMultipart(folder, name, Bytes(bytes), null) {}
    }

    fun names(folder: RemotePath): Set<String> = runBlocking { api.list(folder).entries.map { it.path.name }.toSet() }

    fun read(path: RemotePath): ByteArray = runBlocking {
        var bytes = ByteArray(0)
        api.download(path, -1L, 0L) { bytes = it.readBytes() }
        bytes
    }

    fun delete(path: RemotePath) = runBlocking { api.delete(path) }

    companion object {
        /** A new account on the server and its phone key; `tag` names it in the server's user list. */
        fun create(tag: String, role: String = "user"): Person {
            val email = "dt-$tag-${TestServer.random(4).lowercase().filter { it.isLetterOrDigit() }}@example.org"
            val password = TestServer.random(18)
            DeviceEnv.api.createUser(DeviceEnv.adminCookie, email, password, role)
            val session = DeviceEnv.api.login(email, password)
            return Person(email, DeviceEnv.api.pair(session, "filex Android - Device test"))
        }
    }
}

/** A folder kept on the phone. */
class Kept(val person: Person, val folder: RemotePath, val pinId: Long) {
    private val sync get() = DeviceEnv.sync
    val accountId: AccountId get() = requireNotNull(sync.accountId(person.account)) { "no account for ${person.email}" }
    val name: String get() = folder.name

    fun pin(): PinRow? = runBlocking { sync.database.pinDao().get(accountId, pinId) }

    /** The phone's copy, as the engine keeps it (the provider hides it while the account is locked). */
    fun local(name: String): File = File(sync.localRoot(requireNotNull(pin()) { "folder $folder is not kept" }), name)

    fun child(name: String): RemotePath = folder.child(name)

    fun syncNow() = sync.syncNow(person.account, pinId)

    /** Waits until the phone's copy holds these files with these bytes, after a sync that ended well. */
    fun awaitLocal(what: String, files: Map<String, ByteArray>, gone: Set<String> = emptySet(), seconds: Int = 120) {
        eventually(what, seconds) {
            val pin = pin() ?: return@eventually null
            if (pin.lastSuccessAt == null) return@eventually null
            val there = files.all { (file, bytes) -> local(file).let { it.isFile && it.readBytes().contentEquals(bytes) } }
            val away = gone.none { local(it).exists() }
            if (there && away) true else null
        }
    }
}

/** A payload for the server API's upload. */
class Bytes(private val bytes: ByteArray) : UploadSource {
    override val size: Long get() = bytes.size.toLong()
    override fun openAt(offset: Long): InputStream = ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
}

/** Retries [check] until it answers non-null or [seconds] pass; the last error goes into the failure. */
fun <T : Any> eventually(what: String, seconds: Int = 90, step: Long = 500, check: () -> T?): T {
    val end = SystemClock.elapsedRealtime() + seconds * 1000L
    var last: Throwable? = null
    while (true) {
        try {
            check()?.let { return it }
        } catch (error: Exception) {
            last = error
        } catch (error: AssertionError) {
            last = error
        }
        if (SystemClock.elapsedRealtime() > end) throw AssertionError("timed out after ${seconds}s: $what", last)
        Thread.sleep(step)
    }
}

fun text(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)
