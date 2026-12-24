package sh.brf.filex.device

import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root

/**
 * The kept folders as the Files app sees them: the app's DocumentsProvider
 * through the ContentResolver, the calls the system's document UI makes.
 * (The tests run in the app's process, so the provider's MANAGE_DOCUMENTS
 * guard lets them in like it lets in the system.)
 */
object Docs {
    val authority: String get() = "${DeviceEnv.context.packageName}.documents"
    private val resolver get() = DeviceEnv.context.contentResolver

    data class RootRow(val rootId: String, val documentId: String, val title: String, val summary: String)
    data class DocRow(val documentId: String, val name: String, val mime: String, val size: Long, val flags: Int) {
        val isDir: Boolean get() = mime == Document.MIME_TYPE_DIR
    }

    fun roots(): List<RootRow> = query(DocumentsContract.buildRootsUri(authority)) { c ->
        RootRow(
            c.string(Root.COLUMN_ROOT_ID),
            c.string(Root.COLUMN_DOCUMENT_ID),
            c.string(Root.COLUMN_TITLE),
            c.string(Root.COLUMN_SUMMARY),
        )
    }

    /** The account's root in the Files app, or null when the app does not show it. */
    fun root(person: Person): RootRow? = roots().firstOrNull { it.summary == person.email }

    fun children(documentId: String): List<DocRow> = query(DocumentsContract.buildChildDocumentsUri(authority, documentId)) { c ->
        DocRow(
            c.string(Document.COLUMN_DOCUMENT_ID),
            c.string(Document.COLUMN_DISPLAY_NAME),
            c.string(Document.COLUMN_MIME_TYPE),
            c.getLong(c.getColumnIndexOrThrow(Document.COLUMN_SIZE)),
            c.getInt(c.getColumnIndexOrThrow(Document.COLUMN_FLAGS)),
        )
    }

    /** The kept folder's own document under the account's root. */
    fun folder(kept: Kept): DocRow {
        val root = requireNotNull(root(kept.person)) { "no Files app root for ${kept.person.email}" }
        return children(root.documentId).first { it.name == kept.name }
    }

    /** What the Files app shows over a folder it could not list. */
    fun error(documentId: String): String? =
        requireNotNull(resolver.query(DocumentsContract.buildChildDocumentsUri(authority, documentId), null, null, null, null)).use {
            it.extras.getString(DocumentsContract.EXTRA_ERROR)
        }

    fun child(parent: DocRow, name: String): DocRow? = children(parent.documentId).firstOrNull { it.name == name }

    fun uri(documentId: String): Uri = DocumentsContract.buildDocumentUri(authority, documentId)

    fun read(documentId: String): ByteArray =
        requireNotNull(resolver.openInputStream(uri(documentId))) { "no stream for $documentId" }.use { it.readBytes() }

    /** A new file in [parent], written and closed: the closing is what schedules the sync. */
    fun create(parent: DocRow, name: String, mime: String, bytes: ByteArray): Uri {
        val created = requireNotNull(DocumentsContract.createDocument(resolver, uri(parent.documentId), mime, name)) { "create $name" }
        requireNotNull(resolver.openOutputStream(created, "w")) { "write $name" }.use { it.write(bytes) }
        return created
    }

    fun rename(doc: DocRow, name: String) {
        DocumentsContract.renameDocument(resolver, uri(doc.documentId), name)
    }

    fun delete(doc: DocRow) {
        check(DocumentsContract.deleteDocument(resolver, uri(doc.documentId))) { "delete ${doc.name}" }
    }

    private fun <T> query(uri: Uri, row: (Cursor) -> T): List<T> =
        requireNotNull(resolver.query(uri, null, null, null, null)) { "no cursor for $uri" }.use { c ->
            buildList { while (c.moveToNext()) add(row(c)) }
        }

    private fun Cursor.string(column: String): String = getString(getColumnIndexOrThrow(column)) ?: ""
}
