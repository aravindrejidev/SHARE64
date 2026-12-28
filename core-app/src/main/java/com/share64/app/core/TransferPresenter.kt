package com.share64.app.core

import com.share64.core.Direction
import com.share64.core.ErrorCode
import com.share64.core.TransferSnapshot
import com.share64.core.TransferState
import java.util.Locale

/** What a transfer row shows. Pure data, shared by the phone and TV UIs. */
data class TransferItem(
    val id: Long,
    val title: String,
    val isSend: Boolean,
    val state: TransferState,
    val progress: Float,
    val indeterminate: Boolean,
    val status: String,
    val detail: String,
    val canCancel: Boolean,
    val canDismiss: Boolean,
    val canOpen: Boolean,
    /** Not 0: this row stands for a whole folder (all its files), and this is the folder's id. */
    val groupId: Long = 0L,
)

object TransferPresenter {

    /** Running work first (newest first), then finished entries (newest first). */
    fun order(all: Collection<TransferSnapshot>): List<TransferSnapshot> {
        val newestFirst = all.reversed() // the engine keeps first-seen order
        val (running, finished) = newestFirst.partition { !it.state.isTerminal }
        return running + finished
    }

    /**
     * The rows to show: single files as they are, and the files of one folder merged into one row. Running work
     * first, then finished entries, each newest first.
     *
     * [sendingFolders]: ids of folders that are still being fed to the engine. [idleMs]: how long a folder has
     * been quiet (see [FolderActivity]); a received folder that is quiet and incomplete counts as stopped.
     */
    fun items(
        all: Collection<TransferSnapshot>,
        openable: (Long) -> Boolean,
        savedTo: (Long) -> String?,
        sendingFolders: Set<Long> = emptySet(),
        idleMs: (Long) -> Long = { 0L },
        locale: Locale = Locale.getDefault(),
    ): List<TransferItem> {
        val byGroup = HashMap<Pair<Direction, Long>, ArrayList<TransferSnapshot>>()
        for (s in all) s.group?.let { byGroup.getOrPut(s.direction to it.id) { ArrayList() }.add(s) }
        val out = ArrayList<TransferItem>()
        val doneGroups = HashSet<Pair<Direction, Long>>()
        for (s in all.reversed()) { // newest first
            val g = s.group
            if (g == null) {
                out += present(s, openable(s.id), locale, savedTo(s.id))
            } else if (doneGroups.add(s.direction to g.id)) {
                val members = byGroup[s.direction to g.id].orEmpty()
                // a file is saved under ".../Photos/2024"; the row says where the folder is: ".../Photos"
                val last = members.last()
                val place = savedTo(last.id)?.let { loc ->
                    val rel = last.group?.relDir.orEmpty()
                    if (rel.isNotEmpty() && loc.endsWith("/$rel")) loc.removeSuffix("/$rel") else loc
                }
                out += presentFolder(members, g.id in sendingFolders, idleMs(g.id), locale, place)
            }
        }
        val (running, finished) = out.partition { !it.state.isTerminal }
        return running + finished
    }

    /** How long a received folder may be quiet, with files still missing, before it is shown as stopped. */
    const val FOLDER_IDLE_MS = 30_000L

