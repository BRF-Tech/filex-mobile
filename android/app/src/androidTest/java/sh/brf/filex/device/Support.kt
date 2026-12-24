package sh.brf.filex.device

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.service.notification.StatusBarNotification
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.mgarmash.filex.model.RemotePath
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import sh.brf.filex.FilexNativePlugin
import sh.brf.filex.sync.FolderSchedule

/** A server folder name no other test (or earlier run) uses. */
fun unique(prefix: String): String = "$prefix-${System.currentTimeMillis()}-${SystemClock.uptimeMillis() % 1000}"

/** What a person grants at the first "Keep on phone" (Android 13 and later ask). */
fun grantNotifications() {
    if (Build.VERSION.SDK_INT >= 33) {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(DeviceEnv.context.packageName, Manifest.permission.POST_NOTIFICATIONS)
    }
}

fun notifications(): NotificationManager = DeviceEnv.context.getSystemService(NotificationManager::class.java)

/** The app's notifications showing now for one kept folder (SyncNotifier tags them `folder-<pin>`). */
fun shownFor(kept: Kept): List<StatusBarNotification> =
    notifications().activeNotifications.filter { it.tag == "folder-${kept.pinId}" }

/**
 * Marks an account as behind the app's lock, as the plugin stores a token
 * sealed with the fingerprint key (`bio:` in filex.tokens). FolderSync only
 * reads that mark; sealing for real needs the person (scripts/device-test.mjs
 * does it on the screen with the emulator's PIN).
 */
fun markLocked(person: Person) {
    val digest = MessageDigest.getInstance("SHA-256").digest(person.account.toByteArray(Charsets.UTF_8))
    val key = "t." + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    check(
        DeviceEnv.context.getSharedPreferences("filex.tokens", Context.MODE_PRIVATE).edit()
            .putString(key, "bio:AAAAAAAAAAAAAAAA:AAAAAAAAAAAAAAAAAAAAAA==")
            .putString("$key.url", DeviceEnv.server)
            .commit(),
    )
    check(FilexNativePlugin.sealedWithLock(DeviceEnv.context, person.account)) { "the lock mark did not take" }
}

/** No run of the folder is waiting or going (an edit made during a run would wait for the next one). */
fun Kept.awaitIdle(seconds: Int = 120) {
    eventually("no sync of $folder going", seconds) {
        val infos = WorkManager.getInstance(DeviceEnv.context).getWorkInfosForUniqueWork(FolderSchedule.name(accountId, pinId)).get()
        val busy = infos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
        if (busy) null else true
    }
}

/** Lets the person's folders go and revokes their keys, so the next test starts clean. */
fun Person.forgetHere() {
    runCatching { DeviceEnv.sync.forget(account, token) }
}

/** A shell command as `adb shell` runs it, its output read to the end (that is what waits for it). */
fun shell(command: String): String =
    InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).let { fd ->
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes().toString(Charsets.UTF_8) }
    }

/** The account saved on this phone without the lock, as the plugin's saveToken stores its key, and opened once. */
fun Person.signedInHere() = signedInHere(account, token)

fun signedInHere(account: String, token: String, server: String = DeviceEnv.server) {
    val alias = "filex.token.v1"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val key = (store.getEntry(alias, null) as KeyStore.SecretKeyEntry?)?.secretKey
        ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey()
    val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, key)
        updateAAD("$account\n$server".toByteArray(Charsets.UTF_8))
    }
    val sealed = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
    val b64 = Base64.getEncoder()
    val name = "t." + Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(account.toByteArray(Charsets.UTF_8)))
    check(
        DeviceEnv.context.getSharedPreferences("filex.tokens", Context.MODE_PRIVATE).edit()
            .putString(name, "v2:${b64.encodeToString(cipher.iv)}:${b64.encodeToString(sealed)}")
            .putString("$name.url", server)
            .commit(),
    )
    check(FilexNativePlugin.tokenAtHand(DeviceEnv.context, account) == token) { "the stored key does not open" }
    DeviceEnv.sync.know(account, server)
}

/** A folder of the person's on the server, with [files] in it. */
fun Person.folder(name: String, files: Map<String, ByteArray>): RemotePath {
    val folder = RemotePath(storage, name)
    runBlocking { api.mkdir(folder) }
    for ((file, bytes) in files) upload(folder, file, bytes)
    return folder
}

/** The test server behind another address, with [answer] deciding what comes back. */
fun between(answer: (RecordedRequest, () -> MockResponse) -> MockResponse) = MockWebServer().apply {
    val behind = OkHttpClient()
    dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse = answer(request) {
            val body = request.body.readByteArray().takeIf { request.method in setOf("POST", "PUT") }?.toRequestBody(request.getHeader("Content-Type")?.toMediaTypeOrNull())
            val ask = Request.Builder().url(DeviceEnv.server + request.path).method(request.method!!, body)
            for (name in listOf("Authorization", "User-Agent", "Content-Range")) request.getHeader(name)?.let { ask.header(name, it) }
            behind.newCall(ask.build()).execute().use { reply ->
                MockResponse().setResponseCode(reply.code).setHeader("Content-Type", reply.header("Content-Type") ?: "application/json")
                    .setBody(Buffer().write(reply.body.bytes()))
            }
        }
    }
    start()
}
