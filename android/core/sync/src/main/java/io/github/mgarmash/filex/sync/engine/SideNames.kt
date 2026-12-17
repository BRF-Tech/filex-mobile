// Ported from BRF-Tech/filex v0.62.1 backend/internal/filesync/engine.go (MIT).
package io.github.mgarmash.filex.sync.engine

import io.github.mgarmash.filex.sync.plan.Snapshot
import java.io.File
import java.io.IOException

private const val MAX_NAME_BYTES = 255
private const val MAX_SIDE_NAMES = 10_000

private val conflictMarkerAtEnd = Regex(
    "(?:\\s*\\((?:server|local) copy(?: \\d{4}-\\d{2}-\\d{2} \\d{2}-\\d{2})?\\)(?: \\(\\d+\\))?)+\\z",
)

internal fun freeSideName(localDir: File, relDir: String, name: String, remote: Snapshot): String {
    val ext = goPathExt(name)
    var stem = name.removeSuffix(ext)
    var marker = ""
    val match = conflictMarkerAtEnd.find(stem)
    if (match != null) {
        marker = match.value
        stem = stem.substring(0, match.range.first)
    }
    for (index in 1..MAX_SIDE_NAMES) {
        val tail = if (index == 1) marker + ext else "$marker ($index)$ext"
        val candidate = fitName(stem, tail)
        if (File(localDir, candidate).exists()) continue
        val rel = if (relDir.isEmpty()) candidate else "$relDir/$candidate"
        if (remote.containsKey(rel)) continue
        return candidate
    }
    throw IOException("no free name for the server's copy of $name after $MAX_SIDE_NAMES tries")
}

internal fun fitName(stem: String, tail: String): String {
    var out = stem
    while ((out + tail).toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES && out.isNotEmpty()) {
        val previous = out.offsetByCodePoints(out.length, -1)
        out = out.substring(0, previous)
    }
    return out + tail
}

internal fun goPathExt(name: String): String {
    val index = name.lastIndexOf('.')
    return if (index < 0) "" else name.substring(index)
}
