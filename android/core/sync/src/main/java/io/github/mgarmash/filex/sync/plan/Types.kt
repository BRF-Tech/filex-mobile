// Ported from BRF-Tech/filex v0.62.1 backend/internal/filesync/plan.go (MIT).
package io.github.mgarmash.filex.sync.plan

import java.time.ZonedDateTime

data class Node(val rel: String, val isDir: Boolean, val size: Long, val modMillis: Long) {
    val signature: String
        get() = if (isDir) "dir" else "$size:$modMillis"
}

typealias Snapshot = Map<String, Node>

data class BaselineEntry(val local: String, val remote: String, val isDir: Boolean)

typealias Baseline = Map<String, BaselineEntry>

enum class ActionKind { UPLOAD, DOWNLOAD, MKDIR_REMOTE, MKDIR_LOCAL, DELETE_LOCAL, DELETE_REMOTE, CONFLICT }

data class Action(
    val kind: ActionKind,
    val rel: String,
    val reason: String,
    val conflictName: String? = null,
    val remoteMod: Long = 0,
    val remoteSize: Long = 0,
    val mixed: Boolean = false,
    val hold: Boolean = false,
    val localSig: String = "",
    val remoteSig: String = "",
)

data class PlanOptions(val firstRun: Boolean, val now: ZonedDateTime?)
