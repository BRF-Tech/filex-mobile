// Adapted from mgarmash/filex-android 91250c13
// app/.../provider/PinsDocumentsProvider.kt and PinsDocumentsBackend.kt
// (MIT, res/raw/filex_android_license). Changes: an account behind the app's
// lock is listed only while it is open in the app (LockState), only kept
// folders are listed, no legacy document ids, MIME types from MimeTypeMap,
// the server's other folders and files beside the kept ones (ServerFiles).
package sh.brf.filex.sync

import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import androidx.core.net.toUri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import io.github.mgarmash.filex.api.FilexApiException
import io.github.mgarmash.filex.data.db.BaselineRow
import io.github.mgarmash.filex.data.db.PinKind
import io.github.mgarmash.filex.data.db.PinRow
import io.github.mgarmash.filex.data.syncstore.SyncRunner
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.RunMode
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import sh.brf.filex.LocalNetworkException
import sh.brf.filex.R
import sh.brf.filex.Words
import sh.brf.filex.transfer.ServerException

internal data class ProviderAccount(val id: AccountId, val serverUrl: String, val email: String)

internal interface FolderDocumentsBackend {
    val filesDir: File
    fun listAccounts(): List<ProviderAccount>
    fun listPins(accountId: AccountId): List<PinRow>
    fun getPin(accountId: AccountId, pinId: Long): PinRow?
    fun loadBaseline(accountId: AccountId, pinId: Long): List<BaselineRow>
    fun scheduleSyncAfterEdit(accountId: AccountId, pinId: Long)

    /** The rest of the account's server; null where only its kept folders are shown. */
    fun server(accountId: AccountId): ServerFiles?
}

internal class FolderSyncDocumentsBackend(context: Context) : FolderDocumentsBackend {
    private val sync = FolderSync.get(context)

    override val filesDir: File
        get() = sync.syncDir

    override fun listAccounts(): List<ProviderAccount> = runBlocking {
        sync.knownAccounts()
            .filter { sync.shows(it) && (sync.showsServer(it) || sync.folderPins(it).isNotEmpty()) }
            .mapNotNull { id ->
                // The page's name for an account: `server|email` (src/account.ts keyOf).
                val email = sync.accountKey(id)?.substringAfterLast('|') ?: return@mapNotNull null
                ProviderAccount(id, sync.server(id) ?: return@mapNotNull null, email)
            }
    }

    override fun server(accountId: AccountId): ServerFiles? = sync.files.takeIf { sync.showsServer(accountId) }

    override fun listPins(accountId: AccountId): List<PinRow> = runBlocking { sync.folderPins(accountId) }

    override fun getPin(accountId: AccountId, pinId: Long): PinRow? = runBlocking {
        sync.folderPins(accountId).firstOrNull { it.id == pinId }
    }

    override fun loadBaseline(accountId: AccountId, pinId: Long): List<BaselineRow> = runBlocking {
        sync.database.baselineDao().load(accountId, pinId)
    }

    override fun scheduleSyncAfterEdit(accountId: AccountId, pinId: Long) {
        edits.execute {
            runCatching {
                runBlocking { sync.pins.markQueued(accountId, pinId) }
                FolderSchedule.enqueue(sync.context, accountId, pinId, RunMode.MANUAL, delayMillis = EDIT_SYNC_DELAY_MS, replaceWhenIdle = true)
            }
        }
    }

    private companion object {
        /** Edits in a row (an app saving in steps) make one pass. */
        const val EDIT_SYNC_DELAY_MS = 10_000L
        val edits = Executors.newSingleThreadExecutor()
    }
}

open class FolderDocumentsProvider : DocumentsProvider() {
    private val backend by lazy { createBackend() }

