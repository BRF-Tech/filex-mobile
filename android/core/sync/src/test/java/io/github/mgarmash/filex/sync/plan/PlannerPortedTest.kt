// Ported from BRF-Tech/filex v0.62.1 backend/internal/filesync/plan_test.go (MIT).
package io.github.mgarmash.filex.sync.plan

import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerPortedTest {
    @Test
    fun planCopiesNewFilesBothWays() {
        val local = snap(file("mine.txt", 10, 1000))
        val remote = snap(file("theirs.txt", 20, 2000))

        val actions = Planner.plan(local, remote, emptyMap(), opts(firstRun = true))

        assertEquals(ActionKind.UPLOAD, actionFor(actions, "mine.txt").kind)
        assertEquals(ActionKind.DOWNLOAD, actionFor(actions, "theirs.txt").kind)
    }

    @Test
    fun planIsQuietWhenNothingMoved() {
        val localNode = file("a.txt", 10, 1000)
        val remoteNode = file("a.txt", 10, 5555)
        val base = mapOf("a.txt" to entry(localNode.signature, remoteNode.signature))

        val actions = Planner.plan(snap(localNode), snap(remoteNode), base, opts())

        assertTrue("expected no work, got $actions", actions.isEmpty())
    }

    @Test
    fun planNeverComparesClocksAcrossSides() {
        val localNode = file("a.txt", 10, 1000)
        val remoteNode = file("a.txt", 10, 9_999_999_999)
        val base = mapOf("a.txt" to entry(localNode.signature, remoteNode.signature))

        val actions = Planner.plan(snap(localNode), snap(remoteNode), base, opts())

        assertTrue("clock skew must not create work, got $actions", actions.isEmpty())
    }

    @Test
    fun planPushesOneSidedChanges() {
        val base = mapOf(
            "up.txt" to entry("10:1000", "10:2000"),
            "down.txt" to entry("10:1000", "10:2000"),
        )
        val local = snap(file("up.txt", 99, 7000), file("down.txt", 10, 1000))
        val remote = snap(file("up.txt", 10, 2000), file("down.txt", 77, 8000))

        val actions = Planner.plan(local, remote, base, opts())

        assertEquals(ActionKind.UPLOAD, actionFor(actions, "up.txt").kind)
        assertEquals(ActionKind.DOWNLOAD, actionFor(actions, "down.txt").kind)
    }

    @Test
    fun planKeepsBothCopiesOnAConflict() {
        val base = mapOf("report.xlsx" to entry("10:1000", "10:2000"))
        val local = snap(file("report.xlsx", 50, 7000))
        val remote = snap(file("report.xlsx", 60, 8000))
        val now = ZonedDateTime.of(2026, 8, 7, 14, 5, 0, 0, ZoneOffset.UTC)

        val action = actionFor(Planner.plan(local, remote, base, opts(now = now)), "report.xlsx")

        assertEquals(ActionKind.CONFLICT, action.kind)
        assertEquals("report (server copy 2026-08-07 14-05).xlsx", action.conflictName)
    }

    @Test
    fun planConflictsEvenWhenSizesMatch() {
        val base = mapOf("a.bin" to entry("10:1000", "10:2000"))
        val local = snap(file("a.bin", 42, 7000))
        val remote = snap(file("a.bin", 42, 8000))

        val action = actionFor(Planner.plan(local, remote, base, opts()), "a.bin")

        assertEquals(ActionKind.CONFLICT, action.kind)
    }

    @Test
    fun planPropagatesDeletes() {
        val base = mapOf(
            "gone-remote.txt" to entry("10:1000", "10:2000"),
            "gone-local.txt" to entry("10:1000", "10:2000"),
        )
        val local = snap(file("gone-local.txt", 10, 1000))
        val remote = snap(file("gone-remote.txt", 10, 2000))

        val actions = Planner.plan(local, remote, base, opts())

        assertEquals(ActionKind.DELETE_LOCAL, actionFor(actions, "gone-local.txt").kind)
        assertEquals(ActionKind.DELETE_REMOTE, actionFor(actions, "gone-remote.txt").kind)
    }

    @Test
    fun planNeverLetsADeleteBeatAnEdit() {
        val base = mapOf(
            "edited-here.txt" to entry("10:1000", "10:2000"),
            "edited-there.txt" to entry("10:1000", "10:2000"),
        )
        val local = snap(file("edited-here.txt", 999, 7000))
        val remote = snap(file("edited-there.txt", 999, 8000))

        val actions = Planner.plan(local, remote, base, opts())

        assertEquals(ActionKind.UPLOAD, actionFor(actions, "edited-here.txt").kind)
        assertEquals(ActionKind.DOWNLOAD, actionFor(actions, "edited-there.txt").kind)
    }

    @Test
    fun firstRunNeverDeletesAnything() {
        val base = mapOf("a.txt" to entry("10:1000", "10:2000"))
        val local = snap(file("a.txt", 10, 1000))
        val remote = emptyMap<String, Node>()

        val actions = Planner.plan(local, remote, base, opts(firstRun = true))

        assertFalse(actions.any { isDelete(it.kind) })
    }

    @Test
    fun planCreatesFoldersBeforeTheirContents() {
        val local = snap(dir("docs"), dir("docs/2026"), file("docs/2026/a.txt", 10, 1000))

        val actions = Planner.plan(local, emptyMap(), emptyMap(), opts(firstRun = true))

        val positions = actions.mapIndexed { index, action -> action.rel to index }.toMap()
        assertTrue(positions.getValue("docs") < positions.getValue("docs/2026"))
        assertTrue(positions.getValue("docs/2026") < positions.getValue("docs/2026/a.txt"))
    }

    @Test
    fun planDeletesDeepestFirst() {
        val base = mapOf(
            "docs" to entry("dir", "dir", isDir = true),
            "docs/2026" to entry("dir", "dir", isDir = true),
            "docs/2026/a.txt" to entry("10:1000", "10:2000"),
        )
        val remote = snap(dir("docs"), dir("docs/2026"), file("docs/2026/a.txt", 10, 2000))

        val deleteOrder = Planner.plan(emptyMap(), remote, base, opts())
            .filter { isDelete(it.kind) }
            .map { it.rel }

        assertEquals(listOf("docs/2026/a.txt", "docs/2026", "docs"), deleteOrder)
    }

    @Test
    fun planRefusesAFileOverAFolder() {
        val local = snap(file("thing", 10, 1000))
        val remote = snap(dir("thing"))

        val action = actionFor(Planner.plan(local, remote, emptyMap(), opts()), "thing")

        assertEquals(ActionKind.CONFLICT, action.kind)
        assertTrue(action.mixed)
    }

    @Test
    fun nextBaselineOmitsUnsettledPaths() {
        val local = snap(file("ok.txt", 10, 1000), file("only-here.txt", 10, 1000))
        val remote = snap(file("ok.txt", 10, 2000))

        val baseline = nextBaseline(local, remote)

        assertTrue(baseline.containsKey("ok.txt"))
        assertFalse(baseline.containsKey("only-here.txt"))
    }

    @Test
    fun nextBaselineRoundTripsToNoWork() {
        val local = snap(file("a.txt", 10, 1000), dir("d"))
        val remote = snap(file("a.txt", 10, 9999), dir("d"))

        val actions = Planner.plan(local, remote, nextBaseline(local, remote), opts())

        assertTrue("a baseline taken from these snapshots must produce no work, got $actions", actions.isEmpty())
    }
}
