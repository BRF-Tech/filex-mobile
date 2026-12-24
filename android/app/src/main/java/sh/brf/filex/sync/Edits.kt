package sh.brf.filex.sync

import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Files another app wrote through the Files app (ServerFiles) that are not on
 * the server yet: a folder each under [home], with the bytes and a line about
 * them, so that a save outlives the process it was made in.
 *
 * ⚠ Only a file the app closed itself is a save ([close]). One that ended in
 * any other way may be half of one ([abandon]): it is kept with the reason
 * ([Doubt]), and never takes the place of the file. Large files are copied and hashed outside the lock, since
 * a listing waits for it.
 */
internal class Edits(private val home: File, private val clock: () -> Long = System::currentTimeMillis) {
    /** Why nobody can say that a save is whole. */
    enum class Doubt {
        /** The app took the raw file over, and its last writer closed it: most likely all of it. */
        HANDED,

        /** The app reported an error, or its process or ours ended: most likely a part. */
        CUT,
    }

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
        /** Nobody saw the app finish it: it goes beside the file, not in its place. */
        val doubt: Doubt? = null,
        /** The status the server refused it with: it waits for the person. */
        val refused: Int? = null,
        /** The person was told that it still waits. */
        val told: Boolean = false,
        /** What an unfinished one is called on the server: chosen once, so that a second try finds what the first one left. */
        val beside: String? = null,
        /** The version the server listed once the upload was through, "" while it was not looked at. Null: no upload got through. */
        val landed: String? = null,
    )

    /** The [Doubt.HANDED] copy that was last put beside a file: the next one takes its place. */
    data class Beside(val account: AccountId, val path: RemotePath, val name: String, val signature: String)

    /** Next to [home], where every name is a save. */
    private val besides = File(home.path + "-beside.json")

    /** Being made or open in this process: an app holds the file. */
    private val held = HashSet<String>()

    /** [clears]: the app asked for an empty file ("wt"), so that closing it untouched is a change; without it nothing written is nothing saved. */
    fun begin(account: AccountId, path: RemotePath, base: String, from: File?, clears: Boolean = true): Edit {
        val id = UUID.randomUUID().toString()
        synchronized(this) { held += id }
        try {
            val content = File(File(home, id).apply { mkdirs() }, "content")
            val was = if (from != null) copied(from, content) else content.createNewFile().let { if (clears) null else sha256(content) }
            return synchronized(this) {
                val made = maxOf(clock(), (all().maxOfOrNull { it.made } ?: 0L) + 1)
                Edit(id, account, path, base, made, open = true, was = was, content = content).also(::write)
            }
        } catch (error: Exception) {
            synchronized(this) { held -= id }
            File(home, id).deleteRecursively()
            throw error
        }
    }

    /** The app closed the file: it is whole. False: nothing to send. */
    fun close(edit: Edit): Boolean = ended(edit, doubt = null) { it.was != null && it.was == sha256(it.content) }

    /**
     * The app let go of the file without saying that it was through: it
     * stopped, gave up, or wrote past us. What there is of it is kept, with
     * [why]. False: it wrote nothing.
     */
    fun abandon(edit: Edit, why: Doubt = Doubt.CUT): Boolean = ended(edit, why) { it.content.length() == 0L || (it.was != null && it.was == sha256(it.content)) }

    private fun ended(edit: Edit, doubt: Doubt?, nothing: (Edit) -> Boolean): Boolean {
        val before = read(edit.id)
        val same = before != null && nothing(before)
        return synchronized(this) {
            held -= edit.id
            // Read again: a rename may have moved it meanwhile.
            val now = read(edit.id) ?: return false
            if (same) done(now, now.base) else write(now.copy(open = false, doubt = doubt))
            !same
        }
    }

    /** It was never given to an app. */
    @Synchronized
    fun drop(edit: Edit) {
        held -= edit.id
        File(home, edit.id).deleteRecursively()
    }

    /** What the file holds for whoever opens it now: the last save that is whole. */
    @Synchronized
    fun latest(account: AccountId, path: RemotePath): Edit? = all().lastOrNull { !it.open && it.doubt == null && it.account == account && it.path == path }

    /** To send, oldest first. One left open by a process that is gone is given up on once nobody wrote to it for a minute. */
    fun ready(): List<String> {
        val left = synchronized(this) {
            for (name in home.list().orEmpty()) {
                // Its process ended while it was being made.
                if (name !in held && !File(File(home, name), "about.json").exists()) File(home, name).deleteRecursively()
            }
            all().filter { it.open && it.id !in held && clock() - it.content.lastModified() > ABANDONED_MS }
        }
        left.forEach { abandon(it) }
        return synchronized(this) { all().filter { !it.open }.map { it.id } }
    }

    /** What the person has not on the server yet, open files apart. */
    @Synchronized
    fun waiting(account: AccountId): List<Edit> = all().filter { !it.open && it.account == account }

    /** Every account's. */
    @Synchronized
    fun waiting(): List<Edit> = all().filter { !it.open }

    @Synchronized
    fun anyOpen(): Boolean = all().any { it.open }

    @Synchronized
    fun refuse(id: String, status: Int) {
        read(id)?.let { write(it.copy(refused = status)) }
    }

    @Synchronized
    fun told(id: String) {
        read(id)?.let { write(it.copy(told = true)) }
    }

    @Synchronized
    fun beside(id: String, name: String) {
        read(id)?.let { write(it.copy(beside = name, landed = null)) }
    }

    @Synchronized
    fun landed(id: String, signature: String) {
        read(id)?.let { write(it.copy(landed = signature)) }
    }

    @Synchronized
    fun besides(account: AccountId): List<Beside> = allBesides().filter { it.account == account }

    @Synchronized
    fun sentBeside(sent: Beside) = write(allBesides().filterNot { it.account == sent.account && it.path == sent.path } + sent)

    private fun allBesides(): List<Beside> = runCatching {
        Json.parseToJsonElement(besides.readText()).jsonArray.map { line ->
            fun text(name: String) = line.jsonObject[name]!!.jsonPrimitive.content
            Beside(AccountId(text("account")), RemotePath.parse(text("path")), text("name"), text("signature"))
        }
    }.getOrDefault(emptyList())

    private fun write(all: List<Beside>) {
        val next = File(besides.path + ".new")
        next.writeText(
            buildJsonArray {
                for (one in all.takeLast(MAX_BESIDES)) addJsonObject { put("account", one.account.value); put("path", one.path.toString()); put("name", one.name); put("signature", one.signature) }
            }.toString(),
        )
        check(next.renameTo(besides)) { "could not write down a copy" }
    }

    /** The account goes by another id now. */
    @Synchronized
    fun reassign(from: AccountId, to: AccountId) {
        if (besides(from).isNotEmpty()) write(allBesides().map { if (it.account == from) it.copy(account = to) else it })
        for (edit in all()) if (edit.account == from) write(edit.copy(account = to))
    }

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
        if (path == null && besides(account).isNotEmpty()) write(allBesides().filterNot { it.account == account })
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
            doubt = text("doubt")?.let { why -> Doubt.entries.firstOrNull { it.name == why } ?: Doubt.CUT },
            refused = text("refused")?.toIntOrNull(),
            told = text("told") == "true",
            beside = text("beside"),
            landed = text("landed"),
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
                edit.doubt?.let { put("doubt", it.name) }
                edit.refused?.let { put("refused", it) }
                if (edit.told) put("told", true)
                edit.beside?.let { put("beside", it) }
                edit.landed?.let { put("landed", it) }
            }.toString(),
        )
        check(next.renameTo(File(folder, "about.json"))) { "could not write down a save" }
    }

    companion object {
        private const val ABANDONED_MS = 60_000L
        private const val MAX_BESIDES = 200

        /** What is left of [path] below [folder], "" for the same, null when it is elsewhere. */
        fun inside(folder: RemotePath, path: RemotePath): String? = when {
            folder.storage != path.storage -> null
            folder == path -> ""
            folder.isRoot -> path.rel
            path.rel.startsWith(folder.rel + "/") -> path.rel.substring(folder.rel.length + 1)
            else -> null
        }

        fun sha256(file: File): String = read(file) { _, _ -> }

        /** Copies [from], and returns the SHA-256 of what was copied. */
        private fun copied(from: File, to: File): String = to.outputStream().use { out -> read(from) { bytes, n -> out.write(bytes, 0, n) } }

        private fun read(file: File, each: (ByteArray, Int) -> Unit): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                    each(buffer, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
