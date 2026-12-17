package io.github.mgarmash.filex.sync.plan

internal fun file(rel: String, size: Long, mod: Long): Node =
    Node(rel = rel, isDir = false, size = size, modMillis = mod)

internal fun dir(rel: String): Node =
    Node(rel = rel, isDir = true, size = 0, modMillis = 0)

internal fun snap(vararg nodes: Node): Snapshot = nodes.associateBy { it.rel }

internal fun entry(local: String, remote: String, isDir: Boolean = false): BaselineEntry =
    BaselineEntry(local = local, remote = remote, isDir = isDir)

internal fun opts(firstRun: Boolean = false, now: java.time.ZonedDateTime? = null): PlanOptions =
    PlanOptions(firstRun = firstRun, now = now)

internal fun actionFor(actions: List<Action>, rel: String): Action =
    actions.firstOrNull { it.rel == rel } ?: error("no action for $rel in $actions")
