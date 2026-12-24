package com.textureupscaler.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

/** A folder the user gave access to, or one inside it. */
class Folder(private val ctx: Context, private val tree: Uri, private val id: String = DocumentsContract.getTreeDocumentId(tree)) {
    class Item(val name: String, val id: String, val dir: Boolean, val size: Long, val time: Long)

    private val res get() = ctx.contentResolver
    fun uri(docId: String = id): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
    fun open(i: Item) = Folder(ctx, tree, i.id)

    fun list(): List<Item> {
        val out = ArrayList<Item>()
        res.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), arrayOf(Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED), null, null, null)
            ?.use { c ->
                while (c.moveToNext()) out += Item(c.getString(1) ?: continue, c.getString(0),
                    c.getString(2) == Document.MIME_TYPE_DIR, c.getLong(3), c.getLong(4))
            }
        return out
    }

    fun item(name: String) = list().let { l -> l.find { it.name == name } ?: l.find { it.name.equals(name, true) } }

    /** The folder at a path such as "load/textures", or null. */
    fun find(path: String): Folder? = path.split('/').fold(this as Folder?) { f, n ->
        f?.item(n)?.takeIf { it.dir }?.let(f::open)
    }

    fun make(path: String): Folder = path.split('/').fold(this) { f, n ->
        f.item(n)?.takeIf { it.dir }?.let(f::open) ?: Folder(ctx, tree, DocumentsContract.getDocumentId(
            DocumentsContract.createDocument(res, f.uri(), Document.MIME_TYPE_DIR, n) ?: error("The folder $n could not be created")))
    }

    fun read(i: Item): ByteArray = (res.openInputStream(uri(i.id)) ?: error("${i.name} could not be opened")).use { it.readBytes() }

    /** Writes a file, replacing [old] when there is one. */
    fun write(name: String, data: ByteArray, old: Item? = null) {
        val mime = when (name.substringAfterLast('.').lowercase()) { "png" -> "image/png"; "json" -> "application/json"; else -> "application/octet-stream" }
        val u = old?.let { uri(it.id) } ?: DocumentsContract.createDocument(res, uri(), mime, name) ?: error("$name could not be created")
        (res.openOutputStream(u, "wt") ?: error("$name could not be written")).use { it.write(data) }
    }

    fun rename(i: Item, name: String) {
        DocumentsContract.renameDocument(res, uri(i.id), name) ?: error("${i.name} could not be renamed")
    }
}
