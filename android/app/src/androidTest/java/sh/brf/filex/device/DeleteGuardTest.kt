package sh.brf.filex.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import sh.brf.filex.sync.SyncNotifier

/**
 * Many deletions at once in the Files app wait for the person
 * (25 files, or half the folder from 5). Nothing goes on the server until they
 * say "delete there too"; "bring back" restores the files from the server.
 */
@RunWith(AndroidJUnit4::class)
class DeleteGuardTest {
    @Before
    fun setUp() {
        DeviceEnv.requireServer()
        grantNotifications()
    }

    @Test
    fun twentyFiveDeletionsWaitForThePerson() {
        val person = Person.create("guard25")
        try {
            val files = (1..30).associate { "f$it.txt" to text("file $it\n") }
            val kept = person.keep(unique("dt-guard25"), files)

            deleteOnPhone(kept, (1..25).map { "f$it.txt" })
            awaitHeld(kept, 25)
            assertEquals("the server still has every file", 30, person.names(kept.folder).size)
            assertTrue(
                "a notification on the problems channel",
                shownFor(kept).any { it.notification.channelId == SyncNotifier.PROBLEMS },
            )

            // Bring them back: from the server, onto the phone.
            DeviceEnv.sync.settle(person.account, kept.pinId, "restore")
            kept.awaitLocal("the files back on the phone", files)
            kept.awaitIdle()
            assertEquals(0, DeviceEnv.sync.heldDeletes(kept.pinId))
            assertEquals(30, person.names(kept.folder).size)

            // Delete them again, and this time on the server too.
            deleteOnPhone(kept, (1..25).map { "f$it.txt" })
            awaitHeld(kept, 25)
            DeviceEnv.sync.settle(person.account, kept.pinId, "delete")
            eventually("the deletions on the server", 150) {
                val names = person.names(kept.folder)
                if (names == (26..30).map { "f$it.txt" }.toSet()) names else null
            }
        } finally {
            person.forgetHere()
        }
    }

    @Test
    fun halfTheFolderFromFiveWaitsAndFewerGoThrough() {
        val person = Person.create("guardhalf")
        try {
            val files = (1..10).associate { "h$it.txt" to text("half $it\n") }
            val kept = person.keep(unique("dt-guardhalf"), files)

            // 5 of 10: half the folder, held.
            deleteOnPhone(kept, (1..5).map { "h$it.txt" })
            awaitHeld(kept, 5)
            assertEquals(10, person.names(kept.folder).size)
            DeviceEnv.sync.settle(person.account, kept.pinId, "restore")
            kept.awaitLocal("the files back on the phone", files)
            kept.awaitIdle()

            // 4 of 10: below the line, they go to the server as they are.
            deleteOnPhone(kept, (1..4).map { "h$it.txt" })
            eventually("four deletions on the server", 150) {
                val names = person.names(kept.folder)
                if (names == (5..10).map { "h$it.txt" }.toSet()) names else null
            }
            assertEquals(0, DeviceEnv.sync.heldDeletes(kept.pinId))
        } finally {
            person.forgetHere()
        }
    }

    private fun deleteOnPhone(kept: Kept, names: List<String>) {
        kept.awaitIdle()
        val folder = Docs.folder(kept)
        val listed = Docs.children(folder.documentId).associateBy { it.name }
        for (name in names) Docs.delete(requireNotNull(listed[name]) { "$name is not in the Files app" })
    }

    private fun awaitHeld(kept: Kept, count: Int) {
        eventually("$count deletions held", 150) {
            if (DeviceEnv.sync.heldDeletes(kept.pinId) == count) true else null
        }
        kept.awaitIdle()
    }
}
