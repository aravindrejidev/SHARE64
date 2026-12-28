package com.share64.app.core

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import com.share64.core.GroupInfo
import java.io.File

/** One file of a folder to send: where it sits inside the folder, its name, its size and how to open it. */
class FolderEntry(
    val relDir: String,
    val name: String,
    val size: Long,
    /** Opens the file for reading; null when it can't be opened any more. The caller (the engine) owns the result. */
    val open: () -> ParcelFileDescriptor?,
)

/** A folder read from the phone or TV: [skipped] counts what was left out (links, unreadable or too deep). */
class FolderScan(val name: String, val entries: List<FolderEntry>, val skipped: Int) {
    val totalBytes: Long = entries.sumOf { maxOf(it.size, 0L) }
}

class TooManyFilesException(val limit: Int) : Exception("More than $limit files")

/** Reads a whole folder tree into a list of files. Never follows links, never goes deeper than [MAX_DEPTH]. */
object FolderScanner {
    const val MAX_FILES = 200_000
    const val MAX_DEPTH = 24

    private val order = compareBy<FolderEntry>({ it.relDir }, { it.name })

    /** A folder on the file system (the TV's browser, tests). */
    fun scan(root: File): FolderScan {
        val entries = ArrayList<FolderEntry>()
        var skipped = 0
        val stack = ArrayDeque<Triple<File, String, Int>>()
        stack.addLast(Triple(root, "", 0))
        while (stack.isNotEmpty()) {
            val (dir, rel, depth) = stack.removeLast()
            val canonicalDir = try { dir.canonicalFile } catch (_: Exception) { skipped++; continue }
            val children = dir.listFiles() ?: run { skipped++; null } ?: continue
            for (child in children) {
                val name = child.name
                // a link is any entry whose real path is not where it appears
                val isLink = try { child.canonicalPath != File(canonicalDir, name).path } catch (_: Exception) { true }
                if (isLink || !GroupInfo.isSafeName(name)) { skipped++; continue }
                if (child.isDirectory) {
                    if (depth + 1 >= MAX_DEPTH) skipped++ else stack.addLast(Triple(child, if (rel.isEmpty()) name else "$rel/$name", depth + 1))
                } else if (child.isFile && child.canRead()) {
                    if (entries.size >= MAX_FILES) throw TooManyFilesException(MAX_FILES)
                    entries += FolderEntry(rel, name, child.length()) {
                        try { ParcelFileDescriptor.open(child, ParcelFileDescriptor.MODE_READ_ONLY) } catch (_: Exception) { null }
                    }
                } else {
                    skipped++
                }
            }
        }
        entries.sortWith(order)
        return FolderScan(root.name.ifEmpty { "Folder" }, entries, skipped)
    }

    /** A folder the person picked with the system folder picker (a tree URI). */
    fun scanTree(context: Context, tree: Uri): FolderScan {
        val resolver = context.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val rootName = try {
            resolver.query(
                DocumentsContract.buildDocumentUriUsingTree(tree, rootId),
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null,
            )?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: Exception) {
            null
        }
        val entries = ArrayList<FolderEntry>()
        var skipped = 0
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val stack = ArrayDeque<Triple<String, String, Int>>()
        stack.addLast(Triple(rootId, "", 0))
        while (stack.isNotEmpty()) {
            val (docId, rel, depth) = stack.removeLast()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            try {
                resolver.query(children, columns, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        val mime = c.getString(2).orEmpty()
                        if (!GroupInfo.isSafeName(name)) { skipped++; continue }
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (depth + 1 >= MAX_DEPTH) skipped++ else stack.addLast(Triple(id, if (rel.isEmpty()) name else "$rel/$name", depth + 1))
                        } else {
                            val size = if (c.isNull(3)) -1L else c.getLong(3)
                            if (size < 0) { skipped++; continue } // a virtual file (no real bytes)
                            if (entries.size >= MAX_FILES) throw TooManyFilesException(MAX_FILES)
                            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                            entries += FolderEntry(rel, name, size) {
                                try { resolver.openFileDescriptor(doc, "r") } catch (_: Exception) { null }
                            }
                        }
                    }
                }
            } catch (e: TooManyFilesException) {
                throw e
            } catch (_: Exception) {
                skipped++
            }
        }
        entries.sortWith(order)
        return FolderScan(rootName?.takeIf { GroupInfo.isSafeName(it) } ?: "Folder", entries, skipped)
    }
}
