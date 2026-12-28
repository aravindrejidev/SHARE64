package com.share64.core

enum class Direction { SEND, RECEIVE }

enum class EventKind {
    STARTED, PROGRESS, RETRYING, COMPLETED, FAILED, CANCELLED, INCOMING_OFFER, LISTENING, INTERRUPTED,

    /** A device finished a handshake with our receiver. [TransferEvent.name] = its IPv4 address, [TransferEvent.message] = its name. */
    PEER_SEEN,

    /** A device proved it scanned our pairing code. Same fields as [PEER_SEEN]; [TransferEvent.peerId] is its identity. */
    PAIRED
}

/**
 * A device that just contacted our receiver (a QR scan, a transfer), seen from its IP. [id] is the id of its
 * identity key (32 hex characters; empty if unknown), [trusted] whether it is one of our paired devices.
 */
data class SeenPeer(val ip: String, val name: String, val id: String = "", val trusted: Boolean = false)

/** A device that scanned our pairing code and proved it: it is now trusted. */
data class PairedPeer(val ip: String, val name: String, val id: String)

enum class ErrorCode(val code: Int) {
    OK(0), IO(1), PROTOCOL(2), HASH_MISMATCH(3), REJECTED(4), CANCELLED(5), DISK_FULL(6),
    TIMEOUT(7), BUSY(8), BAD_NAME(9), VERSION(10), NOT_FOUND(11), INTERNAL(12),

    /** The other device is not who it claimed to be (wrong identity, or a wrong pairing proof). */
    AUTH(13);

    companion object {
        fun from(code: Int): ErrorCode = entries.firstOrNull { it.code == code } ?: INTERNAL
    }
}

/**
 * The folder a file belongs to. One folder send is many transfers (one per file) that share [id]; [files] and
 * [bytes] describe the whole folder, [name] is the folder's own name and [relDir] the file's place inside it
 * ("2024/trip", empty for the top level). Anything that arrives from the network has already been cleaned by the
 * engine, but whoever builds a path from it must check it again with [isSafeRelDir].
 */
data class GroupInfo(val id: Long, val files: Int, val bytes: Long, val name: String, val relDir: String = "") {
    companion object {
        private const val US = '\u001f'

        /** Parses the engine's "id US files US bytes US name US relDir"; null for an empty or malformed value. */
        fun parse(s: String?): GroupInfo? {
            if (s.isNullOrEmpty()) return null
            val parts = s.split(US, limit = 5)
            if (parts.size != 5) return null
            val id = parts[0].toLongOrNull() ?: return null
            val files = parts[1].toIntOrNull() ?: return null
            val bytes = parts[2].toLongOrNull() ?: return null
            if (id == 0L || files <= 0 || bytes < 0 || parts[3].isEmpty()) return null
            if (!isSafeName(parts[3]) || !isSafeRelDir(parts[4])) return null
            return GroupInfo(id, files, bytes, parts[3], parts[4])
        }

        /** One path part: not empty, not "." or "..", no separators, no control characters. */
        fun isSafeName(part: String): Boolean =
            part.isNotEmpty() && part != "." && part != ".." && part.none { it == '/' || it == '\\' || it.isISOControl() }

        /** A folder-relative path: empty, or parts joined by "/" that are all safe, with a sane length and depth. */
        fun isSafeRelDir(path: String): Boolean {
            if (path.isEmpty()) return true
            if (path.length > 1024) return false
            val parts = path.split('/')
            return parts.size <= 24 && parts.all { isSafeName(it) }
        }
    }
}

/** Raw event from the native engine. Best-effort stream: use [TransferEngine.transfers] for UI state. */
data class TransferEvent(
    val kind: EventKind,
    val transferId: Long,
    val direction: Direction,
    val error: ErrorCode,
    val attempt: Int,
    val totalBytes: Long,
    /** Bytes on the wire (smooth progress). */
    val doneBytes: Long,
    /** Bytes confirmed by per-chunk SHA-256 + receiver ACK. */
    val verifiedBytes: Long,
    val bytesPerSecond: Long,
    /** File name; for a receiver COMPLETED event this is the saved absolute path. */
    val name: String,
    /** INCOMING_OFFER: sender device. COMPLETED: root SHA-256 hex. FAILED/INTERRUPTED: detail. */
    val message: String,
    /** Receiver events: id of the other device's identity key (32 hex characters), or empty. */
    val peerId: String = "",
    /** Receiver events: the other device is one of our paired devices. */
    val trusted: Boolean = false,
    /** Receiver events that start a transfer: the folder the file belongs to, if any. */
    val group: GroupInfo? = null,
)

enum class TransferState {
    OFFERED, ACTIVE, RETRYING, INTERRUPTED, COMPLETED, FAILED, CANCELLED;

    val isTerminal: Boolean get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

data class TransferSnapshot(
    val id: Long,
    val direction: Direction,
    val name: String,
    val totalBytes: Long,
    val doneBytes: Long,
    val verifiedBytes: Long,
    val bytesPerSecond: Long,
    val state: TransferState,
    val error: ErrorCode,
    val message: String,
    val attempt: Int,
    /** Receiver only, once COMPLETED: absolute path of the finished file. */
    val savedPath: String?,
    /** Sender device name for an incoming offer. */
    val peerName: String?,
    /** Incoming offer: id of the sender's identity key, or null if unknown. */
    val peerId: String? = null,
    /** Incoming offer: the sender is one of our paired devices. */
    val trusted: Boolean = false,
    /** The folder this file belongs to (both directions), or null for a single file. */
    val group: GroupInfo? = null,
) {
    val fraction: Float
        get() = if (totalBytes <= 0L) 0f else (doneBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
}
