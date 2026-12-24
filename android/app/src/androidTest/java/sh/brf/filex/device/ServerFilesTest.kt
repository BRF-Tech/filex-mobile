package sh.brf.filex.device

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.Os
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.work.NetworkType
import androidx.work.WorkManager
import io.github.mgarmash.filex.api.upload.Uploader
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import java.io.FileNotFoundException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import sh.brf.filex.MainActivity

/** The whole server in the Files app: folders nobody kept on this phone. */
@RunWith(AndroidJUnit4::class)
class ServerFilesTest {
    @Before
    fun setUp() {
        DeviceEnv.requireServer()
        grantNotifications()
    }

    private val resolver get() = DeviceEnv.context.contentResolver

    private fun Person.folder(name: String, files: Map<String, ByteArray>): RemotePath {
        val folder = RemotePath(storage, name)
        runBlocking { api.mkdir(folder) }
        for ((file, bytes) in files) upload(folder, file, bytes)
        return folder
    }

    private fun Person.shown(folder: RemotePath): Docs.DocRow {
        val root = requireNotNull(Docs.root(this)) { "no root for $email" }
        val storage = Docs.children(root.documentId).first { it.name == folder.storage }
        return requireNotNull(Docs.child(storage, folder.name)) { "$folder is not listed" }
    }

    private fun write(documentId: String, bytes: ByteArray, mode: String = "wt") =
        requireNotNull(resolver.openOutputStream(Docs.uri(documentId), mode)).use { it.write(bytes) }

    @Test
    fun aFolderNobodyKeptIsListedReadAndWritten() {
        val person = Person.create("server")
        try {
            val folder = person.folder(unique("dt-server"), mapOf("a: report.txt" to text("one"), "old.txt" to text("old")))
            assertNull("before the account is on this phone", Docs.root(person))
            person.signedInHere()

            val shown = person.shown(folder)
            assertTrue(shown.isDir)
            val report = requireNotNull(Docs.child(shown, "a: report.txt"))
            assertEquals(3L, report.size)
            assertArrayEquals(text("one"), Docs.read(report.documentId))

            write(report.documentId, text("two, longer"))
            assertArrayEquals("what was saved is what opens, sent or not", text("two, longer"), eventually("the save here") { Docs.read(report.documentId).takeIf { it.size > 3 } })
            eventually("the save on the server") { true.takeIf { person.read(folder.child("a: report.txt")).contentEquals(text("two, longer")) } }

            val made = Docs.create(shown, "new.txt", "text/plain", text("made here"))
            eventually("the new file on the server") { true.takeIf { person.read(folder.child("new.txt")).contentEquals(text("made here")) } }
            assertArrayEquals(text("made here"), Docs.read(DocumentsContract.getDocumentId(made)))
            val second = requireNotNull(DocumentsContract.createDocument(resolver, Docs.uri(shown.documentId), "text/plain", "new.txt"))
            assertEquals("a taken name is not written over", "new (1).txt", Docs.children(shown.documentId).first { it.documentId == DocumentsContract.getDocumentId(second) }.name)

            Docs.rename(requireNotNull(Docs.child(shown, "old.txt")), "renamed.txt")
            Docs.delete(requireNotNull(Docs.child(shown, "new (1).txt")))
            requireNotNull(DocumentsContract.createDocument(resolver, Docs.uri(shown.documentId), Document.MIME_TYPE_DIR, "sub"))
            assertEquals(setOf("a: report.txt", "new.txt", "renamed.txt", "sub"), person.names(folder))
        } finally {
            person.forgetHere()
        }
        assertNull("signed out: gone", Docs.root(person))
    }