    /** One row for all the files of a folder. [members] are the transfers seen so far (more may still come). */
    fun presentFolder(
        members: List<TransferSnapshot>,
        sendingLeft: Boolean,
        idleMs: Long,
        locale: Locale = Locale.getDefault(),
        savedTo: String? = null,
    ): TransferItem {
        val g = members.first { it.group != null }.group!!
        val send = members.first().direction == Direction.SEND
        val total = g.files
        var done = 0
        var failed = 0
        var cancelled = 0
        var offered = 0
        var running = 0
        var retrying = 0
        var doneBytes = 0L
        var speed = 0L
        var firstError: TransferSnapshot? = null
        for (m in members) {
            when (m.state) {
                TransferState.COMPLETED -> { done++; doneBytes += m.totalBytes }
                TransferState.FAILED -> { failed++; doneBytes += m.doneBytes; if (firstError == null) firstError = m }
                TransferState.CANCELLED -> { cancelled++; doneBytes += m.doneBytes }
                TransferState.OFFERED -> offered++
                TransferState.ACTIVE -> { running++; doneBytes += m.doneBytes; speed += m.bytesPerSecond }
                TransferState.RETRYING, TransferState.INTERRUPTED -> { running++; retrying++; doneBytes += m.doneBytes }
            }
        }
        val finishedFiles = done + failed + cancelled
        // a cancelled file means the folder was cancelled (by us or by the sender): nothing more is coming
        val moreComing = sendingLeft || (!send && finishedFiles < total && cancelled == 0 && idleMs < FOLDER_IDLE_MS)
        val verb = if (send) "Sending" else "Receiving"
        val size = Formatting.bytes(g.bytes, locale)
        val fraction = when {
            g.bytes > 0 -> (doneBytes.toFloat() / g.bytes.toFloat()).coerceIn(0f, 1f)
            total > 0 -> (finishedFiles.toFloat() / total).coerceIn(0f, 1f)
            else -> 0f
        }

        val state: TransferState
        val status: String
        var detail = "$total files · $size"
        when {
            offered > 0 && offered == members.size && !sendingLeft -> {
                state = TransferState.OFFERED
                status = "Waiting for your answer"
            }
            running > 0 || offered > 0 || (moreComing && finishedFiles < total) -> {
                state = if (running > 0 && retrying == running) TransferState.RETRYING else TransferState.ACTIVE
                status = if (state == TransferState.RETRYING) "Connection lost — reconnecting" else buildString {
                    append(verb).append(" · ").append(finishedFiles.coerceAtMost(total)).append(" of ").append(total).append(" files")
                    if (speed > 0) append(" · ").append(Formatting.speed(speed, locale))
                    val eta = Formatting.eta(g.bytes - doneBytes, speed)
                    if (eta != null) append(" · ").append(eta).append(" left")
                }
                detail = "${Formatting.bytes(doneBytes, locale)} of $size" + if (failed > 0) " · $failed failed" else ""
            }
            done >= total -> {
                state = TransferState.COMPLETED
                status = if (send) "Folder sent and verified" else "Folder received and verified"
                detail = "$total files · $size" + if (!send && savedTo != null) " · Saved to $savedTo" else ""
            }
            cancelled > 0 && failed == 0 -> {
                state = TransferState.CANCELLED
                status = "Cancelled"
                detail = "$done of $total files were done"
            }
            else -> {
                state = TransferState.FAILED
                val why = firstError?.let { folderErrorText(it, send) }
                status = why ?: "Stopped after $done of $total files"
                detail = "$done of $total files done" + if (failed > 0) " · $failed failed" else ""
            }
        }
        return TransferItem(
            id = g.id,
            title = g.name,
            isSend = send,
            state = state,
            progress = if (state == TransferState.COMPLETED) 1f else fraction,
            indeterminate = state == TransferState.RETRYING || (state == TransferState.ACTIVE && doneBytes == 0L && speed == 0L),
            status = status,
            detail = detail,
            canCancel = !state.isTerminal && state != TransferState.OFFERED,
            canDismiss = state.isTerminal,
            canOpen = false,
            groupId = g.id,
        )
    }

    private fun folderErrorText(m: TransferSnapshot, send: Boolean): String = when {
        m.error == ErrorCode.VERSION && m.message.contains("folders", ignoreCase = true) ->
            "Update SHARE64 on the other device to send it folders"
        m.error == ErrorCode.REJECTED -> if (send) "The other device declined the folder" else "The folder was declined"
        else -> errorText(m.error, m.message)
    }

