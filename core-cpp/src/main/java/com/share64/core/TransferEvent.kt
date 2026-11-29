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
) {
    val fraction: Float
        get() = if (totalBytes <= 0L) 0f else (doneBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
}
