// Ported from BRF-Tech/filex v0.62.1 backend/internal/filesync/plan.go (MIT).
package io.github.mgarmash.filex.sync.plan

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

object Planner {
    fun plan(local: Snapshot, remote: Snapshot, base: Baseline, opts: PlanOptions): List<Action> {
        val out = mutableListOf<Action>()

        val rels = (local.keys + remote.keys + base.keys).toSet().sortedWith(
            compareBy<String> { depth(it) }.thenComparator(::goStringCompare),
        )

        for (rel in rels) {
            val l = local[rel]
            val r = remote[rel]
            val b = base[rel]
            val hasL = l != null
            val hasR = r != null
            val hasB = b != null

            when {
                hasL && l.isDir && !hasR -> {
                    if (hasB && !opts.firstRun) {
                        out += Action(
                            kind = ActionKind.DELETE_LOCAL,
                            rel = rel,
                            reason = "folder removed on the server",
                        )
                    } else {
                        out += Action(kind = ActionKind.MKDIR_REMOTE, rel = rel, reason = "new folder")
                    }
                    continue
                }

                hasR && r.isDir && !hasL -> {
                    if (hasB && !opts.firstRun) {
                        out += Action(
                            kind = ActionKind.DELETE_REMOTE,
                            rel = rel,
                            reason = "folder removed locally",
                        )
                    } else {
                        out += Action(kind = ActionKind.MKDIR_LOCAL, rel = rel, reason = "new folder on the server")
                    }
                    continue
                }

                hasL && hasR && l.isDir && r.isDir -> continue

                hasL && hasR && l.isDir != r.isDir -> {
                    out += Action(
                        kind = ActionKind.CONFLICT,
                        rel = rel,
                        reason = "one side has a folder where the other has a file",
                        conflictName = conflictName(rel, opts.now),
                        mixed = true,
                    )
                    continue
                }

                hasL && hasR -> {
                    val localNode = l
                    val remoteNode = r
                    if (!hasB && nearlySameFile(localNode, remoteNode)) {
                        continue
                    }
                    val lChanged = !hasB || b.local != localNode.signature
                    val rChanged = !hasB || b.remote != remoteNode.signature
                    when {
                        !lChanged && !rChanged -> Unit
                        lChanged && !rChanged -> out += Action(
                            kind = ActionKind.UPLOAD,
                            rel = rel,
                            reason = "changed locally",
                        )
                        !lChanged && rChanged -> out += Action(
                            kind = ActionKind.DOWNLOAD,
                            rel = rel,
                            reason = "changed on the server",
                            remoteMod = remoteNode.modMillis,
                            remoteSize = remoteNode.size,
                        )
                        else -> out += Action(
                            kind = ActionKind.CONFLICT,
                            rel = rel,
                            reason = "changed in both places",
                            conflictName = conflictName(rel, opts.now),
                            remoteMod = remoteNode.modMillis,
                            remoteSize = remoteNode.size,
                        )
                    }
                }

                hasL && !hasR -> {
                    val localNode = l
                    when {
                        !hasB -> out += Action(kind = ActionKind.UPLOAD, rel = rel, reason = "new file")
                        opts.firstRun -> out += Action(
                            kind = ActionKind.UPLOAD,
                            rel = rel,
                            reason = "first run - nothing is deleted",
                        )
                        b.local != localNode.signature -> out += Action(
                            kind = ActionKind.UPLOAD,
                            rel = rel,
                            reason = "deleted on the server but edited here - kept",
                        )
                        else -> out += Action(
                            kind = ActionKind.DELETE_LOCAL,
                            rel = rel,
                            reason = "deleted on the server",
                        )
                    }
                }

                !hasL && hasR -> {
                    val remoteNode = r
                    when {
                        !hasB -> out += Action(
                            kind = ActionKind.DOWNLOAD,
                            rel = rel,
                            reason = "new file on the server",
                            remoteMod = remoteNode.modMillis,
                            remoteSize = remoteNode.size,
                        )
                        opts.firstRun -> out += Action(
                            kind = ActionKind.DOWNLOAD,
                            rel = rel,
                            reason = "first run - nothing is deleted",
                            remoteMod = remoteNode.modMillis,
                            remoteSize = remoteNode.size,
                        )
                        b.remote != remoteNode.signature -> out += Action(
                            kind = ActionKind.DOWNLOAD,
                            rel = rel,
                            reason = "deleted here but edited on the server - kept",
                            remoteMod = remoteNode.modMillis,
                            remoteSize = remoteNode.size,
                        )
                        else -> out += Action(
                            kind = ActionKind.DELETE_REMOTE,
                            rel = rel,
                            reason = "deleted locally",
                        )
                    }
                }

                else -> Unit
            }
        }

        val signed = out.map { action ->
            action.copy(
                localSig = local[action.rel]?.signature.orEmpty(),
                remoteSig = remote[action.rel]?.signature.orEmpty(),
            )
        }

        return signed.sortedWith { a, b ->
            val aDelete = isDelete(a.kind)
            val bDelete = isDelete(b.kind)
            when {
                aDelete != bDelete -> if (aDelete) 1 else -1
                !aDelete -> 0
                else -> depth(b.rel) - depth(a.rel)
            }
        }
    }
}

