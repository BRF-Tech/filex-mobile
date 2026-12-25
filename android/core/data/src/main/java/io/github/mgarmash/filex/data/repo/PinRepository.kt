package io.github.mgarmash.filex.data.repo

import androidx.room.withTransaction
import io.github.mgarmash.filex.data.db.BaselineRow
import io.github.mgarmash.filex.data.db.FilexDatabase
import io.github.mgarmash.filex.data.db.PinKind
import io.github.mgarmash.filex.data.db.PinRow
import io.github.mgarmash.filex.data.db.PinStatus
import io.github.mgarmash.filex.data.syncstore.PinRoots
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.model.RemoteEntry
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.local.JvmLocalFs
import io.github.mgarmash.filex.sync.plan.ActionKind
import io.github.mgarmash.filex.sync.plan.BaselineEntry
import io.github.mgarmash.filex.sync.plan.Node
import io.github.mgarmash.filex.sync.plan.PlanOptions
import io.github.mgarmash.filex.sync.plan.Planner
import io.github.mgarmash.filex.sync.plan.Snapshot
import java.io.File
import java.io.IOException
import java.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

enum class Availability { OFFLINE, PARTIAL, SYNCING, ONLINE, ISSUE }

sealed interface PinResult {
    data class Pinned(val pinId: Long, val absorbedPins: Int, val absorbedPinIds: List<Long> = emptyList()) : PinResult
    data class AlreadyPinned(val pinId: Long) : PinResult
    data class CoveredByParent(val parentPinId: Long, val parentPath: String) : PinResult
    data class Error(val message: String) : PinResult
}

sealed interface FavoriteResult {
    data class Favorited(val pinId: Long) : FavoriteResult
    data class AlreadyFavorite(val pinId: Long) : FavoriteResult
    data class Error(val message: String) : FavoriteResult
}

sealed interface UnpinResult {
    data object Removed : UnpinResult
    data object Missing : UnpinResult
    data class NeedsDecision(val uploads: Int, val deletes: Int) : UnpinResult
    data class Error(val message: String) : UnpinResult
}

