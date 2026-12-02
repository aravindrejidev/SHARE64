package com.share64.app.core

import java.io.File

/**
 * Keeps received texts on disk (in the app's private storage) until they are dismissed, so a text is not
 * lost if the system stops the app before the person has looked at it. One small file per note.
 */
class NoteStore(private val dir: File) {
    /** Notes on disk, newest first. Damaged files are removed. */
    fun load(): List<ReceivedNote> {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) } ?: return emptyList()
        val notes = ArrayList<ReceivedNote>()
        for (f in files) {
            val note = runCatching { parse(f) }.getOrNull()
            if (note == null) f.delete() else notes += note
        }
        return notes.sortedByDescending { it.atMs }
    }

    fun save(note: ReceivedNote) {
        dir.mkdirs()
        val sender = note.sender.replace('\n', ' ').replace('\r', ' ')
        val tmp = File(dir, "${note.id}.tmp")
        tmp.writeText("$MAGIC\n${note.atMs}\n$sender\n${note.text}", Charsets.UTF_8)
        tmp.renameTo(File(dir, "${note.id}$SUFFIX"))
    }

    fun delete(id: Long) {
        File(dir, "$id$SUFFIX").delete()
    }

    /** Keeps the newest [keep] notes and deletes the rest. */
    fun prune(keep: Int) {
        load().drop(keep).forEach { delete(it.id) }
    }

    private fun parse(f: File): ReceivedNote? {
        val id = f.name.removeSuffix(SUFFIX).toLongOrNull() ?: return null
        val text = f.readText(Charsets.UTF_8)
        val parts = text.split('\n', limit = 4)
        if (parts.size < 4 || parts[0] != MAGIC) return null
        val at = parts[1].toLongOrNull() ?: return null
        if (parts[3].isEmpty()) return null
        return ReceivedNote(id, parts[2], parts[3], at)
    }

    private companion object {
        const val MAGIC = "SHARE64NOTE1"
        const val SUFFIX = ".note"
    }
}
