package sh.brf.filex.sync

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.ProviderException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Seals a secret to this device. [open] answers null when the sealing key is
 * gone (the app's data was cleared, or the ciphertext is not this key's).
 */
interface Sealer {
    fun seal(plain: ByteArray, aad: ByteArray): String
    fun open(sealed: String, aad: ByteArray): ByteArray?
}

/** A small persistent map; [put] writes every pair at once (a null value removes its key). */
interface KeyValueStore {
    fun get(key: String): String?
    fun put(values: Map<String, String?>)
    fun keys(): Set<String>
}

/** One kept folder's server key, and the id the server lists it under (null when the server did not say). */
data class FolderKey(val token: String, val serverId: Long?)

/**
 * The folder sync's own keys: one server key per kept folder, confined on the
 * server to that folder (a `root:` scope), sealed with a Keystore key that
 * asks for no fingerprint.
 *
 * The account's own key stays where it is, behind the account's lock when it
 * has one. These keys let the phone sync the kept folders while the account
 * is locked, and nothing more: each opens one folder, and each is listed
 * under the account's API keys on the server, where it can be revoked.
 */
class SyncKeys(private val store: KeyValueStore, private val sealer: Sealer) {

    /** [from]: the slot the same key was under until now; it is empty afterwards. */
    fun put(accountId: String, pinId: Long, server: String, token: String, serverId: Long?, from: Long? = null) {
        val values = mutableMapOf<String, String?>(
            keyName(accountId, pinId) to sealer.seal(token.toByteArray(Charsets.UTF_8), aad(accountId, pinId, server)),
            idName(accountId, pinId) to serverId?.toString(),
        )
        if (from != null) values += mapOf(keyName(accountId, from) to null, idName(accountId, from) to null)
        store.put(values)
    }

    fun read(accountId: String, pinId: Long, server: String): FolderKey? {
        val sealed = store.get(keyName(accountId, pinId)) ?: return null
        val plain = runCatching { sealer.open(sealed, aad(accountId, pinId, server)) }.getOrNull() ?: return null
        return FolderKey(String(plain, Charsets.UTF_8), store.get(idName(accountId, pinId))?.toLongOrNull())
    }

    fun remove(accountId: String, pinId: Long) {
        store.put(mapOf(keyName(accountId, pinId) to null, idName(accountId, pinId) to null))
    }

    /** The folders of an account that have a key here. */
    fun pins(accountId: String): List<Long> {
        val prefix = "k.$accountId."
        return store.keys().filter { it.startsWith(prefix) }.mapNotNull { it.removePrefix(prefix).toLongOrNull() }.sorted()
    }

    private fun keyName(accountId: String, pinId: Long) = "k.$accountId.$pinId"
    private fun idName(accountId: String, pinId: Long) = "i.$accountId.$pinId"

    /** A key is opened only for the folder and server it was sealed for. */
    private fun aad(accountId: String, pinId: Long, server: String) =
        "$accountId\n$pinId\n$server".toByteArray(Charsets.UTF_8)
}

/** SharedPreferences under the app's private storage, written with commit() (its answer is checked). */
@SuppressLint("UseKtx")
class PrefsStore(context: Context, name: String) : KeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(values: Map<String, String?>) {
        val edit = prefs.edit()
        for ((key, value) in values) {
            if (value == null) edit.remove(key) else edit.putString(key, value)
        }
        check(edit.commit()) { "could not write $values.keys" }
    }

    override fun keys(): Set<String> = prefs.all.keys
}

/**
 * AES-GCM with a non-exportable Android Keystore key (`filex.sync.v1`), in
 * StrongBox where the phone has one. Unlike the account key
 * (`filex.token.v1.biometric`) it needs no fingerprint: the worker that syncs
 * in the background has nobody to ask.
 */
class KeystoreSealer : Sealer {

    override fun seal(plain: ByteArray, aad: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(plain)
        val b64 = Base64.getEncoder()
        return "$VERSION:${b64.encodeToString(cipher.iv)}:${b64.encodeToString(ct)}"
    }

    override fun open(sealed: String, aad: ByteArray): ByteArray? {
        val parts = sealed.split(':')
        if (parts.size != 3 || parts[0] != VERSION) return null
        val key = existingKey() ?: return null
        val b64 = Base64.getDecoder()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, b64.decode(parts[1])))
        cipher.updateAAD(aad)
        return cipher.doFinal(b64.decode(parts[2]))
    }

    private fun existingKey(): SecretKey? {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        return store.getKey(ALIAS, null) as SecretKey?
    }

    @Synchronized
    private fun key(): SecretKey = existingKey() ?: generate(strongBox = Build.VERSION.SDK_INT >= 28)

    private fun generate(strongBox: Boolean): SecretKey {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(false)
            .apply { if (strongBox && Build.VERSION.SDK_INT >= 28) setIsStrongBoxBacked(true) }
            .build()
        return try {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply { init(spec) }.generateKey()
        } catch (noStrongBox: ProviderException) {
            // StrongBoxUnavailableException (API 28) is a ProviderException.
            if (!strongBox) throw noStrongBox
            generate(strongBox = false)
        }
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "filex.sync.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val VERSION = "v1"
    }
}
