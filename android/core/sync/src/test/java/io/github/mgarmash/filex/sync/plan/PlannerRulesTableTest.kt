package io.github.mgarmash.filex.sync.plan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerRulesTableTest {
    @Test
    fun `row local dir absent remote baseline present not first run`() {
        val base = mapOf("docs" to entry("dir", "dir", isDir = true))

        val actions = Planner.plan(snap(dir("docs")), emptyMap(), base, opts())

        val action = onlyAction(actions)
        assertEquals(ActionKind.DELETE_LOCAL, action.kind)
        assertEquals("folder removed on the server", action.reason)
    }

    @Test
    fun `row local dir absent remote otherwise mkdir remote`() {
        val noBaseline = Planner.plan(snap(dir("docs")), emptyMap(), emptyMap(), opts())
        val firstRun = Planner.plan(
            snap(dir("docs")),
            emptyMap(),
            mapOf("docs" to entry("dir", "dir", isDir = true)),
            opts(firstRun = true),
        )

        for (actions in listOf(noBaseline, firstRun)) {
            val action = onlyAction(actions)
            assertEquals(ActionKind.MKDIR_REMOTE, action.kind)
            assertEquals("new folder", action.reason)
        }
    }

    @Test
    fun `row absent local remote dir baseline present not first run`() {
        val base = mapOf("docs" to entry("dir", "dir", isDir = true))

        val actions = Planner.plan(emptyMap(), snap(dir("docs")), base, opts())

        val action = onlyAction(actions)
        assertEquals(ActionKind.DELETE_REMOTE, action.kind)
        assertEquals("folder removed locally", action.reason)
    }

    @Test
    fun `row absent local remote dir otherwise mkdir local`() {
        val noBaseline = Planner.plan(emptyMap(), snap(dir("docs")), emptyMap(), opts())
        val firstRun = Planner.plan(
            emptyMap(),
            snap(dir("docs")),
            mapOf("docs" to entry("dir", "dir", isDir = true)),
            opts(firstRun = true),
        )

        for (actions in listOf(noBaseline, firstRun)) {
            val action = onlyAction(actions)
            assertEquals(ActionKind.MKDIR_LOCAL, action.kind)
            assertEquals("new folder on the server", action.reason)
        }
    }

    @Test
    fun `row dir on both sides does nothing`() {
        val base = mapOf("docs" to entry("dir", "dir", isDir = true))

        val actions = Planner.plan(snap(dir("docs")), snap(dir("docs")), base, opts())

        assertTrue(actions.isEmpty())
    }

    @Test
    fun `row dir file collision is a mixed conflict`() {
        val localFile = Planner.plan(snap(file("thing", 10, 1000)), snap(dir("thing")), emptyMap(), opts())
        val remoteFile = Planner.plan(snap(dir("thing")), snap(file("thing", 10, 1000)), emptyMap(), opts())

        for (actions in listOf(localFile, remoteFile)) {
            val action = onlyAction(actions)
            assertEquals(ActionKind.CONFLICT, action.kind)
            assertTrue(action.mixed)
            assertEquals("one side has a folder where the other has a file", action.reason)
        }
    }

    @Test
    fun `row no-history twin files within two seconds are adopted`() {
        val local = snap(file("a.txt", 42, 10_000))
        val remote = snap(file("a.txt", 42, 12_000))

        val actions = Planner.plan(local, remote, emptyMap(), opts())

        assertTrue(actions.isEmpty())
    }

    @Test
    fun `row file on both sides follows per-side baseline changes`() {
        val unchangedLocal = file("same.txt", 10, 1000)
        val unchangedRemote = file("same.txt", 10, 2000)
        val base = mapOf("same.txt" to entry(unchangedLocal.signature, unchangedRemote.signature))
        assertTrue(Planner.plan(snap(unchangedLocal), snap(unchangedRemote), base, opts()).isEmpty())

        val upload = onlyAction(
            Planner.plan(snap(file("same.txt", 99, 7000)), snap(unchangedRemote), base, opts()),
        )
        assertEquals(ActionKind.UPLOAD, upload.kind)
        assertEquals("changed locally", upload.reason)

        val download = onlyAction(
            Planner.plan(snap(unchangedLocal), snap(file("same.txt", 77, 8000)), base, opts()),
        )
        assertEquals(ActionKind.DOWNLOAD, download.kind)
        assertEquals("changed on the server", download.reason)
        assertEquals(8000L, download.remoteMod)
        assertEquals(77L, download.remoteSize)

        val conflict = onlyAction(
            Planner.plan(snap(file("same.txt", 99, 7000)), snap(file("same.txt", 77, 8000)), base, opts()),
        )
        assertEquals(ActionKind.CONFLICT, conflict.kind)
        assertEquals("changed in both places", conflict.reason)
    }

    @Test
    fun `row local file absent remote absent baseline uploads new file`() {
        val action = onlyAction(Planner.plan(snap(file("mine.txt", 10, 1000)), emptyMap(), emptyMap(), opts()))

        assertEquals(ActionKind.UPLOAD, action.kind)
        assertEquals("new file", action.reason)
    }

    @Test
    fun `row local file absent remote baseline first run uploads`() {
        val base = mapOf("mine.txt" to entry("10:1000", "10:2000"))

        val action = onlyAction(
            Planner.plan(snap(file("mine.txt", 10, 1000)), emptyMap(), base, opts(firstRun = true)),
        )

        assertEquals(ActionKind.UPLOAD, action.kind)
        assertEquals("first run - nothing is deleted", action.reason)
    }

    @Test
    fun `row local file absent remote changed locally uploads over delete`() {
        val base = mapOf("mine.txt" to entry("10:1000", "10:2000"))

        val action = onlyAction(
            Planner.plan(snap(file("mine.txt", 99, 7000)), emptyMap(), base, opts()),
        )

        assertEquals(ActionKind.UPLOAD, action.kind)
        assertEquals("deleted on the server but edited here - kept", action.reason)
    }

    @Test
    fun `row local file absent remote unchanged deletes local`() {
        val base = mapOf("mine.txt" to entry("10:1000", "10:2000"))

        val action = onlyAction(
            Planner.plan(snap(file("mine.txt", 10, 1000)), emptyMap(), base, opts()),
        )

        assertEquals(ActionKind.DELETE_LOCAL, action.kind)
        assertEquals("deleted on the server", action.reason)
    }

    @Test
    fun `row absent local remote file absent baseline downloads new file`() {
        val action = onlyAction(Planner.plan(emptyMap(), snap(file("theirs.txt", 20, 2000)), emptyMap(), opts()))

        assertEquals(ActionKind.DOWNLOAD, action.kind)
        assertEquals("new file on the server", action.reason)
        assertEquals(2000L, action.remoteMod)
        assertEquals(20L, action.remoteSize)
    }

    @Test
    fun `row absent local remote file baseline first run downloads`() {
        val base = mapOf("theirs.txt" to entry("10:1000", "10:2000"))

        val action = onlyAction(
            Planner.plan(emptyMap(), snap(file("theirs.txt", 10, 2000)), base, opts(firstRun = true)),
        )

        assertEquals(ActionKind.DOWNLOAD, action.kind)
        assertEquals("first run - nothing is deleted", action.reason)
    }

    @Test
    fun `row absent local remote file changed remotely downloads over delete`() {
        val base = mapOf("theirs.txt" to entry("10:1000", "10:2000"))

        val action = onlyAction(
            Planner.plan(emptyMap(), snap(file("theirs.txt", 99, 8000)), base, opts()),
        )

        assertEquals(ActionKind.DOWNLOAD, action.kind)
        assertEquals("deleted here but edited on the server - kept", action.reason)
    }

    @Test
    fun `row absent local remote file unchanged deletes remote`() {
        val base = mapOf("theirs.txt" to entry("10:1000", "10:2000"))

        val action = onlyAction(
            Planner.plan(emptyMap(), snap(file("theirs.txt", 10, 2000)), base, opts()),
        )

        assertEquals(ActionKind.DELETE_REMOTE, action.kind)
        assertEquals("deleted locally", action.reason)
    }

    @Test
    fun `row absent on both sides but in baseline drops the row`() {
        val base = mapOf("gone.txt" to entry("10:1000", "10:2000"))

        val actions = Planner.plan(emptyMap(), emptyMap(), base, opts())

        assertTrue(actions.isEmpty())
    }

    @Test
    fun `plan-time signatures are attached to every action`() {
        val localNode = file("mine.txt", 99, 7000)
        val remoteNode = file("mine.txt", 10, 2000)
        val base = mapOf("mine.txt" to entry("10:1000", "10:2000"))

        val action = onlyAction(Planner.plan(snap(localNode), snap(remoteNode), base, opts()))

        assertEquals(localNode.signature, action.localSig)
        assertEquals(remoteNode.signature, action.remoteSig)
    }

    @Test
    fun `nearlySameFile requires files equal size and mtimes within two seconds`() {
        assertTrue(nearlySameFile(file("a", 1, 1000), file("a", 1, 3000)))
        assertFalse(nearlySameFile(file("a", 1, 1000), file("a", 1, 3001)))
        assertFalse(nearlySameFile(file("a", 1, 1000), file("a", 2, 1000)))
        assertFalse(nearlySameFile(dir("a"), file("a", 1, 1000)))
    }

    @Test
    fun `final stable sort puts non-deletes first and deletes deepest first`() {
        val base = mapOf(
            "del" to entry("dir", "dir", isDir = true),
            "del/a.txt" to entry("10:1000", "10:2000"),
        )
        val local = snap(dir("newdir"), file("newdir/new.txt", 20, 3000))
        val remote = snap(dir("del"), file("del/a.txt", 10, 2000))

        val actions = Planner.plan(local, remote, base, opts())

        assertEquals(
            listOf(
                ActionKind.MKDIR_REMOTE,
                ActionKind.UPLOAD,
                ActionKind.DELETE_REMOTE,
                ActionKind.DELETE_REMOTE,
            ),
            actions.map { it.kind },
        )
        assertEquals(
            listOf("newdir", "newdir/new.txt", "del/a.txt", "del"),
            actions.map { it.rel },
        )
    }

    @Test
    fun `paths sort in Go UTF-8 byte order rather than UTF-16 order`() {
        val bmpAfterSurrogates = "\uE000.txt"
        val supplementary = "\uD83D\uDE00.txt"
        val local = snap(
            file(supplementary, 1, 1000),
            file(bmpAfterSurrogates, 1, 1000),
        )

        val actions = Planner.plan(local, emptyMap(), emptyMap(), opts())

        assertEquals(listOf(bmpAfterSurrogates, supplementary), actions.map { it.rel })
    }

    private fun onlyAction(actions: List<Action>): Action {
        assertEquals("expected exactly one action, got $actions", 1, actions.size)
        return actions.single()
    }
}