    fun present(
        s: TransferSnapshot,
        openable: Boolean,
        locale: Locale = Locale.getDefault(),
        savedTo: String? = null,
    ): TransferItem {
        val send = s.direction == Direction.SEND
        val verb = if (send) "Sending" else "Receiving"
        val size = Formatting.bytes(s.totalBytes, locale)
        val progressText = "${Formatting.bytes(s.doneBytes, locale)} of $size"

        val status: String
        var detail = ""
        when (s.state) {
            TransferState.OFFERED -> {
                status = "Waiting for your answer"
                detail = size
            }
            TransferState.ACTIVE -> {
                if (s.doneBytes == 0L && s.bytesPerSecond == 0L) {
                    status = if (send) "Connecting…" else "Starting…"
                } else {
                    val eta = Formatting.eta(s.totalBytes - s.doneBytes, s.bytesPerSecond)
                    status = buildString {
                        append(verb)
                        if (s.bytesPerSecond > 0) append(" · ").append(Formatting.speed(s.bytesPerSecond, locale))
                        if (eta != null) append(" · ").append(eta).append(" left")
                    }
                }
                detail = progressText
            }
            TransferState.RETRYING -> {
                // "network lost": Android reported the Wi-Fi / hotspot gone; the sender is waiting for it.
                status = if (networkLost(s.message)) "Waiting for the network…" else "Connection lost — reconnecting"
                detail = if (s.verifiedBytes > 0) "Resuming from ${Formatting.bytes(s.verifiedBytes, locale)}" else "Attempt ${maxOf(s.attempt, 1)}"
            }
            TransferState.INTERRUPTED -> {
                status = if (networkLost(s.message)) "Network lost — waiting for the sender" else "Connection lost — waiting for the sender"
                detail = "Kept ${Formatting.bytes(s.verifiedBytes, locale)} so far"
            }
            TransferState.COMPLETED -> {
                status = if (send) "Sent and verified" else "Received and verified"
                detail = if (!send && savedTo != null) "$size · Saved to $savedTo" else size
            }
            TransferState.FAILED -> {
                status = errorText(s.error, s.message)
                detail = if (s.verifiedBytes > 0) "Transferred ${Formatting.bytes(s.verifiedBytes, locale)} before stopping" else size
            }
            TransferState.CANCELLED -> {
                status = "Cancelled"
                detail = s.message.takeIf { it.isNotBlank() && !it.equals("cancelled", ignoreCase = true) }
                    ?.replaceFirstChar { it.uppercase() }.orEmpty()
            }
        }

        val determinate = s.state == TransferState.ACTIVE || s.state == TransferState.RETRYING ||
            s.state == TransferState.INTERRUPTED
        return TransferItem(
            id = s.id,
            title = s.name.ifBlank { "File" },
            isSend = send,
            state = s.state,
            progress = if (s.state == TransferState.COMPLETED) 1f else s.fraction,
            indeterminate = (s.state == TransferState.ACTIVE && s.doneBytes == 0L && s.bytesPerSecond == 0L) ||
                s.state == TransferState.RETRYING,
            status = status,
            detail = detail,
            canCancel = !s.state.isTerminal && s.state != TransferState.OFFERED,
            canDismiss = s.state.isTerminal,
            canOpen = !send && s.state == TransferState.COMPLETED && openable,
        )
    }

    private fun networkLost(message: String) = message.startsWith("network", ignoreCase = true)

    fun errorText(error: ErrorCode, message: String): String = when (error) {
        ErrorCode.REJECTED -> "The other device declined the file"
        ErrorCode.DISK_FULL -> "Not enough free storage"
        ErrorCode.TIMEOUT ->
            if (networkLost(message)) "No network for too long — send it again to continue where it stopped"
            else "The other device stopped responding"
        ErrorCode.HASH_MISMATCH -> "Data kept arriving corrupted"
        ErrorCode.BUSY -> "The other device is busy"
        ErrorCode.BAD_NAME -> "Invalid file name"
        ErrorCode.VERSION -> "Update SHARE64 on the other device: it needs the new encrypted version"
        ErrorCode.AUTH -> "The other device could not prove who it is, so nothing was sent"
        ErrorCode.NOT_FOUND -> "This file can't be read"
        ErrorCode.CANCELLED -> "Cancelled"
        ErrorCode.PROTOCOL, ErrorCode.INTERNAL -> message.ifBlank { "Unexpected error" }
        ErrorCode.IO, ErrorCode.OK -> message.ifBlank { "Network or file error" }
    }
}
