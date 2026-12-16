package me.neko.nzhelper.core.util

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

/**
 * 基于 SAF 目录树的最小文件操作封装（不依赖 androidx.documentfile）。
 */
class SafFolder(
    private val context: Context,
    private val treeUri: Uri
) {

    data class Entry(
        val docId: String,
        val name: String,
        val isDir: Boolean
    )

    private fun resolver() = context.contentResolver

    fun rootDocId(): String = DocumentsContract.getTreeDocumentId(treeUri)

    fun documentUri(docId: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

    fun listChildren(parentDocId: String = rootDocId()): List<Entry> {
        val childrenUri =
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val result = mutableListOf<Entry>()
        resolver().query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null,
            null,
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                result += Entry(
                    docId = cursor.getString(0),
                    name = cursor.getString(1) ?: "",
                    isDir = cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                )
            }
        }
        return result
    }

    fun findChild(parentDocId: String, name: String): Entry? =
        listChildren(parentDocId).firstOrNull { it.name == name }

    fun createDirectory(parentDocId: String, name: String): Entry? {
        val created = runCatching {
            DocumentsContract.createDocument(
                resolver(),
                documentUri(parentDocId),
                DocumentsContract.Document.MIME_TYPE_DIR,
                name
            )
        }.getOrNull() ?: return null
        return Entry(DocumentsContract.getDocumentId(created), name, true)
    }

    fun createFile(parentDocId: String, name: String, mime: String): Entry? {
        val created = runCatching {
            DocumentsContract.createDocument(
                resolver(),
                documentUri(parentDocId),
                mime,
                name
            )
        }.getOrNull() ?: return null
        return Entry(DocumentsContract.getDocumentId(created), name, false)
    }

    fun openInput(entry: Entry) =
        checkNotNull(resolver().openInputStream(documentUri(entry.docId)))

    fun openOutput(entry: Entry) =
        checkNotNull(resolver().openOutputStream(documentUri(entry.docId), "wt"))

    fun readBytes(entry: Entry): ByteArray? = runCatching {
        resolver().openInputStream(documentUri(entry.docId))?.use { it.readBytes() }
    }.getOrNull()

    fun writeBytes(entry: Entry, bytes: ByteArray): Boolean = runCatching {
        resolver().openOutputStream(documentUri(entry.docId))?.use { it.write(bytes); true }
            ?: false
    }.getOrDefault(false)
}
