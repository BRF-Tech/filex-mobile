package io.github.mgarmash.filex.sync.fake

import io.github.mgarmash.filex.sync.PinSyncState
import io.github.mgarmash.filex.sync.SyncIssue
import io.github.mgarmash.filex.sync.SyncStateStore
import io.github.mgarmash.filex.sync.plan.Baseline

class InMemoryStateStore : SyncStateStore {
    private val lock = Any()
    private val baselines = HashMap<Long, Baseline>()
    private val pinStates = HashMap<Long, PinSyncState>()
    private val issues = HashMap<Long, List<SyncIssue>>()

    var baselineSaveCount = 0
        private set
    var pinStateSaveCount = 0
        private set
    var replaceIssuesCount = 0
        private set

    override suspend fun loadBaseline(pinId: Long): Baseline? = synchronized(lock) {
        baselines[pinId]?.toMap()
    }

    override suspend fun saveBaseline(pinId: Long, baseline: Baseline) {
        synchronized(lock) {
            baselines[pinId] = baseline.toMap()
            baselineSaveCount++
        }
    }

    override suspend fun loadPinState(pinId: Long): PinSyncState = synchronized(lock) {
        pinStates[pinId] ?: PinSyncState()
    }

    override suspend fun savePinState(pinId: Long, state: PinSyncState) {
        synchronized(lock) {
            pinStates[pinId] = state
            pinStateSaveCount++
        }
    }

    override suspend fun replaceIssues(pinId: Long, issues: List<SyncIssue>) {
        synchronized(lock) {
            this.issues[pinId] = issues.toList()
            replaceIssuesCount++
        }
    }

    fun baseline(pinId: Long): Baseline? = synchronized(lock) { baselines[pinId]?.toMap() }

    fun hasBaseline(pinId: Long): Boolean = synchronized(lock) { baselines.containsKey(pinId) }

    fun pinState(pinId: Long): PinSyncState = synchronized(lock) { pinStates[pinId] ?: PinSyncState() }

    fun issues(pinId: Long): List<SyncIssue> = synchronized(lock) { issues[pinId].orEmpty() }
}