    internal open fun createBackend(): FolderDocumentsBackend =
        FolderSyncDocumentsBackend(requireNotNull(context))

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val columns = projection ?: DEFAULT_ROOT_PROJECTION
        val cursor = MatrixCursor(columns)
        cursor.setNotificationUri(
            requireNotNull(context).contentResolver,
            DocumentsContract.buildRootsUri(authority(requireNotNull(context))),
        )
        for (account in backend.listAccounts()) {
            cursor.addRow(
                columns,
                mapOf(
                    DocumentsContract.Root.COLUMN_ROOT_ID to accountDocumentId(account.id),
                    // Leave to a tree given while only kept folders are shown is leave to those.
                    DocumentsContract.Root.COLUMN_DOCUMENT_ID to if (backend.server(account.id) != null) rootDocumentId(account.id) else accountDocumentId(account.id),
                    DocumentsContract.Root.COLUMN_TITLE to rootTitle(account),
                    DocumentsContract.Root.COLUMN_SUMMARY to account.email,
                    DocumentsContract.Root.COLUMN_FLAGS to ROOT_FLAGS,
                    DocumentsContract.Root.COLUMN_MIME_TYPES to "*/*",
                    DocumentsContract.Root.COLUMN_AVAILABLE_BYTES to backend.filesDir.usableSpace,
                ),
            )
        }
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val columns = projection ?: DEFAULT_DOCUMENT_PROJECTION
        val cursor = MatrixCursor(columns)
        val accountRoot = resolveAccountRoot(documentId)
        if (accountRoot != null) {
            cursor.addDocumentRow(columns, documentId, rootTitle(accountRoot), null, directory = true, mutableDocument = false, supportsCreate = false)
            return cursor
        }
        parseServerId(documentId)?.let { doc ->
            val files = serverOf(doc)
            val waiting = files.edits.latest(doc.accountId, doc.path)
            val folder = if (doc.path.isRoot) null else answered { files.look(doc.accountId, doc.path.parent()) }
            val entry = if (doc.path.isRoot) ServerEntry(doc.path, true, 0, 0, null)
            else folder?.entries?.firstOrNull { it.path == doc.path } ?: throw FileNotFoundException("document does not exist")
            // A storage may be written to until its listing says no.
            val root = if (doc.path.isRoot) files.lastSeen(doc.accountId, doc.path) else null
            cursor.addServerRow(columns, doc.accountId, if (root == null) entry else entry.copy(perm = if (root.takes) null else "viewer"), fixed = doc.path.isRoot || folder?.readOnly == true || folder?.encrypted == true, waiting)
            return cursor
        }
        val resolved = resolveDocument(documentId)
        if (resolved.pinRoot) {
            cursor.addDocumentRow(columns, documentId, resolved.displayName, resolved.file, directory = true, mutableDocument = false, supportsCreate = true)
            return cursor
        }
        val type = trackedType(resolved.file) ?: throw FileNotFoundException("document does not exist")
        cursor.addDocumentRow(
            columns,
            documentId,
            resolved.displayName,
            resolved.file,
            directory = type == TrackedType.DIRECTORY,
            mutableDocument = true,
            supportsCreate = type == TrackedType.DIRECTORY,
        )
        return cursor
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val columns = projection ?: DEFAULT_DOCUMENT_PROJECTION
        val cursor = MatrixCursor(columns)
        cursor.setNotificationUri(
            requireNotNull(context).contentResolver,
            DocumentsContract.buildChildDocumentsUri(authority(requireNotNull(context)), parentDocumentId),
        )
        val accountRoot = resolveAccountRoot(parentDocumentId)
        if (accountRoot != null) {
            val pins = backend.listPins(accountRoot.id)
                .mapNotNull { pin -> pinRootRow(pin)?.let { row -> pin to row } }
                .sortedBy { (_, row) -> row.displayName.lowercase(Locale.ROOT) }
            for ((_, row) in pins) {
                cursor.addDocumentRow(columns, row.documentId, row.displayName, row.file, directory = true, mutableDocument = false, supportsCreate = true)
            }
            val files = (if (isWhole(parentDocumentId)) backend.server(accountRoot.id) else null) ?: return cursor
            try {
                val kept = backend.listPins(accountRoot.id).map { it.remotePath }.toSet()
                for (storage in files.storages(accountRoot.id)) {
                    val root = RemotePath(storage, "")
                    if (root.toString() !in kept) cursor.addServerRow(columns, accountRoot.id, ServerEntry(root, true, 0, 0, null), fixed = true, null)
                }
            } catch (error: IOException) {
                cursor.say(DocumentsContract.EXTRA_ERROR, words(error))
            }
            return cursor
        }
        parseServerId(parentDocumentId)?.let { doc ->
            listServerFolder(cursor, columns, doc)
            return cursor
        }
        val parent = resolveDocument(parentDocumentId)
        if (!parent.directory) throw FileNotFoundException("document is not a directory")
        if (!parent.file.isDirectory) return cursor
        val baseline = backend.loadBaseline(parent.pin.accountId, parent.pin.id).associateBy { it.rel }
        val children = parent.file.listFiles()
            ?.filter { trackedType(it) != null && !it.name.startsWith(PARTIAL_PREFIX) && !it.name.contains("..") }
            ?.sortedWith(compareBy<File> { it.name.lowercase(Locale.ROOT) }.thenBy { it.name })
            .orEmpty()
        for (child in children) {
            val type = trackedType(child) ?: continue
            val rel = childRel(parent.rel, child.name)
            if (!isListable(child, rel, type, baseline)) continue
            cursor.addDocumentRow(
                columns,
                documentId(parent.pin.accountId, parent.pin.id, rel),
                child.name,
                child,
                directory = type == TrackedType.DIRECTORY,
                mutableDocument = true,
                supportsCreate = type == TrackedType.DIRECTORY,
            )
        }
        return cursor
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode !in setOf("r", "w", "wt", "rw")) throw FileNotFoundException("unsupported mode $mode")
        parseServerId(documentId)?.let { return openServerFile(it, mode, signal) }
        val resolved = resolveDocument(documentId)
        if (trackedType(resolved.file) != TrackedType.FILE) throw FileNotFoundException("document is not a file")
        val parcelMode = try {
            ParcelFileDescriptor.parseMode(mode)
        } catch (error: IllegalArgumentException) {
            throw FileNotFoundException("unsupported mode $mode")
        }
        if (mode == "r") return ParcelFileDescriptor.open(resolved.file, parcelMode)
        return try {
            ParcelFileDescriptor.open(resolved.file, parcelMode, Handler(Looper.getMainLooper())) {
                backend.scheduleSyncAfterEdit(resolved.pin.accountId, resolved.pin.id)
            }
        } catch (error: IOException) {
            throw FileNotFoundException(error.message ?: "cannot open document").apply { initCause(error) }
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        parseServerId(parentDocumentId)?.let { doc ->
            validateDisplayName(displayName)
            val files = serverOf(doc)
            val made = answered {
                if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) files.makeFolder(doc.accountId, doc.path, displayName)
                else files.create(doc.accountId, doc.path, displayName)
            }
            return serverId(doc.accountId, made)
        }
        val parent = resolveMutableParent(parentDocumentId)
        validateDisplayName(displayName)
        if (!parent.file.isDirectory) throw FileNotFoundException("parent directory does not exist")
        val target = File(parent.file, displayName)
        if (existsNoFollow(target)) throw FileNotFoundException("document already exists")
        try {
            if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                Files.createDirectory(target.toPath())
            } else {
                Files.createFile(target.toPath())
            }
        } catch (error: IOException) {
            throw FileNotFoundException(error.message ?: "cannot create document").apply { initCause(error) }
        }
        backend.scheduleSyncAfterEdit(parent.pin.accountId, parent.pin.id)
        return documentId(parent.pin.accountId, parent.pin.id, childRel(parent.rel, displayName))
    }

    override fun deleteDocument(documentId: String) {
        parseServerId(documentId)?.let { doc ->
            if (doc.path.isRoot) throw FileNotFoundException("a storage cannot be deleted")
            answered { serverOf(doc).delete(doc.accountId, doc.path) }
            revokeDocumentPermission(documentId)
            return
        }
        val resolved = resolveMutableDocument(documentId)
        if (!existsNoFollow(resolved.file)) throw FileNotFoundException("document does not exist")
        val deleted = if (trackedType(resolved.file) == TrackedType.DIRECTORY) {
            resolved.file.deleteRecursively()
        } else {
            resolved.file.delete()
        }
        if (!deleted && existsNoFollow(resolved.file)) throw FileNotFoundException("cannot delete document")
        backend.scheduleSyncAfterEdit(resolved.pin.accountId, resolved.pin.id)
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        parseServerId(documentId)?.let { doc ->
            if (doc.path.isRoot) throw FileNotFoundException("a storage cannot be renamed")
            validateDisplayName(displayName)
            return serverId(doc.accountId, answered { serverOf(doc).rename(doc.accountId, doc.path, displayName) })
        }
        val resolved = resolveMutableDocument(documentId)
        validateDisplayName(displayName)
        if (!existsNoFollow(resolved.file)) throw FileNotFoundException("document does not exist")
        val parentFile = resolved.file.parentFile ?: throw FileNotFoundException("document has no parent")
        val target = File(parentFile, displayName)
        if (existsNoFollow(target)) throw FileNotFoundException("document already exists")
        try {
            Files.move(resolved.file.toPath(), target.toPath())
        } catch (error: IOException) {
            throw FileNotFoundException(error.message ?: "cannot rename document").apply { initCause(error) }
        }
        backend.scheduleSyncAfterEdit(resolved.pin.accountId, resolved.pin.id)
        val parentRel = resolved.rel.substringBeforeLast('/', "")
        return documentId(resolved.pin.accountId, resolved.pin.id, childRel(parentRel, displayName))
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        if (parentDocumentId == documentId) return false
        parseServerId(documentId)?.let { child ->
            val root = resolveAccountRoot(parentDocumentId)
            if (root != null) return isWhole(parentDocumentId) && root.id == child.accountId
            val parent = parseServerId(parentDocumentId) ?: return false
            return parent.accountId == child.accountId && Edits.inside(parent.path, child.path) != null
        }
        parseServerId(parentDocumentId)?.let { parent ->
            // A kept folder, met on the way down through the server's own.
            val child = runCatching { resolveDocument(documentId) }.getOrNull() ?: return false
            return child.pin.accountId == parent.accountId && Edits.inside(parent.path, RemotePath.parse(child.pin.remotePath)) != null
        }
        val accountRoot = resolveAccountRoot(parentDocumentId)
        if (accountRoot != null) {
            val child = runCatching { resolveDocument(documentId) }.getOrNull() ?: return false
            // The old id keeps the meaning it was given with.
            return (child.pinRoot || isWhole(parentDocumentId)) && child.pin.accountId == accountRoot.id
        }
        val parent = runCatching { resolveDocument(parentDocumentId) }.getOrNull() ?: return false
        val child = runCatching { resolveDocument(documentId) }.getOrNull() ?: return false
        if (parent.pin.accountId != child.pin.accountId || parent.pin.id != child.pin.id || child.pinRoot) return false
        if (!parent.directory) return false
        return parent.rel.isEmpty() || child.rel.startsWith(parent.rel + "/")
    }

    // --- the server's own folders ---------------------------------------

    private class ServerDoc(val accountId: AccountId, val path: RemotePath)

    private fun parseServerId(id: String): ServerDoc? {
        if (!id.startsWith(SERVER_DOCUMENT_PREFIX)) return null
        val parts = id.split(':', limit = 3)
        return runCatching { ServerDoc(AccountId(parts[1]), RemotePath.parse(parts[2])) }.getOrElse { throw FileNotFoundException("invalid document id") }
    }

    /** ⚠ As [resolveDocument]: an account the Files app may not show answers nothing. */
    private fun serverOf(doc: ServerDoc): ServerFiles {
        if (backend.listAccounts().none { it.id == doc.accountId }) throw FileNotFoundException("account is not available")
        return backend.server(doc.accountId) ?: throw FileNotFoundException("only kept folders are shown")
    }

    /** What the system's file picker shows for an error is its own; the app that asked gets the reason. */
    private fun <T> answered(work: () -> T): T = try {
        work()
    } catch (error: FileNotFoundException) {
        throw error
    } catch (error: IOException) {
        throw FileNotFoundException(words(error)).apply { initCause(error) }
    }

    private fun words(error: IOException): String {
        if (error is LocalNetworkException) return Words.text(requireNotNull(context), R.string.files_local_network)
        val status = (error as? ServerException)?.status ?: (error as? FilexApiException)?.status
        return Words.text(
            requireNotNull(context),
            when (status) {
                401 -> R.string.files_refused
                403 -> R.string.files_forbidden
                404 -> R.string.files_missing
                else -> R.string.files_unreachable
            },
        )
    }

    private fun MatrixCursor.say(what: String, text: String) {
        extras = Bundle().apply { putString(what, text) }
    }

    private fun listServerFolder(cursor: MatrixCursor, columns: Array<out String>, doc: ServerDoc) {
        val files = serverOf(doc)
        val folder = try {
            files.look(doc.accountId, doc.path)
        } catch (error: IOException) {
            cursor.say(DocumentsContract.EXTRA_ERROR, words(error))
            files.lastSeen(doc.accountId, doc.path) ?: return
        }
        if (folder.encrypted) {
            cursor.say(DocumentsContract.EXTRA_INFO, Words.text(requireNotNull(context), R.string.files_encrypted))
            return
        }
        // A kept folder is the same one everywhere: its copy on this phone, under the sync's rules.
        val kept = backend.listPins(doc.accountId).associateBy { it.remotePath }
        for (entry in folder.entries.sortedWith(compareBy<ServerEntry> { it.path.name.lowercase(Locale.ROOT) }.thenBy { it.path.name })) {
            val pin = kept[entry.path.toString()]?.let(::pinRootRow)
            if (pin != null) {
                cursor.addDocumentRow(columns, pin.documentId, pin.displayName, pin.file, directory = true, mutableDocument = false, supportsCreate = true)
            } else {
                cursor.addServerRow(columns, doc.accountId, entry, folder.readOnly, if (entry.dir) null else files.edits.latest(doc.accountId, entry.path))
            }
        }
    }

    private fun MatrixCursor.addServerRow(columns: Array<out String>, id: AccountId, entry: ServerEntry, fixed: Boolean, waiting: Edits.Edit?) {
        var flags = 0
        if (entry.dir) {
            // Whether a storage takes files is known once it is listed; it says no itself.
            if ((!fixed || entry.path.isRoot) && entry.writable) flags = flags or DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
        } else if (!fixed && entry.writable) {
            flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_WRITE
        }
        if (!fixed && entry.writable) flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_DELETE or DocumentsContract.Document.FLAG_SUPPORTS_RENAME
        val name = entry.path.name.ifEmpty { entry.path.storage }
        addRow(
            columns,
            mapOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID to serverId(id, entry.path),
                DocumentsContract.Document.COLUMN_DISPLAY_NAME to name,
                DocumentsContract.Document.COLUMN_MIME_TYPE to mimeType(name, entry.dir),
                DocumentsContract.Document.COLUMN_FLAGS to flags,
                DocumentsContract.Document.COLUMN_SIZE to (waiting?.content?.length() ?: entry.size),
                DocumentsContract.Document.COLUMN_LAST_MODIFIED to (waiting?.content?.lastModified() ?: entry.modified).takeIf { it > 0 },
            ),
        )
    }

    private fun openServerFile(doc: ServerDoc, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val files = serverOf(doc)
        if (doc.path.isRoot) throw FileNotFoundException("document is not a file")
        if (mode == "r") {
            return ParcelFileDescriptor.open(answered { files.fetch(doc.accountId, doc.path, signal) }, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        // "w" may keep or drop what the file held; dropping it spares fetching it first. An app that then writes nothing saved nothing.
        val edit = answered { files.edit(doc.accountId, doc.path, keep = mode == "rw", clears = mode == "wt", signal) }
        val how = if (mode == "rw") ParcelFileDescriptor.MODE_READ_WRITE else ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE
        return try {
            files.hand(edit, how)
        } catch (error: IOException) {
            throw FileNotFoundException(error.message ?: "cannot open document").apply { initCause(error) }
        }
    }

    private fun resolveMutableParent(documentId: String): ResolvedDocument {
        if (resolveAccountRoot(documentId) != null) throw FileNotFoundException("cannot create at the account root")
        val parent = resolveDocument(documentId)
        if (!parent.directory) throw FileNotFoundException("parent is not a directory")
        return parent
    }

    private fun resolveMutableDocument(documentId: String): ResolvedDocument {
        val resolved = resolveDocument(documentId)
        if (resolved.pinRoot) throw FileNotFoundException("kept folders cannot be changed here")
        return resolved
    }

    private fun isWhole(rootDocumentId: String) = rootDocumentId.startsWith(ROOT_DOCUMENT_PREFIX)

    private fun resolveAccountRoot(documentId: String): ProviderAccount? {
        val prefix = listOf(ROOT_DOCUMENT_PREFIX, ACCOUNT_DOCUMENT_PREFIX).firstOrNull(documentId::startsWith) ?: return null
        val accountId = runCatching { AccountId(documentId.removePrefix(prefix)) }.getOrNull() ?: return null
        return backend.listAccounts().firstOrNull { it.id == accountId }
    }

    /** ⚠ Every document goes through here: an account the Files app may not show opens nothing. */
    private fun resolveDocument(id: String): ResolvedDocument {
        val parsed = parseDocumentId(id)
        if (backend.listAccounts().none { it.id == parsed.accountId }) throw FileNotFoundException("account is not available")
        val pin = backend.getPin(parsed.accountId, parsed.pinId) ?: throw FileNotFoundException("folder is not kept")
        val pinPath = try {
            RemotePath.parse(pin.remotePath)
        } catch (error: IllegalArgumentException) {
            throw FileNotFoundException("folder path is invalid")
        }
        val root = try {
            SyncRunner.localRoot(backend.filesDir, pin.accountId, pinPath, pin.kind == PinKind.FILE)
        } catch (error: IllegalArgumentException) {
            throw FileNotFoundException("folder root is invalid")
        }
        val file = if (parsed.rel.isEmpty()) root else File(root, parsed.rel)
        if (!isInside(root, file)) throw FileNotFoundException("document path is invalid")
        return ResolvedDocument(
            pin = pin,
            rel = parsed.rel,
            file = file,
            pinRoot = parsed.rel.isEmpty(),
            displayName = if (parsed.rel.isEmpty()) pinDisplayName(pin, pinPath) else file.name,
            directory = parsed.rel.isEmpty() || Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS),
        )
    }

    private fun pinRootRow(pin: PinRow): PinRootRow? {
        val pinPath = runCatching { RemotePath.parse(pin.remotePath) }.getOrNull() ?: return null
        val root = runCatching { SyncRunner.localRoot(backend.filesDir, pin.accountId, pinPath, false) }.getOrNull() ?: return null
        return PinRootRow(documentId(pin.accountId, pin.id, ""), pinDisplayName(pin, pinPath), root)
    }

    private fun pinDisplayName(pin: PinRow, pinPath: RemotePath): String =
        pinPath.name.ifEmpty { pinPath.storage }.ifEmpty { pin.remotePath }

    private fun rootTitle(account: ProviderAccount): String {
        val host = runCatching { account.serverUrl.toUri().host?.takeUnless { it.isBlank() } }.getOrNull()
        return "filex – ${host ?: account.serverUrl}"
    }

    /** A file the engine has not yet agreed on is listed; one that changed since is listed once it is whole. */
    private fun isListable(file: File, rel: String, type: TrackedType, baseline: Map<String, BaselineRow>): Boolean {
        val row = baseline[rel] ?: return true
        if (row.isDir != (type == TrackedType.DIRECTORY)) return false
        return row.localSig.isNotEmpty() && localSignature(file, type) == row.localSig
    }

    private fun localSignature(file: File, type: TrackedType): String =
        if (type == TrackedType.DIRECTORY) "dir" else "${file.length()}:${file.lastModified()}"

    private fun validateDisplayName(displayName: String) {
        val invalid = displayName.isBlank() ||
            displayName == "." ||
            displayName == ".." ||
            displayName.contains("..") ||
            displayName.contains('/') ||
            displayName.contains('\u0000') ||
            displayName.startsWith(PARTIAL_PREFIX) ||
            displayName.toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES
        if (invalid) throw FileNotFoundException("invalid display name")
    }

    private fun parseDocumentId(id: String): ParsedDocumentId {
        val parts = id.split(':', limit = 4)
        if (parts.size != 4 || parts[0] != "pin") throw FileNotFoundException("invalid document id")
        val accountId = runCatching { AccountId(parts[1]) }.getOrNull() ?: throw FileNotFoundException("invalid document id")
        val pinId = parts[2].toLongOrNull()?.takeIf { it > 0 } ?: throw FileNotFoundException("invalid document id")
        val rel = parts[3]
        val invalidRel = rel.contains("..") ||
            rel.startsWith('/') ||
            rel.contains('\u0000') ||
            (rel.isNotEmpty() && rel.split('/').any { it.isEmpty() || it == "." })
        if (invalidRel) throw FileNotFoundException("invalid document id")
        return ParsedDocumentId(accountId, pinId, rel)
    }

    private fun isInside(root: File, file: File): Boolean {
        val rootPath = root.canonicalFile.path
        val filePath = file.canonicalFile.path
        return filePath == rootPath || filePath.startsWith(rootPath + File.separator)
    }

    private fun existsNoFollow(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun trackedType(file: File): TrackedType? {
        val path = file.toPath()
        return when {
            Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> TrackedType.FILE
            Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> TrackedType.DIRECTORY
            else -> null
        }
    }

    private fun childRel(parentRel: String, name: String): String = if (parentRel.isEmpty()) name else "$parentRel/$name"

    private fun mimeType(displayName: String, directory: Boolean): String {
        if (directory) return DocumentsContract.Document.MIME_TYPE_DIR
        val extension = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    private fun MatrixCursor.addDocumentRow(
        columns: Array<out String>,
        documentId: String,
        displayName: String,
        file: File?,
        directory: Boolean,
        mutableDocument: Boolean,
        supportsCreate: Boolean,
    ) {
        var flags = 0
        if (directory && supportsCreate) {
            flags = flags or DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
        } else if (file != null && trackedType(file) == TrackedType.FILE) {
            flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_WRITE
        }
        if (mutableDocument) {
            flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_DELETE or DocumentsContract.Document.FLAG_SUPPORTS_RENAME
        }
        addRow(
            columns,
            mapOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID to documentId,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME to displayName,
                DocumentsContract.Document.COLUMN_MIME_TYPE to mimeType(displayName, directory),
                DocumentsContract.Document.COLUMN_FLAGS to flags,
                DocumentsContract.Document.COLUMN_SIZE to if (!directory && file != null) file.length() else 0L,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED to file?.takeIf { it.exists() }?.lastModified(),
            ),
        )
    }

    private fun MatrixCursor.addRow(columns: Array<out String>, values: Map<String, Any?>) {
        val row = newRow()
        for (column in columns) row.add(values[column])
    }

    private data class ParsedDocumentId(val accountId: AccountId, val pinId: Long, val rel: String)

    private data class ResolvedDocument(
        val pin: PinRow,
        val rel: String,
        val file: File,
        val pinRoot: Boolean,
        val displayName: String,
        val directory: Boolean,
    )

    private data class PinRootRow(val documentId: String, val displayName: String, val file: File)

    private enum class TrackedType { FILE, DIRECTORY }

    companion object {
        /** The kept folders alone: what this id meant before the Files app had the whole server. ⚠ Leave given to it then stays leave to those. */
        private const val ACCOUNT_DOCUMENT_PREFIX = "account:"

        /** The kept folders and the server. */
        private const val ROOT_DOCUMENT_PREFIX = "root:"
        private const val SERVER_DOCUMENT_PREFIX = "srv:"
        private const val PARTIAL_PREFIX = ".filex-part-"
        private const val MAX_NAME_BYTES = 255
        private const val ROOT_FLAGS = DocumentsContract.Root.FLAG_SUPPORTS_CREATE or DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_SUMMARY,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_MIME_TYPES,
            DocumentsContract.Root.COLUMN_AVAILABLE_BYTES,
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        internal fun accountDocumentId(accountId: AccountId): String = "$ACCOUNT_DOCUMENT_PREFIX${accountId.value}"

        internal fun rootDocumentId(accountId: AccountId): String = "$ROOT_DOCUMENT_PREFIX${accountId.value}"

        /** Signed out: other apps lose what they were given of the account ([everything]: it was the last one). Its id is not used again (FolderSync.know). */
        internal fun takeBack(context: Context, id: AccountId, pins: Set<Long>, everything: Boolean) {
            val authority = authority(context)
            val documents = listOf(accountDocumentId(id), rootDocumentId(id)) + pins.map { documentId(id, it, "") }
            val uris = if (everything) listOf("content://$authority".toUri())
            else documents.flatMap { listOf(DocumentsContract.buildDocumentUri(authority, it), DocumentsContract.buildTreeDocumentUri(authority, it)) }
            for (uri in uris) context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }

        internal fun documentId(accountId: AccountId, pinId: Long, rel: String): String = "pin:${accountId.value}:$pinId:$rel"

        /** `srv:<account>:Files://Docs/a.pdf` */
        internal fun serverId(accountId: AccountId, path: RemotePath): String = "$SERVER_DOCUMENT_PREFIX${accountId.value}:$path"

        @JvmStatic
        fun authority(context: Context): String = "${context.packageName}.documents"
    }
}
