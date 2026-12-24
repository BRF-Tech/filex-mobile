package sh.brf.filex.sync

import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Files another app wrote through the Files app (ServerFiles) that are not on
 * the server yet: a folder each under [home], with the bytes and a line about
 * them, so that a save outlives the process it was made in.
 */
internal class Edits(private val home: File, private val clock: () -> Long = System::currentTimeMillis) {
    /** @property base the server's version it replaces, or `after:<id>` of the save before it. */
    data class Edit(
        val id: String,
        val account: AccountId,
        val path: RemotePath,
        val base: String,
        val made: Long,
        val open: Boolean,
        /** SHA-256 of what it began with; closed with the same bytes there is nothing to send. */
        val was: String?,
        val content: File,
    )

    /** Open in this process: an app holds the file. */
    private val held = HashSet<String>()

    @Synchronized
    fun begin(account: AccountId, path: RemotePath, base: String, from: File?): Edit {
        val id = UUID.randomUUID().toString()
        val content = File(File(home, id).apply { mkdirs() }, "content")
        if (from != null) from.copyTo(content) else content.createNewFile()
        val made = maxOf(clock(), (all().maxOfOrNull { it.made } ?: 0L) + 1)
        val edit = Edit(id, account, path, base, made, open = true, was = from?.let { sha256(it) }, content = content)
        held += id
        write(edit)
        return edit
    }

    /** The app closed the file. False: nothing to send. */
    @Synchronized
    fun close(edit: Edit): Boolean {
        held -= edit.id
        val now = read(edit.id) ?: return false
        if (now.was != null && now.was == sha256(now.content)) {
            done(now, now.base)
            return false
        }
        write(now.copy(open = false))
        return true
    }

    /** What the file holds for whoever opens it now: the last save that is through. */
    @Synchronized
    fun latest(account: AccountId, path: RemotePath): Edit? = all().lastOrNull { !it.open && it.account == account && it.path == path }

    /** To send, oldest first. One left open by a process that is gone counts once nobody wrote to it for a minute. */
    @Synchronized
    fun ready(): List<String> {
        for (edit in all()) {
            if (edit.open && edit.id !in held && clock() - edit.content.lastModified() > ABANDONED_MS) write(edit.copy(open = false))
        }
        return all().filter { !it.open }.map { it.id }
    }

    /** Left open by a process that is gone, and not yet given up on. */
    @Synchronized
    fun anyOpen(): Boolean = all().any { it.open && it.id !in held }

    @Synchronized
    fun any(): Boolean = all().any { it.id !in held }

    /** On the server as [signature]: the save made after it replaces that version. */
    @Synchronized
    fun done(edit: Edit, signature: String?) {
        for (next in all()) {
            if (next.base == ServerFiles.AFTER + edit.id) write(next.copy(base = signature ?: "none"))
        }
        File(home, edit.id).deleteRecursively()
    }

    @Synchronized
    fun moved(account: AccountId, from: RemotePath, to: RemotePath) {
        for (edit in all()) {
            if (edit.account != account) continue
            val rest = inside(from, edit.path) ?: continue
            write(edit.copy(path = RemotePath.parse(if (rest.isEmpty()) to.toString() else "$to/$rest")))
        }
    }

    /** Lets go of what was written at or below [path] (null: anywhere in the account). */
    @Synchronized
    fun forget(account: AccountId, path: RemotePath?) {
        for (edit in all()) {
            if (edit.account == account && (path == null || inside(path, edit.path) != null)) File(home, edit.id).deleteRecursively()
        }
    }

    private fun all(): List<Edit> = home.list().orEmpty().mapNotNull { read(it) }.sortedBy { it.made }

    fun read(id: String): Edit? = runCatching {
        val line = Json.parseToJsonElement(File(File(home, id), "about.json").readText()) as JsonObject
        fun text(name: String) = line[name]?.jsonPrimitive?.contentOrNull
        Edit(
            id = id,
            account = AccountId(text("account")!!),
            path = RemotePath.parse(text("path")!!),
            base = text("base")!!,
            made = line["made"]!!.jsonPrimitive.longOrNull!!,
            open = text("open") == "true",
            was = text("was"),
            content = File(File(home, id), "content"),
        ).takeIf { it.content.isFile }
    }.getOrNull()

    private fun write(edit: Edit) {
        val folder = File(home, edit.id)
        if (!folder.isDirectory) return
        val next = File(folder, "about.json.new")
        next.writeText(
            buildJsonObject {
                put("account", edit.account.value)
                put("path", edit.path.toString())
                put("base", edit.base)
                put("made", edit.made)
                put("open", edit.open)
                edit.was?.let { put("was", it) }
            }.toString(),
        )
        check(next.renameTo(File(folder, "about.json"))) { "could not write down a save" }
    }

    companion object {
        private const val ABANDONED_MS = 60_000L

        /** What is left of [path] below [folder], "" for the same, null when it is elsewhere. */
        fun inside(folder: RemotePath, path: RemotePath): String? = when {
            folder.storage != path.storage -> null
            folder == path -> ""
            folder.isRoot -> path.rel
            path.rel.startsWith(folder.rel + "/") -> path.rel.substring(folder.rel.length + 1)
            else -> null
        }

        fun sha256(file: File): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
