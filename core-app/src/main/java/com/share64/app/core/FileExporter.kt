package com.share64.app.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.share64.core.GroupInfo
import java.io.File
import java.io.IOException

/** A finished file's public location. */
data class Exported(val uri: Uri, val location: String)

/**
 * Moves a received file out of app storage:
 *  1. into the folder the person chose in Settings (SAF tree), if any, else
 *  2. into Downloads/SHARE64 via MediaStore (Android 10+).
 * If both fail (or Android 9-), the file stays in app storage and null is returned.
 */
object FileExporter {
    const val RELATIVE_DIR = "Download/SHARE64"

    /** What a file is, for "sort by type". */
    enum class Kind(val folder: String?, val mediaDir: String?) {
        IMAGE("Pictures", "Pictures/SHARE64"),
        VIDEO("Movies", "Movies/SHARE64"),
        AUDIO("Music", "Music/SHARE64"),
        OTHER(null, null),
    }

    fun kindOf(name: String): Kind {
        val mime = mimeFor(name)
        return when {
            mime.startsWith("image/") -> Kind.IMAGE
            mime.startsWith("video/") -> Kind.VIDEO
            mime.startsWith("audio/") -> Kind.AUDIO
            else -> Kind.OTHER
        }
    }

    /**
     * [sortByType]: photos go to Pictures/SHARE64, videos to Movies/SHARE64, music to Music/SHARE64 (or into
     * Pictures, Movies and Music folders inside the chosen folder); everything else stays where it always went.
     * Any problem with a sorted location falls back to the normal one, a file is never lost for it.
     */
    fun export(
        context: Context,
        source: File,
        displayName: String,
        treeUri: String?,
        sortByType: Boolean = false,
        /** A folder-relative place for the file ("Photos/2024"): the file of a received folder. Wins over [sortByType]. */
        subDir: String? = null,
    ): Exported? {
        if (!source.isFile) return null
        // Checked again here, whatever came before: a path from the network is never trusted.
        val inner = subDir?.takeIf { it.isNotEmpty() && GroupInfo.isSafeRelDir(it) }
        val kind = if (sortByType && inner == null) kindOf(displayName) else Kind.OTHER
        if (!treeUri.isNullOrEmpty()) {
            val tree = Uri.parse(treeUri)
            if (DownloadLocations.isUsable(context, tree)) {
                exportToTree(context, source, displayName, tree, inner ?: kind.folder)?.let { return it }
            }
        }
        if (kind != Kind.OTHER) exportToMedia(context, source, displayName, kind)?.let { return it }
        return exportToDownloads(context, source, displayName, inner)
    }

    /** True when the download location already has a folder called [name] (so a new folder needs another name). */
    fun folderExists(context: Context, treeUri: String?, name: String): Boolean {
        try {
            if (!treeUri.isNullOrEmpty()) {
                val tree = Uri.parse(treeUri)
                if (DownloadLocations.isUsable(context, tree)) {
                    val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                    return childFolder(context, tree, root, name, create = false) != null
                }
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
            val escaped = name.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'",
                arrayOf("$RELATIVE_DIR/$escaped/%"),
                null,
            )?.use { return it.moveToFirst() }
        } catch (_: Exception) {
            // cannot tell: treat the name as free
        }
        return false
    }

    private fun exportToTree(context: Context, source: File, displayName: String, tree: Uri, subFolder: String?): Exported? {
        val resolver = context.contentResolver
        return try {
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            // "Photos/2024": one folder after the other, each created when it is missing
            var inner: Uri? = null
            if (subFolder != null) {
                var at = root
                for (part in subFolder.split('/')) at = childFolder(context, tree, at, part) ?: return null
                inner = at
            }
            val parent = inner ?: root
            val doc = DocumentsContract.createDocument(resolver, parent, mimeFor(displayName), displayName) ?: return null
            try {
                val out = resolver.openOutputStream(doc) ?: throw IOException("no output stream")
                out.use { o -> source.inputStream().use { it.copyTo(o, 1 shl 20) } }
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(resolver, doc) }
                return null
            }
            source.delete()
            val label = DownloadLocations.label(tree.toString())
            Exported(doc, if (inner != null) "$label/$subFolder" else label)
        } catch (_: Exception) {
            null
        }
    }

    /** The folder [name] inside [parent] of a chosen tree: the existing one, or a new one. Null if neither works. */
    private fun childFolder(context: Context, tree: Uri, parent: Uri, name: String, create: Boolean = true): Uri? {
        val resolver = context.contentResolver
        return try {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            var found: Uri? = null
            resolver.query(children, columns, null, null, null)?.use { c ->
                while (found == null && c.moveToNext()) {
                    if (c.getString(1) == name && c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        found = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                    }
                }
            }
            found ?: if (create) DocumentsContract.createDocument(resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name) else null
        } catch (_: Exception) {
            null
        }
    }

    /** Photos, videos and music into their own media folders (Android 10+). Null: use the normal location. */
    private fun exportToMedia(context: Context, source: File, displayName: String, kind: Kind): Exported? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val dir = kind.mediaDir ?: return null
        val collection = when (kind) {
            Kind.IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            Kind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            Kind.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            Kind.OTHER -> return null
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(displayName))
            put(MediaStore.MediaColumns.RELATIVE_PATH, dir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try {
            resolver.insert(collection, values)
        } catch (_: Exception) {
            null
        } ?: return null
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("no output stream")
            out.use { o -> source.inputStream().use { it.copyTo(o, 1 shl 20) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        source.delete()
        return Exported(uri, dir)
    }

    private fun exportToDownloads(context: Context, source: File, displayName: String, subDir: String? = null): Exported? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val resolver = context.contentResolver
        val relative = if (subDir != null) "$RELATIVE_DIR/$subDir" else RELATIVE_DIR
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mimeFor(displayName))
            put(MediaStore.Downloads.RELATIVE_PATH, relative)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("no output stream")
            out.use { o -> source.inputStream().use { it.copyTo(o, 1 shl 20) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        source.delete()
        return Exported(uri, if (subDir != null) "${DownloadLocations.DEFAULT_LABEL}/$subDir" else DownloadLocations.DEFAULT_LABEL)
    }

    fun mimeFor(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}
