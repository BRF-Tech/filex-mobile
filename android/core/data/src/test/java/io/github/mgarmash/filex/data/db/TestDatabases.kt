package io.github.mgarmash.filex.data.db

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mgarmash.filex.model.AccountId
import io.github.mgarmash.filex.model.EntryType
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID
import java.util.concurrent.Executor

val TEST_ACCOUNT_ID = LEGACY_ACCOUNT_ID

fun newTestDatabase(context: Context): FilexDatabase =
    Room.inMemoryDatabaseBuilder(context, FilexDatabase::class.java)
        .allowMainThreadQueries()
        .setQueryExecutor(Executor { it.run() })
        .setTransactionExecutor(Executor { it.run() })
        .addCallback(object : RoomDatabase.Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "INSERT INTO accounts (id, server_url, user_id, email, username, locale, display_name, server_info_json, server_info_fetched_at, created_at, last_used_at) " +
                        "VALUES ('${LEGACY_ACCOUNT_ID.value}', '', 0, '', '', NULL, NULL, NULL, NULL, 0, 0)",
                )
            }
        })
        .build()

fun testAccountRow(accountId: AccountId, serverUrl: String = "https://test.example"): AccountRow = AccountRow(
    id = accountId,
    serverUrl = serverUrl,
    userId = 1L,
    email = "user@example.com",
    username = "user",
    locale = null,
    displayName = null,
    serverInfoJson = null,
    serverInfoFetchedAt = null,
    createdAt = 1L,
    lastUsedAt = 1L,
)

fun testPin(
    remotePath: String,
    kind: PinKind = PinKind.DIR,
    createdAt: Long = 1_000L,
): PinRow = PinRow(
    accountId = TEST_ACCOUNT_ID,
    remotePath = remotePath,
    kind = kind,
    createdAt = createdAt,
)

fun testRemoteEntry(
    parent: String,
    name: String,
    type: EntryType = EntryType.FILE,
    fetchedAt: Long = 1_000L,
): RemoteEntryRow {
    val path = if (parent.endsWith("/")) parent + name else "$parent/$name"
    return RemoteEntryRow(
        accountId = TEST_ACCOUNT_ID,
        path = path,
        parent = parent,
        name = name,
        type = type,
        size = 10L,
        lastModified = 2_000L,
        nodeId = 0L,
        mime = null,
        thumbUrl = null,
        fetchedAt = fetchedAt,
    )
}

fun testTransfer(
    createdAt: Long,
    state: TransferState = TransferState.QUEUED,
    bytesDone: Long = 0L,
): TransferRow = TransferRow(
    accountId = TEST_ACCOUNT_ID,
    direction = TransferDirection.DOWN,
    remotePath = "a://file-$createdAt.bin",
    localUri = "/tmp/file-$createdAt.bin",
    displayName = "file-$createdAt.bin",
    size = 100L,
    bytesDone = bytesDone,
    state = state,
    error = null,
    createdAt = createdAt,
    updatedAt = createdAt,
    workId = null,
    purpose = TransferPurpose.USER,
    mime = null,
    remoteSig = null,
    expect = null,
)
