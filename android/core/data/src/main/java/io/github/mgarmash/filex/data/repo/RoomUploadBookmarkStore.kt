package io.github.mgarmash.filex.data.repo

import io.github.mgarmash.filex.api.upload.UploadBookmark
import io.github.mgarmash.filex.api.upload.UploadBookmarkStore
import io.github.mgarmash.filex.data.db.UploadBookmarkDao
import io.github.mgarmash.filex.data.db.UploadBookmarkRow
import io.github.mgarmash.filex.model.AccountId

/** Room-backed durable store for staged upload resume bookmarks, scoped to one account. */
class RoomUploadBookmarkStore(
    private val dao: UploadBookmarkDao,
    private val accountId: AccountId,
    private val clock: () -> Long = System::currentTimeMillis,
) : UploadBookmarkStore {
    override suspend fun find(key: String): UploadBookmark? = dao.find(accountId, key)?.toApiBookmark()

    override suspend fun save(bookmark: UploadBookmark) {
        dao.save(bookmark.toRow(accountId, clock()))
    }

    override suspend fun delete(key: String) {
        dao.delete(accountId, key)
    }
}

private fun UploadBookmarkRow.toApiBookmark(): UploadBookmark = UploadBookmark(
    key = key,
    id = uploadId,
    remote = remote,
    localPath = localPath,
    size = size,
    mtime = mtime,
    chunkSize = chunkSize,
    offset = offset,
    hash = hash,
)

private fun UploadBookmark.toRow(accountId: AccountId, createdAt: Long): UploadBookmarkRow = UploadBookmarkRow(
    accountId = accountId,
    key = key,
    uploadId = id,
    remote = remote,
    localPath = localPath,
    size = size,
    mtime = mtime,
    chunkSize = chunkSize,
    offset = offset,
    hash = hash,
    createdAt = createdAt,
)
