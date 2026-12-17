// Ported from BRF-Tech/filex v0.62.1 backend/internal/filesync/engine.go (MIT).
package io.github.mgarmash.filex.sync.engine

import io.github.mgarmash.filex.model.RemotePath
import io.github.mgarmash.filex.sync.AuthFailure
import io.github.mgarmash.filex.sync.ChangesAnswer
import io.github.mgarmash.filex.sync.LocalChanged
import io.github.mgarmash.filex.sync.LocalFs
import io.github.mgarmash.filex.sync.PinSpec
import io.github.mgarmash.filex.sync.PreconditionFailed
import io.github.mgarmash.filex.sync.RemoteFs
import io.github.mgarmash.filex.sync.RemoteRootMissing
import io.github.mgarmash.filex.sync.RunMode
import io.github.mgarmash.filex.sync.RunResult
import io.github.mgarmash.filex.sync.RunStatus
import io.github.mgarmash.filex.sync.SizeMismatch
import io.github.mgarmash.filex.sync.SyncIssue
import io.github.mgarmash.filex.sync.SyncIssueKind
import io.github.mgarmash.filex.sync.SyncListener
import io.github.mgarmash.filex.sync.SyncPhase
import io.github.mgarmash.filex.sync.SyncStateStore
import io.github.mgarmash.filex.sync.local.JvmLocalFs
import io.github.mgarmash.filex.sync.plan.Action
import io.github.mgarmash.filex.sync.plan.ActionKind
import io.github.mgarmash.filex.sync.plan.Baseline
import io.github.mgarmash.filex.sync.plan.BaselineEntry
import io.github.mgarmash.filex.sync.plan.Hold
import io.github.mgarmash.filex.sync.plan.Node
import io.github.mgarmash.filex.sync.plan.PlanOptions
import io.github.mgarmash.filex.sync.plan.Planner
import io.github.mgarmash.filex.sync.plan.Snapshot
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class SyncEngine(
    private val remote: RemoteFs,
    private val local: LocalFs,
    private val store: SyncStateStore,
    private val clock: Clock,
    private val zone: ZoneId,
    private val transfers: Int = 3,
    private val listeners: SyncListener = SyncListener.None,
) {
    private val progress = ThrottledListener(listeners, clock)

    suspend fun run(pin: PinSpec, mode: RunMode): RunResult = mutexFor(pin.id).withLock {
        runLocked(pin, mode)
    }

    private suspend fun runLocked(pin: PinSpec, mode: RunMode): RunResult {
        val started = clock.millis()
        var planned = 0
        var applied = 0
        var uploaded = 0
        var downloaded = 0
        var removedHere = 0
        var removedServer = 0
        var conflicts = 0
        var identical = 0
        var held = 0
        var failed = 0
        var status = RunStatus.SUCCESS
        var completedPass = false
        var successfulPass = false
        var fullWalk = false
        var shortcutInStep = false
        var authFailure = false
        var cancellation: CancellationException? = null
        var finishError: Throwable? = null
        val issues = mutableListOf<SyncIssue>()
        var ledger: Ledger? = null
        var pinState = store.loadPinState(pin.id)
        var cursorFromChanges: String? = null
        var haveCursorFromChanges = false

        fun addIssue(rel: String, kind: SyncIssueKind, detail: String) {
            val issue = SyncIssue(rel = rel, kind = kind, detail = detail, createdAt = clock.millis())
            issues += issue
            listeners.onIssue(issue)
        }

        try {
            if (pin.isFile && pin.remotePath.name.isEmpty()) {
                throw IOException("a file pin must name a file, not a storage root")
            }
            val effectiveRemoteRoot = if (pin.isFile) pin.remotePath.parent() else pin.remotePath
            val remotePathFor = { rel: String -> remotePathFor(effectiveRemoteRoot, rel) }
            val loadedBaseline = store.loadBaseline(pin.id)
            val firstRun = loadedBaseline == null
            val base = loadedBaseline.orEmpty()

            if (!local.exists()) {
                if (base.isNotEmpty()) {
                    throw LocalMirrorMissing()
                }
                local.mkdirs("")
            }

            val localBefore = localSnapshot(pin)
            progress.onPhase(SyncPhase.INVENTORY, localBefore.size, localBefore.size, 0, 0)

            var useShortcut = false
            if (mode == RunMode.SCHEDULED) {
                val watchRoot = if (pin.isFile) effectiveRemoteRoot else pin.remotePath
                when (val answer = remote.changes(watchRoot, pinState.cursor)) {
                    is ChangesAnswer.Changed -> {
                        haveCursorFromChanges = true
                        cursorFromChanges = answer.cursor
                    }
                    is ChangesAnswer.Unchanged -> {
                        haveCursorFromChanges = true
                        cursorFromChanges = answer.cursor
                        val fullWalkYoung = clock.millis() - pinState.lastFullWalkAt < FULL_WALK_SAFETY_MILLIS
                        if (fullWalkYoung && localInStep(localBefore, base)) {
                            useShortcut = true
                        }
                    }
                    ChangesAnswer.Unsupported -> Unit
                }
            }

            if (useShortcut) {
                ledger = newLedger(pin.id, base, remotePathFor)
                completedPass = true
                successfulPass = true
                shortcutInStep = true
                status = RunStatus.IN_STEP
            } else {
                val remoteBefore = remoteSnapshot(pin, effectiveRemoteRoot)
                fullWalk = true
                val (remoteFiltered, localFiltered, baseFiltered) = filterUnsafeAndLongNames(
                    remoteBefore,
                    localBefore,
                    base,
                    ::addIssue,
                )

                var actions = Planner.plan(
                    localFiltered,
                    remoteFiltered,
                    baseFiltered,
                    PlanOptions(firstRun = firstRun, now = ZonedDateTime.ofInstant(clock.instant(), zone)),
                )
                progress.onPhase(SyncPhase.PLAN, 0, actions.size, 0, transferBytesTotal(actions, localFiltered))

                val (hold, triggered) = Hold.shouldHold(
                    actions = actions,
                    remote = remoteFiltered,
                    firstRun = firstRun,
                    holding = pinState.holding,
                    filePin = pin.isFile,
                )
                var holding = false
                if (hold) {
                    val heldResult = Hold.holdLocalOnly(actions, baseFiltered)
                    actions = heldResult.kept
                    held += heldResult.held.size
                    holding = true
                    pinState = pinState.copy(holding = true, heldCount = heldResult.held.size)
                    // The hold must be durable before the first action: a checkpoint turns
                    // the next run into a non-first run.
                    store.savePinState(pin.id, pinState)
                    if (triggered) {
                        progress.onPhase(SyncPhase.PLAN, 0, actions.size, 0, 0)
                    }
                }

                planned = actions.size
                ledger = newLedger(pin.id, base, remotePathFor)
                val outcomeCounters = applyPlan(
                    pin = pin,
                    actions = actions,
                    local = localFiltered,
                    remote = remoteFiltered,
                    base = baseFiltered,
                    ledger = ledger,
                    remotePathFor = remotePathFor,
                    addIssue = ::addIssue,
                )
                applied += outcomeCounters.applied
                uploaded += outcomeCounters.uploaded
                downloaded += outcomeCounters.downloaded
                removedHere += outcomeCounters.removedHere
                removedServer += outcomeCounters.removedServer
                conflicts += outcomeCounters.conflicts
                identical += outcomeCounters.identical
                held += outcomeCounters.held
                failed += outcomeCounters.failed
                authFailure = outcomeCounters.authFailure
                if (holding) {
                    pinState = pinState.copy(holding = true, heldCount = held)
                }
                completedPass = true
                successfulPass = failed == 0 && !authFailure
                status = when {
                    authFailure -> RunStatus.AUTH_REQUIRED
                    failed > 0 -> RunStatus.ERROR
                    holding -> RunStatus.HOLDING
                    else -> RunStatus.SUCCESS
                }
            }
        } catch (e: CancellationException) {
            cancellation = e
            status = RunStatus.ERROR
        } catch (e: LocalMirrorMissing) {
            status = RunStatus.LOCAL_MISSING
            addIssue("", SyncIssueKind.FAILED, "the local copy is missing but the pin has history; nothing was touched")
        } catch (e: RemoteRootMissing) {
            status = RunStatus.REMOTE_MISSING
            addIssue("", SyncIssueKind.FAILED, e.message ?: "the pinned path is missing on the server")
        } catch (e: AuthFailure) {
            status = RunStatus.AUTH_REQUIRED
            authFailure = true
            addIssue("", SyncIssueKind.FAILED, e.message ?: "authentication failed")
        } catch (e: Exception) {
            status = RunStatus.ERROR
            addIssue("", SyncIssueKind.FAILED, e.message ?: e.javaClass.simpleName)
        } finally {
            val finalLedger = ledger
            val finalCompletedPass = completedPass
            val finalSuccessfulPass = successfulPass
            val finalFullWalk = fullWalk
            val finalCursor = if (haveCursorFromChanges) cursorFromChanges else null
            try {
                withContext(NonCancellable) {
                    withTimeout(FINISH_TIMEOUT_MILLIS) {
                        if (finalLedger != null) {
                            finalLedger.resolvePending()
                            finalLedger.save()
                        }
                        if (finalCompletedPass) {
                            pinState = pinState.copy(
                                cursor = if (finalSuccessfulPass) finalCursor ?: pinState.cursor else pinState.cursor,
                                lastFullWalkAt = if (finalSuccessfulPass && finalFullWalk) clock.millis() else pinState.lastFullWalkAt,
                            )
                            store.savePinState(pin.id, pinState)
                        }
                        store.replaceIssues(pin.id, issues)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                finishError = e
            } catch (e: CancellationException) {
                finishError = e
            } catch (e: Exception) {
                finishError = e
            }
        }

        if (finishError != null && status != RunStatus.REMOTE_MISSING && status != RunStatus.LOCAL_MISSING) {
            if (status != RunStatus.AUTH_REQUIRED) status = RunStatus.ERROR
            addIssue("", SyncIssueKind.FAILED, "could not finish the sync journal: ${finishError.message}")
        }
        val result = RunResult(
            planned = planned,
            applied = applied,
            uploaded = uploaded,
            downloaded = downloaded,
            removedHere = removedHere,
            removedServer = removedServer,
            conflicts = conflicts,
            identical = identical,
            held = held,
            failed = failed,
            durationMs = clock.millis() - started,
            status = if (shortcutInStep) RunStatus.IN_STEP else status,
            issues = issues.toList(),
        )
        cancellation?.let { throw it }
        return result
    }

    private fun newLedger(pinId: Long, base: Baseline, remotePathFor: (String) -> RemotePath): Ledger =
        Ledger(
            pinId = pinId,
            store = store,
            initial = base,
            remotePathFor = remotePathFor,
            listRemote = { path -> remote.list(path) },
            clock = clock,
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun applyPlan(
        pin: PinSpec,
        actions: List<Action>,
        local: Snapshot,
        remote: Snapshot,
        base: Baseline,
        ledger: Ledger,
        remotePathFor: (String) -> RemotePath,
        addIssue: (String, SyncIssueKind, String) -> Unit,
    ): Counters {
        val counters = Counters()
        if (actions.isEmpty()) {
            ledger.keepInStep(local, remote, base, emptySet())
            return counters
        }

        val mkdirs = actions.filter { it.kind == ActionKind.MKDIR_LOCAL || it.kind == ActionKind.MKDIR_REMOTE }
        val transferActions = actions.filter { it.kind == ActionKind.UPLOAD || it.kind == ActionKind.DOWNLOAD }
        val rest = actions.filter { it.kind != ActionKind.MKDIR_LOCAL && it.kind != ActionKind.MKDIR_REMOTE && it.kind != ActionKind.UPLOAD && it.kind != ActionKind.DOWNLOAD }
        val acted = actions.mapTo(linkedSetOf()) { it.rel }
        val bytesTotal = transferBytesTotal(actions, local)
        var bytesDone = 0L
        var done = 0
        val madeRemote = mutableSetOf<String>()
        val mkdirMutex = Mutex()

        suspend fun settleOne(execution: Execution) {
            val action = execution.action
            execution.outcome.side?.let { side ->
                ledger.settleSide(side)
                addIssue(
                    action.rel,
                    SyncIssueKind.CONFLICT_COPY,
                    "the server copy was kept as ${side.rel}",
                )
            }
            val error = execution.error
            val raced = error is PreconditionFailed || error is LocalChanged
            when {
                error == null -> {
                    counters.applied++
                    counters.uploaded += execution.uploaded
                    counters.downloaded += execution.downloaded
                    counters.removedHere += execution.removedHere
                    counters.removedServer += execution.removedServer
                    counters.conflicts += execution.conflicts
                    counters.identical += execution.identical
                    if (execution.outcome.held) counters.held++
                    ledger.settle(action, execution.outcome)
                }
                raced -> execution.outcome.onError?.let { ledger.settleRow(action.rel, it) }
                else -> {
                    counters.failed++
                    val kind = if (error is MixedConflictException) SyncIssueKind.MIXED else SyncIssueKind.FAILED
                    addIssue(action.rel, kind, error.message ?: error.javaClass.simpleName)
                    execution.outcome.onError?.let { ledger.settleRow(action.rel, it) }
                    if (error is AuthFailure || hasCause<AuthFailure>(error)) {
                        counters.authFailure = true
                    }
                }
            }
            if (error == null || execution.outcome.side != null || execution.outcome.onError != null) {
                if (ledger.due()) {
                    ledger.checkpoint()
                }
            }
            bytesDone += transferBytes(action, local)
            done++
            val phase = when (action.kind) {
                ActionKind.MKDIR_LOCAL, ActionKind.MKDIR_REMOTE -> SyncPhase.MKDIRS
                ActionKind.UPLOAD, ActionKind.DOWNLOAD -> SyncPhase.TRANSFERS
                else -> SyncPhase.CLEANUP
            }
            progress.onPhase(phase, done, actions.size, bytesDone, bytesTotal)
        }

        for (action in mkdirs) {
            if (counters.authFailure) break
            val execution = performAction(pin, action, remote, madeRemote, mkdirMutex, remotePathFor)
            settleOne(execution)
        }

        if (!counters.authFailure && transferActions.isNotEmpty()) {
            val semaphore = Semaphore(transfers.coerceAtLeast(1))
            coroutineScope {
                val deferred = transferActions.map { action ->
                    async {
                        semaphore.withPermit {
                            performAction(pin, action, remote, madeRemote, mkdirMutex, remotePathFor)
                        }
                    }
                }
                var cancellationError: CancellationException? = null
                for (waiting in deferred) {
                    if (counters.authFailure) break
                    try {
                        settleOne(waiting.await())
                    } catch (error: CancellationException) {
                        cancellationError = error
                        break
                    }
                }
                if (cancellationError != null) {
                    // Job cancellation can race with transfers that completed successfully but
                    // had not yet reached the settlement loop. Preserve those finished rows in
                    // the journal before rethrowing; incomplete transfers stay out of baseline.
                    withContext(NonCancellable) {
                        for (finished in deferred) {
                            if (finished.isCompleted && !finished.isCancelled) {
                                runCatching { settleOne(finished.getCompleted()) }
                            }
                        }
                    }
                    throw cancellationError
                }
            }
        }

        if (!counters.authFailure) {
            for (action in rest) {
                if (counters.authFailure) break
                val execution = performAction(pin, action, remote, madeRemote, mkdirMutex, remotePathFor)
                settleOne(execution)
            }
        }

        ledger.keepInStep(local, remote, base, acted)
        progress.onPhase(SyncPhase.SETTLING, counters.applied, actions.size, bytesDone, bytesTotal)
        return counters
    }

    private suspend fun performAction(
        pin: PinSpec,
        action: Action,
        remoteSnapshot: Snapshot,
        madeRemote: MutableSet<String>,
        mkdirMutex: Mutex,
        remotePathFor: (String) -> RemotePath,
    ): Execution {
        return try {
            when (action.kind) {
                ActionKind.MKDIR_LOCAL -> {
                    local.mkdirs(action.rel)
                    Execution(action, Outcome(row = BaselineEntry("dir", "dir", isDir = true)))
                }
                ActionKind.MKDIR_REMOTE -> {
                    remote.mkdir(remotePathFor(action.rel))
                    Execution(action, Outcome(row = BaselineEntry("dir", "dir", isDir = true)))
                }
                ActionKind.UPLOAD -> {
                    ensureRemoteParent(action.rel, remoteSnapshot, madeRemote, mkdirMutex, remotePathFor)
                    val node = remote.upload(
                        local = local.file(action.rel),
                        path = remotePathFor(action.rel),
                        expect = expectFor(action),
                        progress = {},
                    )
                    Execution(action, uploadedOutcome(action, node), uploaded = 1)
                }
                ActionKind.DOWNLOAD -> {
                    val localSig = download(action, remotePathFor)
                    Execution(
                        action,
                        Outcome(row = BaselineEntry(local = localSig, remote = action.remoteSig, isDir = false)),
                        downloaded = 1,
                    )
                }
                ActionKind.DELETE_LOCAL -> {
                    stillAsPlanned(action.rel, action.localSig)
                    local.delete(action.rel)
                    Execution(action, Outcome(drop = true), removedHere = 1)
                }
                ActionKind.DELETE_REMOTE -> {
                    remote.delete(remotePathFor(action.rel))
                    Execution(action, Outcome(drop = true), removedServer = 1)
                }
                ActionKind.CONFLICT -> resolveConflict(pin, action, remoteSnapshot, remotePathFor)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Execution(action, error = e)
        }
    }

    private suspend fun resolveConflict(
        pin: PinSpec,
        action: Action,
        remoteSnapshot: Snapshot,
        remotePathFor: (String) -> RemotePath,
    ): Execution {
        if (action.mixed) {
            return Execution(
                action,
                error = MixedConflictException(),
            )
        }

        var tmp: File? = null
        var outcome = Outcome()
        var conflictCount = 0
        var uploadedCount = 0
        try {
            tmp = fetch(action, remotePathFor)
            stillAsPlanned(action.rel, action.localSig)
            val localFile = local.file(action.rel)
            if (local.sameContent(tmp, localFile)) {
                tmp.delete()
                tmp = null
                return Execution(
                    action,
                    Outcome(
                        identical = true,
                        row = BaselineEntry(local = action.localSig, remote = action.remoteSig, isDir = false),
                    ),
                    identical = 1,
                )
            }
            if (action.hold) {
                tmp.delete()
                tmp = null
                return Execution(action, Outcome(held = true))
            }

            val relDir = parentRel(action.rel)
            val sideName = freeSideName(
                localDir = local.file(relDir),
                relDir = relDir,
                name = action.conflictName ?: action.rel.substringAfterLast('/'),
                remote = remoteSnapshot,
            )
            val sideRel = if (relDir.isEmpty()) sideName else "$relDir/$sideName"
            local.install(tmp, sideRel, action.remoteMod)
            tmp = null
            conflictCount = 1
            val sideSig = local.signature(sideRel)
            var side = SideOutcome(rel = sideRel, localSig = sideSig)
            outcome = Outcome(
                side = side,
                onError = BaselineEntry(local = "", remote = action.remoteSig, isDir = false),
            )

            if (!pin.isFile) {
                try {
                    val sideNode = remote.upload(
                        local = local.file(sideRel),
                        path = remotePathFor(sideRel),
                        expect = "none",
                        progress = {},
                    )
                    uploadedCount++
                    side = side.copy(
                        uploaded = true,
                        row = sideNode?.takeUnless { it.isDir }?.let {
                            BaselineEntry(local = sideSig, remote = it.signature, isDir = false)
                        },
                    )
                    outcome = outcome.copy(side = side)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The copy is safe locally; without a row it goes up as new on the next pass.
                }
            }

            val originalNode = remote.upload(
                local = local.file(action.rel),
                path = remotePathFor(action.rel),
                expect = expectFor(action),
                progress = {},
            )
            uploadedCount++
            val uploaded = uploadedOutcome(action, originalNode)
            outcome = outcome.copy(row = uploaded.row, pending = uploaded.pending, onError = null)
            return Execution(action, outcome, uploaded = uploadedCount, conflicts = conflictCount)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            tmp?.delete()
            return Execution(action, outcome, error = e, uploaded = uploadedCount, conflicts = conflictCount)
        }
    }

    private suspend fun download(action: Action, remotePathFor: (String) -> RemotePath): String {
        val tmp = fetch(action, remotePathFor)
        try {
            stillAsPlanned(action.rel, action.localSig)
            local.install(tmp, action.rel, action.remoteMod)
            return local.signature(action.rel)
        } catch (e: Exception) {
            if (tmp.exists()) tmp.delete()
            throw e
        }
    }

    private suspend fun fetch(action: Action, remotePathFor: (String) -> RemotePath): File {
        val tmp = local.tempFileIn(parentRel(action.rel))
        try {
            remote.download(
                path = remotePathFor(action.rel),
                size = action.remoteSize,
                dest = tmp,
                resumeFrom = 0,
                progress = {},
            )
            if (action.remoteSize >= 0 && tmp.length() != action.remoteSize) {
                throw SizeMismatch(action.remoteSize, tmp.length())
            }
            return tmp
        } catch (e: Exception) {
            if (tmp.exists()) tmp.delete()
            throw e
        }
    }

    private suspend fun ensureRemoteParent(
        rel: String,
        remoteSnapshot: Snapshot,
        madeRemote: MutableSet<String>,
        mkdirMutex: Mutex,
        remotePathFor: (String) -> RemotePath,
    ) {
        val parent = parentRel(rel)
        if (parent.isEmpty()) return
        if (remoteSnapshot[parent]?.isDir == true) return
        mkdirMutex.withLock {
            if (madeRemote.contains(parent)) return
            remote.mkdir(remotePathFor(parent))
            madeRemote += parent
        }
    }

    private fun stillAsPlanned(rel: String, want: String) {
        val got = local.signature(rel)
        if (got != want) throw LocalChanged()
        if (want != "dir") return
        val entries = local.file(rel).listFiles() ?: return
        if (entries.any { JvmLocalFs.trackedEntry(it) }) throw LocalChanged()
    }

    private suspend fun localSnapshot(pin: PinSpec): Snapshot {
        if (!pin.isFile) return local.walk()
        val name = pin.remotePath.name
        return when (val signature = local.signature(name)) {
            "" -> emptyMap()
            "dir" -> throw IOException("${pin.remoteRoot} is a folder on this device; remove the pin")
            else -> {
                val file = local.file(name)
                mapOf(name to Node(rel = name, isDir = false, size = file.length(), modMillis = file.lastModified()))
            }
        }
    }

    private suspend fun remoteSnapshot(pin: PinSpec, effectiveRemoteRoot: RemotePath): Snapshot {
        if (!pin.isFile) {
            return remote.walk(pin.remotePath, concurrency = REMOTE_LIST_CONCURRENCY) { dirs, items ->
                progress.onPhase(SyncPhase.INVENTORY, dirs, 0, 0, items.toLong())
            }
        }
        val name = pin.remotePath.name
        val listing = try {
            remote.list(effectiveRemoteRoot)
        } catch (missing: RemoteRootMissing) {
            try {
                remote.mkdir(effectiveRemoteRoot)
            } catch (_: Exception) {
                throw missing
            }
            remote.list(effectiveRemoteRoot)
        }
        val node = listing[name] ?: return emptyMap()
        if (node.isDir) {
            throw IOException("${pin.remoteRoot} is a folder on the server; remove the pin")
        }
        return mapOf(name to node.copy(rel = name))
    }

    private fun filterUnsafeAndLongNames(
        remote: Snapshot,
        local: Snapshot,
        base: Baseline,
        addIssue: (String, SyncIssueKind, String) -> Unit,
    ): Triple<Snapshot, Snapshot, Baseline> {
        val excluded = sortedSetOf<String>()
        for (rel in (remote.keys + local.keys + base.keys)) {
            if (!safeRel(rel)) {
                excluded += rel
                addIssue(rel, SyncIssueKind.FAILED, "unsafe path reported by the server; skipped")
            } else if (rel.split('/').any { it.toByteArray(Charsets.UTF_8).size > MAX_LOCAL_NAME_BYTES }) {
                excluded += rel
                addIssue(rel, SyncIssueKind.NAME_TOO_LONG, "name too long for this device; skipped")
            }
        }
        fun isExcluded(rel: String): Boolean =
            excluded.any { bad -> rel == bad || rel.startsWith("$bad/") }
        if (excluded.isEmpty()) return Triple(remote, local, base)
        return Triple(
            remote.filterKeys { !isExcluded(it) },
            local.filterKeys { !isExcluded(it) },
            base.filterKeys { !isExcluded(it) },
        )
    }

    private fun localInStep(local: Snapshot, base: Baseline): Boolean {
        for ((rel, node) in local) {
            val row = base[rel] ?: return false
            if (row.local != node.signature) return false
        }
        for ((rel, row) in base) {
            val localNode = local[rel]
            if (row.local.isEmpty()) {
                if (localNode != null) return false
            } else if (localNode?.signature != row.local) {
                return false
            }
        }
        return true
    }

    private fun expectFor(action: Action): String = action.remoteSig.ifEmpty { "none" }

    private fun uploadedOutcome(action: Action, node: Node?): Outcome =
        if (node == null || node.isDir) {
            Outcome(pending = action.localSig)
        } else {
            Outcome(row = BaselineEntry(local = action.localSig, remote = node.signature, isDir = false))
        }

    private fun remotePathFor(root: RemotePath, rel: String): RemotePath {
        if (rel.isEmpty()) return root
        var out = root
        for (segment in rel.split('/')) {
            out = out.child(segment)
        }
        return out
    }

    private fun transferBytesTotal(actions: List<Action>, local: Snapshot): Long =
        actions.sumOf { transferBytes(it, local) }

    private fun transferBytes(action: Action, local: Snapshot): Long = when (action.kind) {
        ActionKind.UPLOAD -> local[action.rel]?.size ?: 0
        ActionKind.DOWNLOAD, ActionKind.CONFLICT -> action.remoteSize.coerceAtLeast(0)
        else -> 0
    }

    private fun safeRel(rel: String): Boolean =
        rel.isNotEmpty() && !rel.startsWith("/") && rel.split('/').none { it.isEmpty() || it == "." || it == ".." }

    private inline fun <reified T : Throwable> hasCause(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is T) return true
            current = current.cause
        }
        return false
    }

    private data class Counters(
        var applied: Int = 0,
        var uploaded: Int = 0,
        var downloaded: Int = 0,
        var removedHere: Int = 0,
        var removedServer: Int = 0,
        var conflicts: Int = 0,
        var identical: Int = 0,
        var held: Int = 0,
        var failed: Int = 0,
        var authFailure: Boolean = false,
    )

    private data class Execution(
        val action: Action,
        val outcome: Outcome = Outcome(),
        val error: Throwable? = null,
        val uploaded: Int = 0,
        val downloaded: Int = 0,
        val removedHere: Int = 0,
        val removedServer: Int = 0,
        val conflicts: Int = 0,
        val identical: Int = 0,
    )

    private class MixedConflictException :
        IOException("a folder on one side and a file on the other: nothing was touched, rename one of them")

    private class LocalMirrorMissing : IOException("the local copy is missing")

    private class ThrottledListener(
        private val delegate: SyncListener,
        private val clock: Clock,
    ) {
        private var lastAt = Long.MIN_VALUE
        private var lastPhase: SyncPhase? = null

        fun onPhase(phase: SyncPhase, done: Int, total: Int, bytesDone: Long, bytesTotal: Long) {
            val now = clock.millis()
            val finished = total > 0 && done >= total
            if (phase != lastPhase || done == 0 || finished || now - lastAt >= PROGRESS_INTERVAL_MILLIS) {
                delegate.onPhase(phase, done, total, bytesDone, bytesTotal)
                lastAt = now
                lastPhase = phase
            }
        }
    }

    companion object {
        private const val REMOTE_LIST_CONCURRENCY = 4
        private const val FULL_WALK_SAFETY_MILLIS = 24L * 60 * 60 * 1000
        private const val FINISH_TIMEOUT_MILLIS = 5_000L
        private const val PROGRESS_INTERVAL_MILLIS = 250L
        private const val MAX_LOCAL_NAME_BYTES = 255
        private val pinMutexes = mutableMapOf<Long, Mutex>()

        private fun mutexFor(pinId: Long): Mutex = synchronized(pinMutexes) {
            pinMutexes.getOrPut(pinId) { Mutex() }
        }
    }
}