    /** The rule of the kept folders: this phone's version keeps the name, the server's stays beside it. */
    @Test
    fun aFileChangedOnBothSidesKeepsBoth() {
        val person = Person.create("both")
        try {
            val folder = person.folder(unique("dt-both"), mapOf("plan.txt" to text("first")))
            person.signedInHere()
            val plan = requireNotNull(Docs.child(person.shown(folder), "plan.txt"))
            requireNotNull(resolver.openOutputStream(Docs.uri(plan.documentId), "wt")).use { out ->
                out.write(text("from the phone"))
                person.upload(folder, "plan.txt", text("from the server, meanwhile"))
            }
            val beside = eventually("the server's copy beside it") { person.names(folder).firstOrNull { it.startsWith("plan (server copy") } }
            assertArrayEquals(text("from the server, meanwhile"), person.read(folder.child(beside)))
            eventually("the phone's under the name") { true.takeIf { person.read(folder.child("plan.txt")).contentEquals(text("from the phone")) } }
            assertEquals(2, person.names(folder).size)
        } finally {
            person.forgetHere()
        }
    }

    /** Only a file its app closed itself is a save. Anything else may be half of one: beside the file, which stays. */
    @Test
    fun whatAnAppDidNotFinishNeverReplacesTheFile() {
        val person = Person.create("unfinished")
        try {
            val names = listOf("taken.txt", "failed.txt", "nothing.txt")
            val folder = person.folder(unique("dt-unfinished"), names.associateWith { text("the original") })
            person.signedInHere()
            val shown = person.shown(folder)
            fun open(name: String) = requireNotNull(resolver.openFileDescriptor(Docs.uri(requireNotNull(Docs.child(shown, name)).documentId), "wt"))

            // Native code takes the descriptor over, and writes where nobody hears of it.
            val taken = ParcelFileDescriptor.adoptFd(open("taken.txt").detachFd())
            Thread.sleep(3000)
            ParcelFileDescriptor.AutoCloseOutputStream(taken).use { it.write(text("late")) }
            // The app says that it failed.
            open("failed.txt").let { file ->
                Os.write(file.fileDescriptor, text("ha"), 0, 2)
                file.closeWithError("no more")
            }
            ParcelFileDescriptor.adoptFd(open("nothing.txt").detachFd()).close()

            fun beside(name: String) = person.names(folder).firstOrNull { it.startsWith(name.removeSuffix(".txt") + " (unfinished copy") }
            assertArrayEquals(text("late"), person.read(folder.child(eventually("what was taken over") { beside("taken.txt") })))
            assertArrayEquals(text("ha"), person.read(folder.child(eventually("what failed") { beside("failed.txt") })))
            for (name in names) assertArrayEquals(name, text("the original"), person.read(folder.child(name)))
            assertEquals("nothing written, nothing sent", names.size + 2, person.names(folder).size)
            assertTrue("the person is told", unfinishedNotices() >= 2)

            // The same app again: its next copy takes the place of the last one.
            ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.adoptFd(open("taken.txt").detachFd())).use { it.write(text("later still")) }
            eventually("the newer copy") { true.takeIf { person.names(folder).any { name -> name.startsWith("taken (unfinished copy") && person.read(folder.child(name)).contentEquals(text("later still")) } } }
            assertEquals("one copy of each", names.size + 2, person.names(folder).size)
        } finally {
            person.forgetHere()
        }
    }

    private fun unfinishedNotices() = notifications().activeNotifications.count { it.tag.orEmpty().startsWith("unfinished-") }

    @Test
    fun signedOutNothingIsSaidOfTheFiles() {
        val person = Person.create("notice")
        try {
            val folder = person.folder(unique("dt-notice"), mapOf("a.txt" to text("the original")))
            person.signedInHere()
            val files = DeviceEnv.sync.files
            val before = unfinishedNotices()
            val edit = files.edits.begin(requireNotNull(DeviceEnv.sync.accountId(person.account)), folder.child("a.txt"), "1:1", null)
            edit.content.writeText("half")
            assertTrue(files.edits.abandon(edit))
            assertTrue(runBlocking { files.send() })
            eventually("the person is told", 10) { true.takeIf { unfinishedNotices() == before + 1 } }
            person.forgetHere()
            eventually("and no more once signed out", 10) { true.takeIf { unfinishedNotices() == before } }
        } finally {
            person.forgetHere()
        }
    }

    /** The test server behind another address, with [answer] deciding what comes back. */
    private fun between(answer: (RecordedRequest, () -> MockResponse) -> MockResponse) = MockWebServer().apply {
        val behind = OkHttpClient()
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = answer(request) {
                val body = request.body.readByteArray().takeIf { request.method in setOf("POST", "PUT") }?.toRequestBody(request.getHeader("Content-Type")?.toMediaTypeOrNull())
                val ask = Request.Builder().url(DeviceEnv.server + request.path).method(request.method!!, body)
                for (name in listOf("Authorization", "User-Agent", "Content-Range")) request.getHeader(name)?.let { ask.header(name, it) }
                behind.newCall(ask.build()).execute().use { reply ->
                    MockResponse().setResponseCode(reply.code).setHeader("Content-Type", reply.header("Content-Type") ?: "application/json")
                        .setBody(Buffer().write(reply.body.bytes()))
                }
            }
        }
        start()
    }

    /** The upload got through and the answer after it did not: the next try finds the copy, and makes no other. */
    @Test
    fun aCopyIsMadeOnce() {
        val person = Person.create("once")
        val sent = AtomicBoolean()
        val server = between { request, pass ->
            if (request.path.orEmpty().contains("action=index") && sent.compareAndSet(true, false)) MockResponse().setResponseCode(503)
            else pass().also { if (it.status.contains(" 200") && request.path.orEmpty().contains("action=upload")) sent.set(true) }
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        try {
            val folder = person.folder(unique("dt-once"), mapOf("a.txt" to text("the original")))
            signedInHere(account, person.token, address)
            val files = DeviceEnv.sync.files
            val edit = files.edits.begin(requireNotNull(DeviceEnv.sync.accountId(account)), folder.child("a.txt"), "1:1", null)
            edit.content.writeText("half")
            assertTrue(files.edits.abandon(edit))
            assertFalse("the listing after the upload failed", runBlocking { files.send() })
            assertEquals("it is there all the same", 2, person.names(folder).size)
            assertTrue(runBlocking { files.send() })
            assertEquals("and there once", 2, person.names(folder).size)
            assertNull(files.edits.read(edit.id))
        } finally {
            runCatching { DeviceEnv.sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    /** The server's answer about the account comes after the person signed out: nothing of the account is written any more. */
    @Test
    fun signedOutWhileASaveGoesNothingOfTheAccountComesBack() {
        val person = Person.create("race")
        val asked = CountDownLatch(1)
        val signedOut = CountDownLatch(1)
        val server = between { request, pass ->
            pass().also {
                if (request.path.orEmpty().contains("/api/auth/me")) {
                    asked.countDown()
                    signedOut.await(60, TimeUnit.SECONDS)
                }
            }
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        try {
            val folder = person.folder(unique("dt-race"), mapOf("a.txt" to text("the original")))
            signedInHere(account, person.token, address)
            val sync = DeviceEnv.sync
            val id = requireNotNull(sync.accountId(account))
            val edit = sync.files.edits.begin(id, folder.child("a.txt"), "1:1", null)
            edit.content.writeText("saved")
            assertTrue(sync.files.edits.close(edit))
            val sending = Thread { runBlocking { sync.files.send() } }.apply { start() }
            assertTrue("the save asks who the account is", asked.await(60, TimeUnit.SECONDS))
            sync.forget(account, person.token)
            signedOut.countDown()
            sending.join(60_000)
            assertFalse(sending.isAlive)
            assertNull("its row", runBlocking { sync.database.accountDao().get(id) })
            assertNull("its id", sync.accountId(account))
            assertNull("its address", sync.server(id))
            signedInHere(account, person.token, address)
            assertNotEquals("signed in again: another id", id, sync.accountId(account))
        } finally {
            signedOut.countDown()
            runCatching { DeviceEnv.sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    /** The same for an account's very first use here, which has no id to tell by. */
    @Test
    fun signedOutDuringItsFirstUseAnAccountIsNotWritten() {
        val person = Person.create("first")
        val asked = CountDownLatch(1)
        val signedOut = CountDownLatch(1)
        val server = between { request, pass ->
            pass().also {
                if (request.path.orEmpty().contains("/api/auth/me")) {
                    asked.countDown()
                    signedOut.await(60, TimeUnit.SECONDS)
                }
            }
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        try {
            val sync = DeviceEnv.sync
            assertNull(sync.accountId(account))
            val first = Thread { runCatching { runBlocking { sync.ensureAccount(account, address, person.token) } } }.apply { start() }
            assertTrue("the server is asked who it is", asked.await(60, TimeUnit.SECONDS))
            sync.forget(account, person.token)
            signedOut.countDown()
            first.join(60_000)
            assertFalse(first.isAlive)
            assertNull("its id", sync.accountId(account))
            assertTrue("no row", runBlocking { sync.database.accountDao().observeAll().first() }.none { it.serverUrl == address })
            val again = runBlocking { sync.ensureAccount(account, address, person.token) }
            assertEquals("signed in again it works at once", again, sync.accountId(account))
            assertNotNull(runBlocking { sync.database.accountDao().get(again) })
        } finally {
            signedOut.countDown()
            runCatching { DeviceEnv.sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    /** A key the server does not take any more passes by itself as little as a missing right. */
    @Test
    fun aRefusedKeyIsToldAtOnce() {
        val person = Person.create("key")
        val server = between { request, pass ->
            if (request.path.orEmpty().contains("/api/auth/me")) MockResponse().setResponseCode(401).setBody("{}") else pass()
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        try {
            val folder = person.folder(unique("dt-key"), mapOf("a.txt" to text("the original")))
            signedInHere(account, person.token, address)
            val files = DeviceEnv.sync.files
            val edit = files.edits.begin(requireNotNull(DeviceEnv.sync.accountId(account)), folder.child("a.txt"), "1:1", null)
            edit.content.writeText("saved")
            assertTrue(files.edits.close(edit))
            assertTrue("not to be tried again by itself", runBlocking { files.send() })
            assertEquals(401, files.edits.read(edit.id)?.refused)
            eventually("the person is told", 10) { true.takeIf { notifications().activeNotifications.any { it.tag == "save-${edit.id}" } } }
        } finally {
            runCatching { DeviceEnv.sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    /** Large files go in stages, which the app keeps a record of; that must not need a kept folder. */
    @Test
    fun aLargeSaveArrivesWithoutAKeptFolder() {
        val person = Person.create("large")
        try {
            val folder = person.folder(unique("dt-large"), mapOf("a.bin" to text("the original")))
            person.signedInHere()
            val bytes = ByteArray(Uploader.DEFAULT_STAGED_THRESHOLD.toInt() + 1) { (it % 249).toByte() }
            write(requireNotNull(Docs.child(person.shown(folder), "a.bin")).documentId, bytes)
            eventually("the large save on the server", 60) { true.takeIf { person.read(folder.child("a.bin")).contentEquals(bytes) } }
            assertEquals(setOf("a.bin"), person.names(folder))
        } finally {
            person.forgetHere()
        }
    }

    /**
     * A large file is listed, and given out, before the server has stored it.
     * When storing it failed, the same bytes in the listing are not the end of
     * it: the phone's copy is the only one that stays.
     */
    @Test
    fun aLargeCopyIsDoneWhenItIsStored() {
        val person = Person.create("stored")
        val commits = AtomicInteger()
        val server = between { request, pass ->
            val path = request.path.orEmpty()
            if (path.contains("/commit")) commits.incrementAndGet()
            if (path.contains("/api/files/ops/") && commits.get() == 1) {
                MockResponse().setHeader("Content-Type", "application/json").setBody("""{"id":1,"kind":"upload_commit","status":"failed","total":1,"done":0,"failed":1}""")
            } else {
                pass()
            }
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        try {
            val folder = person.folder(unique("dt-stored"), mapOf("a.bin" to text("the original")))
            signedInHere(account, person.token, address)
            val files = DeviceEnv.sync.files
            val edit = files.edits.begin(requireNotNull(DeviceEnv.sync.accountId(account)), folder.child("a.bin"), "1:1", null)
            edit.content.writeBytes(ByteArray(Uploader.DEFAULT_STAGED_THRESHOLD.toInt() + 1) { (it % 251).toByte() })
            val bytes = edit.content.readBytes()
            assertTrue(files.edits.abandon(edit))
            assertFalse("the server could not store it", runBlocking { files.send() })
            assertEquals("and lists it all the same", 2, person.names(folder).size)
            assertTrue(runBlocking { files.send() })
            assertEquals("sent again", 2, commits.get())
            assertEquals("to the same name", 2, person.names(folder).size)
            assertArrayEquals(bytes, person.read(folder.child(person.names(folder).first { it != "a.bin" })))
            assertNull(files.edits.read(edit.id))
        } finally {
            runCatching { DeviceEnv.sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    /** The server keeps something else than what it was sent: the save waits, and leaves no row of copies there. */
    @Test
    fun aServerThatListsAnotherSizeGetsNoCopyAfterCopy() {
        val person = Person.create("size")
        val size = 4321
        val longer = AtomicBoolean(true)
        val server = between { request, pass ->
            val reply = pass()
            val body = reply.getBody()
            if (!longer.get() || body == null) {
                reply
            } else if (request.path.orEmpty().contains("action=download")) {
                reply.setBody(if (body.size == size.toLong()) body.writeByte(0) else body)
            } else {
                reply.setBody(body.readUtf8().replace("\"size\":$size", "\"size\":${size + 1}"))
            }
        }
        val address = "http://127.0.0.1:${server.port}"
        val account = "$address|${person.email}"
        try {
            val folder = person.folder(unique("dt-size"), mapOf("cut.txt" to text("the original"), "whole.txt" to text("the original")))
            signedInHere(account, person.token, address)
            val files = DeviceEnv.sync.files
            val id = requireNotNull(DeviceEnv.sync.accountId(account))
            val cut = files.edits.begin(id, folder.child("cut.txt"), "1:1", null).also { it.content.writeBytes(ByteArray(size) { 65 }) }
            assertTrue(files.edits.abandon(cut))
            val now = requireNotNull(files.entry(id, folder.child("whole.txt"))).signature
            val whole = files.edits.begin(id, folder.child("whole.txt"), now, null).also { it.content.writeBytes(ByteArray(size) { 66 }) }
            assertTrue(files.edits.close(whole))
            repeat(4) { runBlocking { files.send() } }
            assertEquals("one copy of what was cut off, none of the other: ${person.names(folder)}", 3, person.names(folder).size)
            for (edit in listOf(cut, whole)) assertNotNull("it waits for the person", requireNotNull(files.edits.read(edit.id)).refused)

            longer.set(false)
            runBlocking { files.send(again = true) }
            assertEquals(3, person.names(folder).size)
            assertTrue("nothing waits any more", files.edits.waiting(id).isEmpty())
            assertArrayEquals(ByteArray(size) { 66 }, person.read(folder.child("whole.txt")))
        } finally {
            runCatching { DeviceEnv.sync.forget(account, person.token) }
            server.shutdown()
        }
    }

    /** What was cut off may be less than the copy an app finished: it never takes that one's place. */
    @Test
    fun halfACopyReplacesNoWholeOne() {
        val person = Person.create("half")
        try {
            val folder = person.folder(unique("dt-half"), mapOf("a.txt" to text("the original")))
            person.signedInHere()
            val file = requireNotNull(Docs.child(person.shown(folder), "a.txt")).documentId
            fun open() = requireNotNull(resolver.openFileDescriptor(Docs.uri(file), "wt"))
            fun takenOver(what: String) = ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.adoptFd(open().detachFd())).use { it.write(text(what)) }
            fun copies() = (person.names(folder) - "a.txt").map { person.read(folder.child(it)).toString(Charsets.UTF_8) }.sorted()

            takenOver("all of it")
            eventually("the whole copy") { true.takeIf { copies() == listOf("all of it") } }
            open().let {
                Os.write(it.fileDescriptor, text("al"), 0, 2)
                it.closeWithError("no more")
            }
            eventually("half a copy") { true.takeIf { "al" in copies() } }
            assertEquals("beside the whole one", listOf("al", "all of it"), copies())
            takenOver("all of it, and more")
            eventually("the next whole one") { true.takeIf { "all of it, and more" in copies() } }
            assertEquals("in the place of the last whole one", listOf("al", "all of it, and more"), copies())
        } finally {
            person.forgetHere()
        }
    }

    /** An account can get another id. A notice that names the old one would stay for good. */
    @Test
    fun aNoticeGoesWithTheAccountsOldId() {
        val person = Person.create("newid")
        try {
            val folder = person.folder(unique("dt-newid"), mapOf("a.txt" to text("the original")))
            person.signedInHere()
            val files = DeviceEnv.sync.files
            val id = requireNotNull(DeviceEnv.sync.accountId(person.account))
            val before = unfinishedNotices()
            val edit = files.edits.begin(id, folder.child("a.txt"), "1:1", null)
            edit.content.writeText("half")
            assertTrue(files.edits.abandon(edit))
            assertTrue(runBlocking { files.send() })
            eventually("the person is told", 10) { true.takeIf { unfinishedNotices() == before + 1 } }
            files.reassign(id, AccountId("00000000-0000-4000-8000-000000000019"))
            eventually("and the notice goes with the id", 10) { true.takeIf { unfinishedNotices() == before } }
        } finally {
            person.forgetHere()
        }
    }

    /** "w" leaves open what becomes of the bytes; "wt" asks for an empty file. */
    @Test
    fun openedAndClosedUntouchedTheFileStays() {
        val person = Person.create("untouched")
        try {
            val folder = person.folder(unique("dt-untouched"), mapOf("a.txt" to text("the original")))
            person.signedInHere()
            val file = requireNotNull(Docs.child(person.shown(folder), "a.txt")).documentId
            write(file, ByteArray(0), "w")
            repeat(10) {
                Thread.sleep(1000)
                assertArrayEquals(text("the original"), person.read(folder.child("a.txt")))
            }
            write(file, ByteArray(0), "wt")
            eventually("emptied on purpose") { true.takeIf { person.read(folder.child("a.txt")).isEmpty() } }
        } finally {
            person.forgetHere()
        }
    }

    /** A folder took the file's name while an app wrote, which the server refuses: that save waits for the person, the next ones go at once. */
    @Test
    fun aRefusedSaveHoldsUpNoOther() {
        val person = Person.create("refused")
        try {
            val gone = person.folder(unique("dt-gone"), mapOf("lost.txt" to text("old")))
            val stays = person.folder(unique("dt-stays"), mapOf("next.txt" to text("old")))
            person.signedInHere()
            val lost = requireNotNull(Docs.child(person.shown(gone), "lost.txt"))
            val next = requireNotNull(Docs.child(person.shown(stays), "next.txt"))
            val out = requireNotNull(resolver.openOutputStream(Docs.uri(lost.documentId), "wt"))
            out.write(text("written into nowhere"))
            person.delete(gone.child("lost.txt"))
            runBlocking { person.api.mkdir(gone.child("lost.txt")) }
            out.close()
            eventually("the person is told of it", 60) { true.takeIf { notifications().activeNotifications.any { it.tag.orEmpty().startsWith("save-") } } }
            for (turn in 1..3) {
                write(next.documentId, text("save $turn"))
                eventually("save $turn, not hours later", 25) { true.takeIf { person.read(stays.child("next.txt")).contentEquals(text("save $turn")) } }
            }
            // The rule of the network holds for these too.
            DeviceEnv.sync.setWifiOnly(true)
            eventually("what waits, under the new rule") {
                true.takeIf {
                    WorkManager.getInstance(DeviceEnv.context).getWorkInfosForUniqueWork("server-edits").get()
                        .any { it.constraints.requiredNetworkType == NetworkType.UNMETERED }
                }
            }
        } finally {
            DeviceEnv.sync.setWifiOnly(false)
            person.forgetHere()
        }
    }

    private fun under(tree: String, documentId: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(DocumentsContract.buildTreeDocumentUri(Docs.authority, tree), documentId)

    private fun opens(uri: Uri): Boolean = try {
        requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }.isNotEmpty()
    } catch (refused: SecurityException) {
        false
    } catch (refused: FileNotFoundException) {
        false
    }

    /** An app that was given the account while it was its kept folders has those, also after the update. */
    @Test
    fun leaveGivenBeforeTheUpdateDoesNotGrow() {
        val person = Person.create("update")
        try {
            val folder = person.folder(unique("dt-update"), mapOf("server.txt" to text("on the server")))
            val kept = person.keep(unique("dt-update-kept"), mapOf("k.txt" to text("kept")))
            person.signedInHere()
            val server = requireNotNull(Docs.child(person.shown(folder), "server.txt")).documentId
            val file = requireNotNull(Docs.child(Docs.folder(kept), "k.txt")).documentId
            val before = "account:${kept.accountId.value}"
            assertFalse("the old leave opens nothing of the server", opens(under(before, server)))
            assertEquals("nor does it list it", listOf(kept.name), Docs.children(before).map { it.name })
            assertTrue("the kept folder is still there", resolver.query(under(before, Docs.folder(kept).documentId), null, null, null, null).use { it?.moveToFirst() == true })

            val now = requireNotNull(Docs.root(person)).documentId
            assertTrue("given now: the server's files", opens(under(now, server)))
            assertTrue("and those in a kept folder", opens(under(now, file)))
        } finally {
            person.forgetHere()
        }
    }

    @Test
    fun signingOutTakesBackWhatOtherAppsWereGiven() {
        val person = Person.create("takeback")
        val app = InstrumentationRegistry.getInstrumentation().context
        try {
            val folder = person.folder(unique("dt-takeback"), mapOf("a.txt" to text("a")))
            person.signedInHere()
            val file = requireNotNull(Docs.child(person.shown(folder), "a.txt")).documentId
            val root = Docs.uri(requireNotNull(Docs.root(person)).documentId)
            DeviceEnv.context.grantUriPermission(app.packageName, root, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            fun has() = DeviceEnv.context.checkUriPermission(root, -1, app.applicationInfo.uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
            assertTrue("given", has())
            person.forgetHere()
            assertFalse("taken back", has())
            // The same person again: what was given before names nobody now.
            person.signedInHere()
            assertNotNull(Docs.root(person))
            assertFalse(opens(Docs.uri(file)))
        } finally {
            person.forgetHere()
        }
    }

    /** What the account may not do is not offered, and refused before an app writes anything. */
    @Test
    fun aViewerIsOfferedNoChanges() {
        val owner = Person.create("owner")
        val folder = owner.folder(unique("dt-viewer"), mapOf("read.txt" to text("read me")))
        val viewer = Person.create("viewer", role = "viewer")
        try {
            viewer.signedInHere()
            val shown = viewer.shown(folder)
            val file = requireNotNull(Docs.child(shown, "read.txt"))
            val changes = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME or Document.FLAG_DIR_SUPPORTS_CREATE
            assertEquals("the file", 0, file.flags and changes)
            assertEquals("its folder", 0, shown.flags and changes)
            assertArrayEquals(text("read me"), Docs.read(file.documentId))
            assertThrows(FileNotFoundException::class.java) { resolver.openOutputStream(Docs.uri(file.documentId), "wt")?.close() }
        } finally {
            viewer.forgetHere()
        }
    }

    @Test
    fun anEncryptedFolderTakesNoFolderEither() {
        val person = Person.create("sealed")
        try {
            val folder = person.folder(unique("dt-sealed"), mapOf(".filex-e2e.json" to text("{\"v\":2,\"salt\":\"c2FsdA==\"}")))
            person.signedInHere()
            val shown = person.shown(folder)
            for (type in listOf(Document.MIME_TYPE_DIR, "text/plain")) {
                assertNull(type, runCatching { DocumentsContract.createDocument(resolver, Docs.uri(shown.documentId), type, "plain") }.getOrNull())
            }
            assertFalse(person.names(folder).any { it.startsWith("plain") })
        } finally {
            person.forgetHere()
        }
    }

    /** A kept folder met on the way through the server is the kept one: its copy, its rules. */
    @Test
    fun aKeptFolderIsTheSameOneInItsPlace() {
        val person = Person.create("place")
        try {
            val kept = person.keep(unique("dt-place"), mapOf("k.txt" to text("kept")))
            person.signedInHere()
            assertEquals(Docs.folder(kept).documentId, person.shown(kept.folder).documentId)
        } finally {
            person.forgetHere()
        }
    }

    @Test
    fun aLockedAccountShowsNothingAndLeavesNoCopies() {
        val person = Person.create("lockedserver")
        try {
            val folder = person.folder(unique("dt-locked"), mapOf("secret.txt" to text("secret")))
            person.signedInHere()
            val secret = requireNotNull(Docs.child(person.shown(folder), "secret.txt"))
            assertArrayEquals(text("secret"), Docs.read(secret.documentId))
            val id = requireNotNull(DeviceEnv.sync.accountId(person.account))
            val copies = DeviceEnv.context.cacheDir.resolve("server-files/${id.value}")
            assertTrue("a fetched copy", copies.list().orEmpty().isNotEmpty())

            markLocked(person)
            assertNull("locked: no root", Docs.root(person))
            assertThrows(FileNotFoundException::class.java) { Docs.read(secret.documentId) }
            assertThrows(Exception::class.java) { write(secret.documentId, text("x")) }
            DeviceEnv.sync.sweepLocked()
            assertFalse("no copy stays", copies.exists())
        } finally {
            person.forgetHere()
        }
    }

    @Test
    fun turnedOffOnlyKeptFoldersAreShown() {
        val person = Person.create("off")
        try {
            val kept = person.keep(unique("dt-off"), mapOf("k.txt" to text("kept")))
            person.signedInHere()
            val root = requireNotNull(Docs.root(person))
            assertEquals(setOf(kept.name, person.storage), Docs.children(root.documentId).map { it.name }.toSet())
            val folder = person.folder(unique("dt-off-server"), mapOf("s.txt" to text("fetched")))
            assertArrayEquals(text("fetched"), Docs.read(requireNotNull(Docs.child(person.shown(folder), "s.txt")).documentId))
            val copies = DeviceEnv.context.cacheDir.resolve("server-files/${kept.accountId.value}")
            assertTrue(copies.list().orEmpty().isNotEmpty())
            DeviceEnv.sync.setFilesApp(person.account, false)
            assertFalse("no fetched copy stays", copies.exists())
            assertEquals(setOf(kept.name), Docs.children(root.documentId).map { it.name }.toSet())
        } finally {
            person.forgetHere()
        }
    }

    /**
     * The acceptance: an app asks for a file through the system's own picker,
     * the person goes to a folder that is not on this phone, the app reads the
     * file and saves it.
     */
    @Test
    fun theSystemPickerOpensAFileOfTheServerAndTheAppSavesIt() {
        val person = Person.create("pickserver")
        try {
            val folder = person.folder(unique("dt-pick"), mapOf("attach.txt" to text("not on this phone")))
            person.signedInHere()
            assertNotNull(Docs.root(person))
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            val picked = ArrayBlockingQueue<Uri>(1)
            val rootTitle = By.text(Pattern.compile("filex .*" + Pattern.quote(requireNotNull(Uri.parse(DeviceEnv.server).host)) + ".*"))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.activityResultRegistry
                        .register("device-test-server", ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) picked.offer(uri) }
                        .launch(arrayOf("*/*"))
                }
                eventually("attach.txt chosen in the system picker", 90, 700) {
                    if (picked.isNotEmpty()) return@eventually true
                    val next: UiObject2? = listOf(By.text("attach.txt"), By.text(folder.name), By.text(person.storage), By.text(person.email), rootTitle, By.desc("Show roots"))
                        .firstNotNullOfOrNull { device.findObject(it) }
                    next?.click()
                    null
                }
                val uri = picked.poll(30, TimeUnit.SECONDS) ?: throw AssertionError("the picker gave no document")
                assertEquals(Docs.authority, uri.authority)
                assertArrayEquals(text("not on this phone"), requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() })
                requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(text("saved by the app")) }
                eventually("the save on the server") { true.takeIf { person.read(folder.child("attach.txt")).contentEquals(text("saved by the app")) } }
            }
        } finally {
            person.forgetHere()
        }
    }
}
