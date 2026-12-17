package io.github.mgarmash.filex.data.syncstore

import io.github.mgarmash.filex.api.FilexApi
import io.github.mgarmash.filex.api.Listing
import io.github.mgarmash.filex.api.NotFoundException
import io.github.mgarmash.filex.api.UnauthorizedException
import io.github.mgarmash.filex.api.upload.UploadBookmarkStore
import io.github.mgarmash.filex.api.upload.Uploader
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.model.RemoteEntry
import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.AuthFailure
import io.github.mgarmash.filex.sync.ChangesAnswer
import io.github.mgarmash.filex.sync.PreconditionFailed
import io.github.mgarmash.filex.sync.RemoteFs
import io.github.mgarmash.filex.sync.RemoteRootMissing
import io.github.mgarmash.filex.sync.RemoteUnavailable
import io.github.mgarmash.filex.sync.plan.Node
import io.github.mgarmash.filex.sync.plan.Snapshot
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** [RemoteFs] backed by the filex REST API and the resumable [Uploader]. */
class ApiRemoteFs(
    private val api: FilexApi,
    private val uploader: Uploader,
    private val bookmarks: UploadBookmarkStore,
) : RemoteFs {
    override suspend fun walk(root: RemotePath, concurrency: Int, progress: (dirs: Int, items: Int) -> Unit): Snapshot {
        require(concurrency > 0) { "walk concurrency must be positive" }
        when (val rootListing = listRoot(root)) {
            is RootListing.File -> {
                progress(1, 1)
                val node = rootListing.node
                return mapOf(node.rel to node)
            }
            is RootListing.Folder -> {
                val out = LinkedHashMap<String, Node>()
                var dirs = 0
                var level = mutableListOf<QueuedDir>()
                dirs++
                level += mergeListing(root, "", rootListing.listing, out)
                progress(dirs, out.size)

                while (level.isNotEmpty()) {
                    val listings = listLevel(level, concurrency)
                    val next = mutableListOf<QueuedDir>()
                    for ((dir, listing) in listings) {
                        dirs++
                        next += mergeListing(dir.path, dir.rel, listing, out)
                        progress(dirs, out.size)
                    }
                    level = next
                }
                return out
            }
        }
    }

    override suspend fun changes(root: RemotePath, since: String?): ChangesAnswer =
        try {
            when (val answer = api.changes(root, since)) {
                is io.github.mgarmash.filex.api.ChangesResult.Changed -> ChangesAnswer.Changed(answer.cursor)
                is io.github.mgarmash.filex.api.ChangesResult.Unchanged -> ChangesAnswer.Unchanged(answer.cursor)
                io.github.mgarmash.filex.api.ChangesResult.Unsupported -> ChangesAnswer.Unsupported
            }
        } catch (error: UnauthorizedException) {
            throw authFailure(error)
        }

    override suspend fun mkdir(path: RemotePath) {
        try {
            api.mkdir(path)
        } catch (error: UnauthorizedException) {
            throw authFailure(error)
        }
    }

    override suspend fun delete(path: RemotePath) {
        try {
            api.delete(path)
        } catch (error: UnauthorizedException) {
            throw authFailure(error)
        }
    }

    override suspend fun download(path: RemotePath, size: Long, dest: File, resumeFrom: Long, progress: (Long) -> Unit) {
        require(resumeFrom >= 0) { "resume offset must not be negative" }
        if (resumeFrom > 0 && (!dest.isFile || dest.length() != resumeFrom)) {
            throw IOException("$dest contains ${dest.length()} bytes, not the resume offset $resumeFrom")
        }
        try {
            api.download(path, size, resumeFrom) { input ->
                FileOutputStream(dest, resumeFrom > 0).use { output ->
                    val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                    var total = resumeFrom
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        total += read
                        progress(total)
                    }
                    output.fd.sync()
                }
            }
        } catch (error: UnauthorizedException) {
            throw authFailure(error)
        }
    }

    override suspend fun upload(local: File, path: RemotePath, expect: String, progress: (Long) -> Unit): Node? {
        require(!path.isRoot) { "upload needs a file path, not a storage root" }
        try {
            val result = uploader.upload(
                dir = path.parent(),
                name = path.name,
                file = local,
                expect = expect,
                bookmarks = bookmarks,
                progress = progress,
            )
            return result.entry?.toNode()
        } catch (error: UnauthorizedException) {
            throw authFailure(error)
        } catch (error: io.github.mgarmash.filex.api.PreconditionFailedException) {
            throw PreconditionFailed(error.message ?: "the file changed on the server since it was listed")
        }
    }

    override suspend fun list(dir: RemotePath): Snapshot =
        try {
            api.list(dir).entries.mapNotNull { entry ->
                val name = entry.path.name.takeUnless { it.isEmpty() } ?: return@mapNotNull null
                name to entry.toNode(rel = name)
            }.toMap()
        } catch (error: UnauthorizedException) {
            throw authFailure(error)
        } catch (error: NotFoundException) {
            throw RemoteRootMissing(error.message ?: "$dir is missing on the server", error)
        }

    private suspend fun listLevel(level: List<QueuedDir>, concurrency: Int): List<Pair<QueuedDir, Listing>> =
        coroutineScope {
            val semaphore = Semaphore(concurrency)
            val outcomes = level.map { dir ->
                async {
                    semaphore.withPermit {
                        try {
                            LevelListing(dir, listing = listForWalk(dir.path))
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            LevelListing(dir, error = error)
                        }
                    }
                }
            }.awaitAll()
            outcomes.firstNotNullOfOrNull { it.error }?.let { throw it }
            outcomes.map { it.dir to requireNotNull(it.listing) }
        }

    private suspend fun listForWalk(path: RemotePath): Listing =
        try {
            api.list(path)
        } catch (error: CancellationException) {
            throw error
        } catch (error: UnauthorizedException) {
            throw authFailure(error)
        } catch (error: Exception) {
            throw RemoteUnavailable(error)
        }

    private suspend fun listRoot(root: RemotePath): RootListing {
        val direct = try {
            api.list(root)
        } catch (error: CancellationException) {
            throw error
        } catch (error: UnauthorizedException) {
            throw authFailure(error)
        } catch (error: NotFoundException) {
            return listFilePinRoot(root, error)
        } catch (error: Exception) {
            throw RemoteUnavailable(error)
        }
        return RootListing.Folder(direct)
    }

    private suspend fun listFilePinRoot(root: RemotePath, missing: NotFoundException): RootListing {
        if (root.isRoot || root.name.isEmpty()) {
            throw RemoteRootMissing(missing.message ?: "$root is missing on the server", missing)
        }
        val parentListing = try {
            api.list(root.parent())
        } catch (error: CancellationException) {
            throw error
        } catch (error: UnauthorizedException) {
            throw authFailure(error)
        } catch (error: NotFoundException) {
            throw RemoteRootMissing(error.message ?: "${root.parent()} is missing on the server", error)
        } catch (error: Exception) {
            throw RemoteUnavailable(error)
        }
        val entry = parentListing.entries.firstOrNull { it.path.name == root.name }
            ?: throw RemoteRootMissing(missing.message ?: "$root is missing on the server", missing)
        if (entry.type == EntryType.DIR) {
            val retried = try {
                api.list(root)
            } catch (error: CancellationException) {
                throw error
            } catch (error: UnauthorizedException) {
                throw authFailure(error)
            } catch (error: NotFoundException) {
                throw RemoteRootMissing(error.message ?: "$root is missing on the server", error)
            } catch (error: Exception) {
                throw RemoteUnavailable(error)
            }
            return RootListing.Folder(retried)
        }
        return RootListing.File(entry.toNode(rel = root.name))
    }

    private fun mergeListing(
        root: RemotePath,
        relDir: String,
        listing: Listing,
        out: MutableMap<String, Node>,
    ): List<QueuedDir> {
        val dirs = mutableListOf<QueuedDir>()
        for (entry in listing.entries) {
            val name = entry.path.name.takeUnless { it.isEmpty() } ?: continue
            val rel = if (relDir.isEmpty()) name else "$relDir/$name"
            val node = entry.toNode(rel)
            out[rel] = node
            if (node.isDir) {
                dirs += QueuedDir(rel, remoteChild(root, rel))
            }
        }
        return dirs
    }

    private fun remoteChild(root: RemotePath, rel: String): RemotePath {
        var out = root
        for (segment in rel.split('/')) {
            out = out.child(segment)
        }
        return out
    }

    private fun RemoteEntry.toNode(rel: String = path.name): Node =
        if (type == EntryType.DIR) {
            Node(rel = rel, isDir = true, size = 0, modMillis = 0)
        } else {
            Node(rel = rel, isDir = false, size = size, modMillis = lastModified)
        }

    private fun authFailure(error: UnauthorizedException): AuthFailure =
        AuthFailure(error.message ?: "authentication failed", error)

    private data class QueuedDir(val rel: String, val path: RemotePath)

    private data class LevelListing(val dir: QueuedDir, val listing: Listing? = null, val error: Exception? = null)

    private sealed interface RootListing {
        data class Folder(val listing: Listing) : RootListing
        data class File(val node: Node) : RootListing
    }

    private companion object {
        const val DOWNLOAD_BUFFER_SIZE = 64 * 1024
    }
}
