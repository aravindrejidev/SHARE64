package com.share64.app.core

import android.content.Context
import com.share64.core.GroupInfo

/** Where the files of a received folder go: one folder under the download location, named after the sent one. */
object FolderSaving {
    private const val PREFS = "share64_folders"
    private const val KEEP_MS = 7L * 24 * 60 * 60 * 1000

    /** [base], or "base (2)", "base (3)" ... the first name that [taken] says is free. */
    fun uniqueName(base: String, taken: (String) -> Boolean): String {
        if (!taken(base)) return base
        for (n in 2..999) {
            val candidate = "$base ($n)"
            if (!taken(candidate)) return candidate
        }
        return "$base (${System.currentTimeMillis()})"
    }

    /** "Photos/2024/trip" from the folder name and the file's place inside it (empty for the top level). */
    fun subDir(folderName: String, relDir: String): String = if (relDir.isEmpty()) folderName else "$folderName/$relDir"

    /**
     * The folder name this folder is saved under. It is chosen when the first file is saved (a name that is not
     * used yet, so a second "Photos" becomes "Photos (2)") and then kept for every other file of the same folder,
     * also after the app restarted. Never throws.
     */
    @Synchronized
    fun targetName(context: Context, peerId: String, group: GroupInfo, treeUri: String?): String {
        val key = "$peerId/${group.id}"
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        try {
            prefs.getString(key, null)?.substringAfter('|', "")?.takeIf { GroupInfo.isSafeName(it) }?.let { return it }
            val name = uniqueName(group.name) { FileExporter.folderExists(context, treeUri, it) }
            val now = System.currentTimeMillis()
            val edit = prefs.edit()
            for ((k, v) in prefs.all) {
                val t = (v as? String)?.substringBefore('|')?.toLongOrNull()
                if (t == null || now - t > KEEP_MS) edit.remove(k)
            }
            edit.putString(key, "$now|$name").apply()
            return name
        } catch (_: Exception) {
            return group.name
        }
    }
}
