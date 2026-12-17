package io.github.mgarmash.filex.sync.plan

import org.junit.Assert.assertEquals
import org.junit.Test

class PlannerDeterminismTest {
    @Test
    fun `same inputs in hash maps with different insertion orders produce identical actions`() {
        val localNodes = listOf(
            dir("z-docs"),
            dir("z-docs/2026"),
            file("z-docs/2026/b.txt", 20, 3000),
            file("a.txt", 10, 1000),
            file("é.txt", 5, 5000),
            file("😀.txt", 6, 6000),
        )
        val remoteNodes = listOf(
            dir("z-docs"),
            file("z-docs/server.txt", 30, 4000),
            file("a.txt", 10, 9000),
            file("é.txt", 5, 5001),
            file("😀.txt", 7, 6000),
        )
        val baselineRows = listOf(
            "a.txt" to entry("8:100", "9:200"),
            "é.txt" to entry("5:5000", "5:5001"),
            "gone.txt" to entry("1:100", "2:200"),
        )

        val forwardLocal = hashMapOf<String, Node>().also { map -> localNodes.forEach { map[it.rel] = it } }
        val reverseLocal = hashMapOf<String, Node>().also { map -> localNodes.asReversed().forEach { map[it.rel] = it } }
        val forwardRemote = hashMapOf<String, Node>().also { map -> remoteNodes.forEach { map[it.rel] = it } }
        val reverseRemote = hashMapOf<String, Node>().also { map -> remoteNodes.asReversed().forEach { map[it.rel] = it } }
        val forwardBase = hashMapOf<String, BaselineEntry>().also { map -> baselineRows.forEach { map[it.first] = it.second } }
        val reverseBase = hashMapOf<String, BaselineEntry>().also { map -> baselineRows.asReversed().forEach { map[it.first] = it.second } }

        val forward = Planner.plan(forwardLocal, forwardRemote, forwardBase, opts(firstRun = false))
        val reverse = Planner.plan(reverseLocal, reverseRemote, reverseBase, opts(firstRun = false))

        assertEquals(forward, reverse)
    }
}
