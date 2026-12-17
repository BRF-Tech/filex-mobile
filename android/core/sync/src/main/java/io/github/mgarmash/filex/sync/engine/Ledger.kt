// Ported from BRF-Tech/filex v0.62.1 backend/internal/filesync/ledger.go (MIT).
package io.github.mgarmash.filex.sync.engine

import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.SyncStateStore
import io.github.mgarmash.filex.sync.plan.Action
import io.github.mgarmash.filex.sync.plan.Baseline
import io.github.mgarmash.filex.sync.plan.BaselineEntry
import io.github.mgarmash.filex.sync.plan.Snapshot
import io.github.mgarmash.filex.sync.plan.nearlySameFile
import java.time.Clock

internal data class Outcome(
    val row: BaselineEntry? = null,
    val drop: Boolean = false,
    val pending: String = "",
    val identical: Boolean = false,
    val held: Boolean = false,
    val side: SideOutcome? = null,
    val onError: BaselineEntry? = null,
)

internal data class SideOutcome(
    val rel: String,
    val localSig: String,
    val uploaded: Boolean = false,
    val row: BaselineEntry? = null,
)

internal class Ledger(
    private val pinId: Long,
    private val store: SyncStateStore,
    initial: Baseline,
    private val remotePathFor: (String) -> RemotePath,
    private val listRemote: suspend (RemotePath) -> Snapshot,
    private val clock: Clock,
    private val checkpointEvery: Int = DEFAULT_CHECKPOINT_EVERY,
    private val checkpointIntervalMillis: Long = CHECKPOINT_INTERVAL_MILLIS,
) {
    private val rows = LinkedHashMap(initial)
    private val pending = LinkedHashMap<String, String>()
    private var dirty = 0
    private var last = clock.millis()

    val baseline: Baseline
        get() = rows.toMap()

    fun settle(action: Action, outcome: Outcome) {
        when {
            outcome.drop -> {
                rows.remove(action.rel)
                pending.remove(action.rel)
            }
            outcome.row != null -> {
                rows[action.rel] = outcome.row
                pending.remove(action.rel)
            }
            outcome.pending.isNotEmpty() -> pending[action.rel] = outcome.pending
            else -> return
        }
        dirty++
    }

    fun settleSide(side: SideOutcome) {
        when {
            !side.uploaded -> return
            side.row != null -> {
                rows[side.rel] = side.row
                pending.remove(side.rel)
            }
            else -> pending[side.rel] = side.localSig
        }
        dirty++
    }

    fun settleRow(rel: String, row: BaselineEntry) {
        rows[rel] = row
        pending.remove(rel)
        dirty++
    }

    fun keepInStep(local: Snapshot, remote: Snapshot, base: Baseline, acted: Set<String>) {
        fun visit(rel: String) {
            if (rel in acted) return
            val localNode = local[rel]
            val remoteNode = remote[rel]
            val hasLocal = localNode != null
            val hasRemote = remoteNode != null
            val hasBase = base.containsKey(rel)
            when {
                !hasLocal && !hasRemote -> if (hasBase) rows.remove(rel)
                hasBase -> Unit
                hasLocal && hasRemote && localNode.isDir && remoteNode.isDir ->
                    rows[rel] = BaselineEntry(local = "dir", remote = "dir", isDir = true)
                hasLocal && hasRemote && nearlySameFile(localNode, remoteNode) ->
                    rows[rel] = BaselineEntry(local = localNode.signature, remote = remoteNode.signature, isDir = false)
            }
        }
        for (rel in (local.keys + remote.keys + base.keys).toSet().sorted()) {
            visit(rel)
        }
    }

    fun due(): Boolean =
        dirty >= checkpointEvery || (dirty > 0 && clock.millis() - last >= checkpointIntervalMillis)

    suspend fun checkpoint() {
        resolvePending()
        save()
        dirty = 0
        last = clock.millis()
    }

    suspend fun resolvePending() {
        if (pending.isEmpty()) return
        val byDir = pending.keys.groupBy { parentRel(it) }
        for ((dir, rels) in byDir.toSortedMap()) {
            val listing = try {
                listRemote(remotePathFor(dir))
            } catch (_: Exception) {
                continue
            }
            for (rel in rels.sorted()) {
                val node = listing[rel.substringAfterLast('/')] ?: continue
                if (node.isDir) continue
                val localSig = pending[rel] ?: continue
                rows[rel] = BaselineEntry(local = localSig, remote = node.signature, isDir = false)
                pending.remove(rel)
            }
        }
    }

    suspend fun save() {
        store.saveBaseline(pinId, rows.toMap())
    }

    companion object {
        const val DEFAULT_CHECKPOINT_EVERY = 50
        const val CHECKPOINT_INTERVAL_MILLIS = 15_000L
    }
}

internal fun parentRel(rel: String): String = rel.substringBeforeLast('/', "")