fun nearlySameFile(l: Node, r: Node): Boolean {
    if (l.isDir || r.isDir || l.size != r.size) {
        return false
    }
    return kotlin.math.abs(l.modMillis - r.modMillis) <= 2000
}

fun conflictName(rel: String, now: ZonedDateTime?): String {
    val base = goPathBase(rel)
    val ext = goPathExt(base)
    var stem = base.removeSuffix(ext)
    val clean = conflictMarkers.replace(stem, "")
    if (clean.isNotEmpty()) {
        stem = clean
    }
    return if (now == null) {
        "$stem (server copy)$ext"
    } else {
        "$stem (server copy ${now.format(conflictTimeFormat)})$ext"
    }
}

fun nextBaseline(local: Snapshot, remote: Snapshot): Baseline {
    val out = LinkedHashMap<String, BaselineEntry>(local.size)
    for ((rel, l) in local) {
        val r = remote[rel]
        if (r == null || r.isDir != l.isDir) {
            continue
        }
        out[rel] = BaselineEntry(local = l.signature, remote = r.signature, isDir = l.isDir)
    }
    return out
}

internal fun isDelete(kind: ActionKind): Boolean =
    kind == ActionKind.DELETE_LOCAL || kind == ActionKind.DELETE_REMOTE

private fun depth(rel: String): Int = rel.count { it == '/' }

private val conflictMarkers = Regex(
    "(?:\\s*\\((?:server|local) copy(?: \\d{4}-\\d{2}-\\d{2} \\d{2}-\\d{2})?\\)(?: \\(\\d+\\))?)+\\z",
)

private val conflictTimeFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm", Locale.ROOT)

private fun goPathBase(path: String): String {
    if (path.isEmpty()) {
        return "."
    }
    val withoutTrailingSlashes = path.trimEnd('/')
    if (withoutTrailingSlashes.isEmpty()) {
        return "/"
    }
    return withoutTrailingSlashes.substringAfterLast('/')
}

private fun goPathExt(base: String): String {
    val index = base.lastIndexOf('.')
    return if (index < 0) "" else base.substring(index)
}

private fun goStringCompare(a: String, b: String): Int {
    val aBytes = a.toByteArray(Charsets.UTF_8)
    val bBytes = b.toByteArray(Charsets.UTF_8)
    val common = minOf(aBytes.size, bBytes.size)
    for (i in 0 until common) {
        val av = aBytes[i].toInt() and 0xff
        val bv = bBytes[i].toInt() and 0xff
        if (av != bv) {
            return av - bv
        }
    }
    return aBytes.size - bBytes.size
}
