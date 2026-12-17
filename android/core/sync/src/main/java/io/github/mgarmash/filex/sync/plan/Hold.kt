// Ported from BRF-Tech/filex v0.62.1 backend/internal/filesync/hold.go (MIT).
package io.github.mgarmash.filex.sync.plan

data class HoldResult(val kept: List<Action>, val held: Map<String, String>)

object Hold {
    const val MASS_UPLOAD_THRESHOLD = 100

    fun shouldHold(
        actions: List<Action>,
        remote: Snapshot,
        firstRun: Boolean,
        holding: Boolean,
        filePin: Boolean,
    ): Pair<Boolean, Boolean> {
        if (holding) {
            return true to false
        }
        if (!firstRun || filePin) {
            return false to false
        }
        val uploads = actions.count { it.kind == ActionKind.UPLOAD }
        if (uploads <= MASS_UPLOAD_THRESHOLD) {
            return false to false
        }
        return if (remote.values.any { !it.isDir }) {
            true to true
        } else {
            false to false
        }
    }

    fun holdLocalOnly(actions: List<Action>, base: Baseline): HoldResult {
        val kept = ArrayList<Action>(actions.size)
        val held = LinkedHashMap<String, String>()
        for (action in actions) {
            when (action.kind) {
                ActionKind.UPLOAD, ActionKind.MKDIR_REMOTE -> if (!base.containsKey(action.rel)) {
                    held[action.rel] = action.localSig
                    continue
                }
                ActionKind.CONFLICT -> if (!base.containsKey(action.rel)) {
                    kept += action.copy(hold = true)
                    continue
                }
                else -> Unit
            }
            kept += action
        }
        return HoldResult(kept = kept, held = held)
    }
}
