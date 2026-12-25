package sh.brf.filex.sync

import io.github.mgarmash.filex.model.RemotePath
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** A folder could not be kept or resumed; [code] is what the page tells the person. */
class FolderSyncException(val code: String, message: String) : Exception(message)

/** What became of a folder key on the server when its folder was let go. */
enum class Revocation { REVOKED, UNSUPPORTED, FAILED }

/**
 * The server side of a kept folder's key (SyncKeys), through the API every
 * filex the app supports has:
 *
 *  - `POST /api/tokens` with the account's key mints a key of the same
 *    person, `read,write,delete` and `root:<folder>`: the server holds every
 *    request it makes to that folder (RBAC.md, "Token scopes"). The server
 *    refuses one wider than the account's own access there (403).
 *  - `DELETE /api/auth/token` with the folder key itself revokes it
 *    (filex 0.70 and later); else `DELETE /api/tokens/{id}` with the
 *    account's key, which an older server has.
 */
class FolderCredentials(
    private val http: OkHttpClient,
    private val userAgent: String,
) {
    data class Minted(val token: String, val id: Long?)

    fun mint(server: String, accountToken: String, folder: RemotePath, label: String, scopes: String = scopes(folder), days: Int = 0): Minted {
        val request = request(server, "api/tokens", accountToken)
            .post(mintBody(label, scopes, days).toRequestBody(JSON))
            .build()
        val (code, body) = try {
            http.newCall(request).execute().use { it.code to it.body.string() }
        } catch (error: IOException) {
            throw FolderSyncException("unreachable", error.message ?: "server unreachable")
        }
        when {
            code in 200..299 -> return parseMinted(body) ?: throw FolderSyncException("failed", "unreadable answer")
            code == 401 -> throw FolderSyncException("refused", "the server did not accept the account's key")
            code == 403 -> throw FolderSyncException("forbidden", "the server refused a key for this folder")
            // Not now, which is no answer about the folder.
            code == 429 || code >= 500 -> throw FolderSyncException("busy", "HTTP $code")
            else -> throw FolderSyncException("failed", "HTTP $code")
        }
    }

    fun revoke(server: String, folderToken: String?, serverId: Long?, accountToken: String?): Revocation {
        var unreachable = false
        if (folderToken != null) {
            when (val code = status(request(server, "api/auth/token", folderToken).delete().build())) {
                null -> unreachable = true
                else -> when (revokeSelfOutcome(code)) {
                    Revocation.REVOKED -> return Revocation.REVOKED
                    Revocation.FAILED -> unreachable = true
                    Revocation.UNSUPPORTED -> Unit
                }
            }
        }
        if (serverId != null && accountToken != null) {
            when (val code = status(request(server, "api/tokens/$serverId", accountToken).delete().build())) {
                null -> unreachable = true
                else -> if (code in 200..299 || code == 404) return Revocation.REVOKED else if (code >= 500) unreachable = true
            }
        }
        return if (unreachable) Revocation.FAILED else Revocation.UNSUPPORTED
    }

    /** Whether the server turns [token] down. ⚠ No answer, or another one, says nothing about the key. */
    fun isRefused(server: String, token: String): Boolean = status(request(server, "api/auth/me", token).build()) == 401

    private fun status(request: Request): Int? = try {
        http.newCall(request).execute().use { it.code }
    } catch (error: IOException) {
        null
    }

    private fun request(server: String, path: String, token: String): Request.Builder =
        Request.Builder()
            .url(endpoint(server, path))
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("User-Agent", userAgent)

    companion object {
        private val JSON = "application/json".toMediaType()

        /** The verbs a two-way folder needs, held to the folder. */
        fun scopes(folder: RemotePath): String = "read,write,delete,root:$folder"

        /** What an upload into a folder needs (the camera backup, a person's own uploads): nothing it holds can delete. */
        fun uploadScopes(folder: RemotePath): String = "read,write,root:$folder"

        fun mintBody(label: String, folder: RemotePath): String = mintBody(label, scopes(folder))

        /**
         * [days] 0: it does not expire. `for_device`: the app's own key, not one the person made, so a
         * password change that signs the phones out ends it too. A server that does not know it ignores it.
         */
        fun mintBody(label: String, scopes: String, days: Int = 0): String = buildJsonObject {
            put("label", label)
            put("scopes", scopes)
            put("for_device", true)
            if (days > 0) put("expires_in_days", days)
        }.toString()

        /** `{"token": "...", "row": {"id": 7, ...}}`; null without a token. */
        fun parseMinted(body: String): Minted? = runCatching {
            val obj = Json.parseToJsonElement(body) as JsonObject
            val token = (obj["token"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                ?: return null
            val id = ((obj["row"] as? JsonObject)?.get("id") as? JsonPrimitive)?.longOrNull
            Minted(token, id)
        }.getOrNull()

        /**
         * `DELETE /api/auth/token`: 200 revoked now, 401 not valid anyway; 400,
         * 403, 404 and 405 a server without the call (or a key it cannot end).
         */
        fun revokeSelfOutcome(code: Int): Revocation = when {
            code in 200..299 || code == 401 -> Revocation.REVOKED
            code == 400 || code == 403 || code == 404 || code == 405 -> Revocation.UNSUPPORTED
            else -> Revocation.FAILED
        }

        /** The server's address may carry a path (`https://host/team`). */
        fun endpoint(server: String, path: String): String = server.trimEnd('/') + "/" + path

        /** The name the server lists the key under: the phone, then the folder. */
        fun label(device: String, folder: RemotePath, use: String = "sync"): String {
            val where = folder.toString().let { if (it.length > 120) "…" + it.takeLast(119) else it }
            return "filex Android $use - $device - $where"
        }
    }
}
