package com.share64.network

enum class DeviceType(val wire: String) {
    PHONE("p"), TV("t"), OTHER("o");

    companion object {
        fun fromWire(s: String?): DeviceType = entries.firstOrNull { it.wire == s } ?: OTHER
    }
}

/**
 * This device, as advertised to the network. [id] is stable across restarts and IP changes: a hash of the
 * device's public key (32 hex characters), so it cannot be claimed without the key.
 */
data class LocalDevice(val id: String, val displayName: String, val type: DeviceType)

/** A discovered (or manually added) SHARE64 device. */
data class PeerDevice(
    /** Stable device id (TXT "id"), or "manual:host:port" for manually added peers. */
    val id: String,
    /** NSD instance name; empty for manual peers. */
    val serviceName: String,
    val displayName: String,
    val type: DeviceType,
    val host: String,
    val port: Int,
    val protocolVersion: Int,
    /** False when the last TCP liveness probe failed. The peer stays listed (it may come back). */
    val reachable: Boolean = true,
    val lastSeenMs: Long = 0L,
    val manual: Boolean = false,
    /**
     * The id of the device's identity key, as verified by a handshake (32 hex characters), or empty when unknown.
     * A peer with a [id] that is itself a key id (found by DNS-SD or a QR code) needs no separate value.
     */
    val deviceId: String = "",
    /** What the device announced it can do (PeerTxt.CAP_*), or [CAPS_UNKNOWN] when it was not found by discovery. */
    val caps: Int = CAPS_UNKNOWN,
) {
    /**
     * False only when the device is known to be an older SHARE64 that cannot keep a folder's structure. A device
     * added by address is not known: sending finds out, and stops with a clear message.
     */
    val supportsFolders: Boolean get() = caps == CAPS_UNKNOWN || (caps and PeerTxt.CAP_FOLDERS) != 0

    /** What a send must check the other device against: its verified key id, or the peer id when that is one. */
    val identityId: String get() = deviceId.ifEmpty { id }
}

/** [PeerDevice.caps] of a device that was not found by discovery (added by address or QR code). */
const val CAPS_UNKNOWN = -1
