package sh.brf.filex.transfer

import io.github.mgarmash.filex.api.FilexClient
import io.github.mgarmash.filex.api.PreconditionFailedException
import io.github.mgarmash.filex.api.upload.Uploader
import io.github.mgarmash.filex.data.repo.RoomUploadBookmarkStore
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.RemotePath
import sh.brf.filex.sync.FolderSync

/**
 * Puts files into one server folder with that folder's own key, for the
 * camera backup and for a person's uploads. Never over a file that is there:
 * every upload says `expect=none`, and the server refuses it (412) when the
 * name was taken meanwhile. A file over 8 MB goes in pieces and continues
 * where it stopped, also in another process (the bookmarks are in the
 * engine's database).
 */
class Sender(sync: FolderSync, accountId: AccountId, private val server: String, private val token: String, private val folder: RemotePath) {
    private val calls = ServerCalls(sync.http, sync.userAgent)
    private val api = FilexClient(
        FilexClient.Config(baseUrl = server, tokenProvider = { token }, userAgent = sync.userAgent, okHttp = sync.http),
    )
    private val uploader = Uploader(api, server)
    private val bookmarks = RoomUploadBookmarkStore(sync.database.uploadBookmarkDao(), accountId)
    private var there: MutableMap<String, Existing>? = null

    data class Sent(val name: String, val alreadyThere: Boolean)

    /** Reads the folder once; [send] keeps the picture current. */
    fun look(): FolderView {
        val view = calls.folder(server, token, folder)
        // Encrypted since the key was made: a file sent from here would lie there in the clear.
        if (view.encrypted) throw ServerException(403, "$folder is encrypted")
        there = view.entries.toMutableMap()
        return view
    }

    suspend fun send(
        name: String,
        source: ContentSource,
        localId: String,
        modified: Long,
        trustSize: Boolean = false,
        progress: (Long) -> Unit = {},
    ): Sent {
        var refused = 0
        while (true) {
            val entries = there ?: look().entries.toMutableMap().also { there = it }
            val choice = Names.choose(name, source.size, entries, trustSize) { source.sha256() }
            if (choice is Names.Choice.There) return Sent(choice.name, alreadyThere = true)
            val free = (choice as Names.Choice.Use).name
            try {
                uploader.upload(folder, free, source, localId, modified, EXPECT_NONE, bookmarks, progress)
                // Sent just now: a different photo of the same name and size is not this one.
                entries[free] = Existing(dir = false, size = source.size, sha256 = "")
                return Sent(free, alreadyThere = false)
            } catch (taken: PreconditionFailedException) {
                if (++refused >= 5) throw taken
                there = null
            }
        }
    }

    private companion object {
        const val EXPECT_NONE = "none"
    }
}