/** Favorite facade over Room and the offline mirrors under `filesDir/pins`. */
class PinRepository(
    private val filesDir: File,
    private val database: FilexDatabase,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val workDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val pinDao = database.pinDao()
    private val baselineDao = database.baselineDao()
    private val syncIssueDao = database.syncIssueDao()

    /** Adds a lightweight favorite without creating a mirror or scheduling any sync work. */
    suspend fun favorite(accountId: AccountId, entry: RemoteEntry): FavoriteResult = withContext(workDispatcher) {
        val path = entry.path
        val isFile = entry.type == EntryType.FILE
        if (isFile && path.isRoot) {
            return@withContext FavoriteResult.Error("a storage root cannot be favorited as a file")
        }
        val canonical = path.toString()
        pinDao.getByPath(accountId, canonical)?.let { return@withContext FavoriteResult.AlreadyFavorite(it.id) }
        try {
            val pinId = pinDao.insert(
                PinRow(
                    accountId = accountId,
                    remotePath = canonical,
                    kind = if (isFile) PinKind.FILE else PinKind.DIR,
                    offlineEnabled = false,
                    createdAt = clock.millis(),
                    status = PinStatus.IDLE,
                ),
            )
            FavoriteResult.Favorited(pinId)
        } catch (error: Exception) {
            FavoriteResult.Error(error.message ?: error.javaClass.simpleName)
        }
    }

    /** Enables offline sync for a new or existing favorite, preserving the ADR-0003 pin invariants. */
    suspend fun pin(accountId: AccountId, entry: RemoteEntry): PinResult = withContext(workDispatcher) {
        enableOfflineForTarget(accountId, entry.path, entry.type == EntryType.FILE)
    }

    /** Enables offline sync for a favorite already stored in Room. */
    suspend fun enableOffline(accountId: AccountId, pinId: Long): PinResult = withContext(workDispatcher) {
        val row = pinDao.get(accountId, pinId) ?: return@withContext PinResult.Error("favorite does not exist")
        enableOfflineForTarget(accountId, RemotePath.parse(row.remotePath), row.kind == PinKind.FILE)
    }

    private suspend fun enableOfflineForTarget(accountId: AccountId, path: RemotePath, isFile: Boolean): PinResult {
        if (isFile && path.isRoot) {
            return PinResult.Error("a storage root cannot be pinned as a file")
        }
        val canonical = path.toString()
        val exact = pinDao.getByPath(accountId, canonical)
        if (exact?.offlineEnabled == true) {
            return PinResult.AlreadyPinned(exact.id)
        }
        val covering = pinDao.findCovering(accountId, canonical)?.takeIf { row ->
            rowCovers(row.remotePath, row.kind, path)
        }
        if (covering != null) {
            return PinResult.CoveredByParent(covering.id, covering.remotePath)
        }

        val children = if (isFile) emptyList() else pinDao.findInside(accountId, canonical)
        val root = PinRoots.localRoot(filesDir, accountId, path, isFile)
        if (!root.exists() && !root.mkdirs()) {
            return PinResult.Error("cannot create the local offline copy")
        }
        return try {
            val pinId = database.withTransaction {
                val newPinId = exact?.id ?: pinDao.insert(
                    PinRow(
                        accountId = accountId,
                        remotePath = canonical,
                        kind = if (isFile) PinKind.FILE else PinKind.DIR,
                        offlineEnabled = true,
                        createdAt = clock.millis(),
                        status = PinStatus.QUEUED,
                    ),
                )
                if (exact != null) {
                    // A pass that was stopped can write its record after the copy was let go. With
                    // that record the empty new copy would read as "everything deleted here".
                    pinDao.resetOfflineState(accountId, newPinId)
                    baselineDao.deleteForPin(accountId, newPinId)
                    pinDao.setOfflineEnabled(accountId, newPinId, offlineEnabled = true)
                    pinDao.updateStatus(accountId, newPinId, PinStatus.QUEUED, null)
                }
                var knows = false
                for (child in children) {
                    val childPath = RemotePath.parse(child.remotePath)
                    if (recordHolds(accountId, child, childPath)) {
                        val prefix = absorptionPrefix(path, childPath, child.kind)
                        baselineDao.rekey(accountId, child.id, newPinId, prefix)
                        baselineDao.add(foldersOf(prefix).map { rel ->
                            BaselineRow(accountId = accountId, pinId = newPinId, rel = rel, localSig = "dir", remoteSig = "dir", isDir = true)
                        })
                        knows = true
                    } else {
                        baselineDao.deleteForPin(accountId, child.id)
                    }
                    syncIssueDao.deleteForPin(accountId, child.id)
                    pinDao.resetOfflineState(accountId, child.id)
                }
                // The first pass goes on from the children's record: what changed or was deleted
                // on one side since is still known as that.
                if (knows) pinDao.setHasBaseline(accountId, newPinId, true)
                // What waits for the person's answer waits on.
                val holding = children.filter { it.holding }
                if (holding.isNotEmpty()) pinDao.updateHold(accountId, newPinId, holding = true, heldCount = holding.sumOf { it.heldCount })
                newPinId
            }
            PinResult.Pinned(pinId = pinId, absorbedPins = children.size, absorbedPinIds = children.map { it.id })
        } catch (error: Exception) {
            PinResult.Error(error.message ?: error.javaClass.simpleName)
        }
    }

    /** Disables offline sync but keeps the favorite row itself. */
    suspend fun disableOffline(accountId: AccountId, pinId: Long, discardLocalChanges: Boolean): UnpinResult = withContext(workDispatcher) {
        val pin = pinDao.get(accountId, pinId) ?: return@withContext UnpinResult.Missing
        if (!pin.offlineEnabled) return@withContext UnpinResult.Removed
        if (!discardLocalChanges) {
            val changes = try {
                pendingLocalChanges(pin)
            } catch (error: Exception) {
                return@withContext UnpinResult.Error(error.message ?: error.javaClass.simpleName)
            }
            if (changes.uploads > 0 || changes.deletes > 0) {
                return@withContext UnpinResult.NeedsDecision(changes.uploads, changes.deletes)
            }
        }
        if (!deletePinMirror(pin)) {
            return@withContext UnpinResult.Error("could not delete the local offline copy")
        }
        database.withTransaction {
            baselineDao.deleteForPin(pin.accountId, pinId)
            syncIssueDao.deleteForPin(pin.accountId, pinId)
            pinDao.resetOfflineState(pin.accountId, pinId)
        }
        UnpinResult.Removed
    }

    /** Files of an offline copy that the server does not have as they are here; null when that cannot be told. */
    suspend fun unsent(accountId: AccountId, pinId: Long): Int? = withContext(workDispatcher) {
        val pin = pinDao.get(accountId, pinId) ?: return@withContext 0
        try {
            pendingLocalChanges(pin).uploads
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    /** Removes a favorite. Offline-enabled favorites use the same safe mirror-removal flow as unpinning. */
    suspend fun unpin(accountId: AccountId, pinId: Long, discardLocalChanges: Boolean): UnpinResult = withContext(workDispatcher) {
        val pin = pinDao.get(accountId, pinId) ?: return@withContext UnpinResult.Missing
        if (pin.offlineEnabled) {
            if (!discardLocalChanges) {
                val changes = try {
                    pendingLocalChanges(pin)
                } catch (error: Exception) {
                    return@withContext UnpinResult.Error(error.message ?: error.javaClass.simpleName)
                }
                if (changes.uploads > 0 || changes.deletes > 0) {
                    return@withContext UnpinResult.NeedsDecision(changes.uploads, changes.deletes)
                }
            }
            if (!deletePinMirror(pin)) {
                return@withContext UnpinResult.Error("could not delete the local offline copy")
            }
        }
        pinDao.deleteById(pin.accountId, pinId)
        UnpinResult.Removed
    }

    private fun deletePinMirror(pin: PinRow): Boolean {
        val remotePath = RemotePath.parse(pin.remotePath)
        val isFile = pin.kind == PinKind.FILE
        val target = PinRoots.pinnedFile(filesDir, pin.accountId, remotePath, isFile)
        val deleted = if (!target.exists()) {
            true
        } else if (isFile) {
            target.delete()
        } else {
            target.deleteRecursively()
        }
        if (deleted && isFile) removeEmptyParents(target.parentFile, File(File(filesDir, "pins"), pin.accountId.value))
        return deleted
    }

    fun observePins(accountId: AccountId): Flow<List<PinRow>> = pinDao.observeForAccount(accountId)

    fun observeAllPins(): Flow<List<PinRow>> = pinDao.observeAll()

    fun observePin(accountId: AccountId, pinId: Long): Flow<PinRow?> = pinDao.observeById(accountId, pinId)

    suspend fun exactPin(accountId: AccountId, path: String): PinRow? = withContext(workDispatcher) {
        val canonical = runCatching { RemotePath.parse(path).toString() }.getOrDefault(path)
        pinDao.getByPath(accountId, canonical)
    }

    suspend fun coveringPin(accountId: AccountId, path: String): PinRow? = withContext(workDispatcher) {
        val remote = runCatching { RemotePath.parse(path) }.getOrNull() ?: return@withContext null
        pinDao.findCovering(accountId, remote.toString())?.takeIf { row ->
            rowCovers(row.remotePath, row.kind, remote)
        }
    }

    suspend fun localFile(accountId: AccountId, path: String): File? = withContext(workDispatcher) {
        val remote = runCatching { RemotePath.parse(path) }.getOrNull() ?: return@withContext null
        val pin = coveringPin(accountId, path) ?: return@withContext null
        val rel = relativeToPin(RemotePath.parse(pin.remotePath), pin.kind, remote) ?: return@withContext null
        val root = PinRoots.localRoot(filesDir, pin.accountId, RemotePath.parse(pin.remotePath), pin.kind == PinKind.FILE)
        val file = JvmLocalFs(root).file(rel)
        file.takeIf { it.isFile }
    }

    suspend fun markQueued(accountId: AccountId, pinId: Long) = withContext(workDispatcher) {
        pinDao.updateStatus(accountId, pinId, PinStatus.QUEUED, null)
    }

    suspend fun clearHold(accountId: AccountId, pinId: Long) = withContext(workDispatcher) {
        pinDao.updateHold(accountId, pinId, holding = false, heldCount = 0)
    }

    suspend fun recomputeLocalBytes(accountId: AccountId, pinId: Long): Long = withContext(workDispatcher) {
        val pin = pinDao.get(accountId, pinId) ?: return@withContext 0L
        val bytes = computeLocalBytes(filesDir, pin.accountId, RemotePath.parse(pin.remotePath), pin.kind == PinKind.FILE)
        pinDao.updateLocalBytes(accountId, pinId, bytes)
        bytes
    }


    /** Availability for a caller that already has the current pin snapshot. */
    suspend fun availabilityFor(accountId: AccountId, path: String, pins: List<PinRow>): Availability = withContext(workDispatcher) {
        val remote = runCatching { RemotePath.parse(path) }.getOrNull() ?: return@withContext Availability.ONLINE
        computeAvailability(remote, pins)
    }

    /** Direct local children of a folder inside a pin, including not-yet-uploaded local files. */
    suspend fun localChildren(accountId: AccountId, path: String): List<RemoteEntry>? = withContext(workDispatcher) {
        val remote = runCatching { RemotePath.parse(path) }.getOrNull() ?: return@withContext null
        val pin = coveringPin(accountId, path) ?: return@withContext null
        val pinPath = RemotePath.parse(pin.remotePath)
        val rel = relativeToPin(pinPath, pin.kind, remote) ?: return@withContext null
        if (pin.kind == PinKind.FILE) return@withContext null
        val root = PinRoots.localRoot(filesDir, pin.accountId, pinPath, isFile = false)
        val dir = if (rel.isEmpty()) root else JvmLocalFs(root).file(rel)
        if (!dir.isDirectory) return@withContext null
        dir.listFiles()?.sortedBy { it.name.lowercase() }?.map { file ->
            val childRel = if (remote.rel.isEmpty()) file.name else remote.rel + "/" + file.name
            RemoteEntry(
                path = RemotePath(remote.storage, childRel),
                type = if (file.isDirectory) EntryType.DIR else EntryType.FILE,
                size = if (file.isFile) file.length() else 0L,
                lastModified = file.lastModified(),
                nodeId = 0L,
                mimeType = null,
                thumbUrl = null,
            )
        }
    }

    fun availability(accountId: AccountId, path: String): Flow<Availability> {
        val remote = runCatching { RemotePath.parse(path) }.getOrNull() ?: return flowOf(Availability.ONLINE)
        return pinDao.observeForAccount(accountId)
            .map { pins -> computeAvailability(remote, pins) }
            .flowOn(workDispatcher)
    }

    private suspend fun computeAvailability(path: RemotePath, pins: List<PinRow>): Availability {
        val offlinePins = pins.filter { it.offlineEnabled }
        val covering = offlinePins
            .filter { rowCovers(it.remotePath, it.kind, path) }
            .maxByOrNull { it.remotePath.length }
        val descendants = offlinePins.filter { row ->
            row.id != covering?.id && pinIsInside(RemotePath.parse(row.remotePath), path)
        }
        val relevant = (listOfNotNull(covering) + descendants).distinctBy { it.id }
        if (relevant.isEmpty()) return Availability.ONLINE

        if (relevant.any { it.status == PinStatus.QUEUED || it.status == PinStatus.SYNCING }) {
            return Availability.SYNCING
        }
        if (relevant.any {
                it.status == PinStatus.ERROR || it.status == PinStatus.REMOTE_MISSING ||
                    it.status == PinStatus.LOCAL_MISSING || it.status == PinStatus.AUTH_REQUIRED ||
                    it.status == PinStatus.HOLDING
            }
        ) {
            return Availability.ISSUE
        }

        val coveringRel = covering?.let { relativeToPin(RemotePath.parse(it.remotePath), it.kind, path) }
        for (pin in relevant) {
            val issues = syncIssueDao.loadForPin(pin.accountId, pin.id)
            val touches = issues.any { issue ->
                when {
                    issue.rel.isEmpty() -> true
                    covering == null -> true
                    pin.id != covering.id -> true
                    coveringRel == null -> false
                    coveringRel.isEmpty() -> true
                    else -> issue.rel == coveringRel || issue.rel.startsWith("$coveringRel/") ||
                        coveringRel.startsWith("${issue.rel}/")
                }
            }
            if (touches) return Availability.ISSUE
        }

        if (covering == null) return Availability.PARTIAL
        return availabilityInsidePin(covering, coveringRel.orEmpty())
    }

    private suspend fun availabilityInsidePin(pin: PinRow, itemRel: String): Availability {
        val pinPath = RemotePath.parse(pin.remotePath)
        val isFilePin = pin.kind == PinKind.FILE
        val root = PinRoots.localRoot(filesDir, pin.accountId, pinPath, isFilePin)
        val local = JvmLocalFs(root)
        val rows = baselineDao.loadSubtree(pin.accountId, pin.id, itemRel)

        fun matches(row: io.github.mgarmash.filex.data.db.BaselineRow): Boolean =
            row.localSig.isNotEmpty() && local.signature(row.rel) == row.localSig

        val exact = rows.firstOrNull { it.rel == itemRel }
        if (exact != null && !exact.isDir) {
            return when {
                matches(exact) -> Availability.OFFLINE
                pin.hasBaseline -> Availability.ISSUE
                else -> Availability.ONLINE
            }
        }
        if (rows.isEmpty()) {
            return if (itemRel.isEmpty() && pin.hasBaseline && local.exists()) {
                Availability.OFFLINE
            } else {
                Availability.ONLINE
            }
        }

        val expected = rows.filter { it.localSig.isNotEmpty() }
        val matched = expected.count(::matches)
        return when {
            expected.isNotEmpty() && matched == expected.size -> Availability.OFFLINE
            matched > 0 -> Availability.PARTIAL
            pin.hasBaseline -> Availability.ISSUE
            else -> Availability.ONLINE
        }
    }

    private data class PendingLocalChanges(val uploads: Int, val deletes: Int)

    private suspend fun pendingLocalChanges(pin: PinRow): PendingLocalChanges {
        val pinPath = RemotePath.parse(pin.remotePath)
        val isFile = pin.kind == PinKind.FILE
        val root = PinRoots.localRoot(filesDir, pin.accountId, pinPath, isFile)
        val localFs = JvmLocalFs(root)
        val local = localSnapshot(localFs, pinPath, isFile)
        val rows = baselineDao.load(pin.accountId, pin.id)
        val baseline = rows.associate { row ->
            row.rel to BaselineEntry(local = row.localSig, remote = row.remoteSig, isDir = row.isDir)
        }
        val remote = rows.mapNotNull { row ->
            remoteNode(row.rel, row.remoteSig, row.isDir)?.let { row.rel to it }
        }.toMap()
        val actions = Planner.plan(
            local = local,
            remote = remote,
            base = baseline,
            opts = PlanOptions(firstRun = !pin.hasBaseline, now = null),
        )
        return PendingLocalChanges(
            uploads = actions.count { it.kind == ActionKind.UPLOAD || it.kind == ActionKind.MKDIR_REMOTE },
            deletes = actions.count { it.kind == ActionKind.DELETE_REMOTE },
        )
    }

    private fun localSnapshot(localFs: JvmLocalFs, pinPath: RemotePath, isFile: Boolean): Snapshot {
        if (!isFile) return localFs.walk()
        val name = pinPath.name
        return when (val signature = localFs.signature(name)) {
            "", "dir" -> emptyMap()
            else -> {
                val file = localFs.file(name)
                mapOf(name to Node(rel = name, isDir = false, size = file.length(), modMillis = file.lastModified()))
            }
        }
    }

    private fun remoteNode(rel: String, signature: String, isDir: Boolean): Node? {
        if (signature.isEmpty()) return null
        if (isDir) return Node(rel = rel, isDir = true, size = 0L, modMillis = 0L)
        val separator = signature.indexOf(':')
        if (separator <= 0) return null
        val size = signature.substring(0, separator).toLongOrNull() ?: return null
        val modified = signature.substring(separator + 1).toLongOrNull() ?: return null
        return Node(rel = rel, isDir = false, size = size, modMillis = modified)
    }

    /**
     * Whether what [child] last agreed with the server can decide about its files inside a new parent.
     * ⚠ Not when its copy here, or its folder on the server, is gone as a whole: on its own it stops
     * then and touches nothing, but the parent would read it as a deletion.
     */
    private fun recordHolds(accountId: AccountId, child: PinRow, childPath: RemotePath): Boolean =
        child.hasBaseline && child.status != PinStatus.REMOTE_MISSING &&
            PinRoots.localRoot(filesDir, accountId, childPath, child.kind == PinKind.FILE).isDirectory

    /** `a/b/c` is in `a`, `a/b` and `a/b/c`. */
    private fun foldersOf(prefix: String): List<String> =
        if (prefix.isEmpty()) emptyList()
        else prefix.split('/').runningReduce { path, name -> "$path/$name" }

    private fun absorptionPrefix(parent: RemotePath, child: RemotePath, childKind: PinKind): String {
        require(parent.storage == child.storage) { "cannot absorb a pin from another storage" }
        val relative = when {
            parent.rel.isEmpty() -> child.rel
            child.rel.startsWith(parent.rel + "/") -> child.rel.substring(parent.rel.length + 1)
            else -> throw IOException("child pin is not inside the new parent pin")
        }
        return if (childKind == PinKind.FILE) relative.substringBeforeLast('/', "") else relative
    }

    private fun removeEmptyParents(start: File?, stop: File) {
        val stopCanonical = stop.canonicalFile
        var current = start ?: return
        while (current.canonicalFile != stopCanonical && current.canonicalFile.path.startsWith(stopCanonical.path + File.separator)) {
            if (!current.delete()) return
            current = current.parentFile ?: return
        }
    }

    companion object {
        fun rowCovers(pinPath: String, kind: PinKind, path: RemotePath): Boolean =
            covers(RemotePath.parse(pinPath), kind, path)

        fun covers(pinPath: RemotePath, kind: PinKind, path: RemotePath): Boolean {
            if (pinPath.storage != path.storage) return false
            if (kind == PinKind.FILE) return pinPath.rel == path.rel
            if (pinPath.isRoot) return true
            return path.rel == pinPath.rel || path.rel.startsWith(pinPath.rel + "/")
        }

        fun pinIsInside(pinPath: RemotePath, folder: RemotePath): Boolean {
            if (pinPath.storage != folder.storage || pinPath.rel == folder.rel) return false
            return folder.isRoot || pinPath.rel.startsWith(folder.rel + "/")
        }

        fun relativeToPin(pinPath: RemotePath, kind: PinKind, path: RemotePath): String? {
            if (!covers(pinPath, kind, path)) return null
            if (kind == PinKind.FILE) return pinPath.name
            if (pinPath.isRoot) return path.rel
            if (path.rel == pinPath.rel) return ""
            return path.rel.substring(pinPath.rel.length + 1)
        }

        fun computeLocalBytes(filesDir: File, accountId: AccountId, remotePath: RemotePath, isFile: Boolean): Long {
            val target = PinRoots.pinnedFile(filesDir, accountId, remotePath, isFile)
            if (!target.exists()) return 0L
            if (target.isFile) return target.length()
            return target.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
    }
}
