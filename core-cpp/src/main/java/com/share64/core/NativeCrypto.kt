package com.share64.core

/**
 * Device identity and peer checks that need no running engine. The heavy lifting (key exchange,
 * encryption) is in the native engine; these are the few calls the app makes around it.
 *
 * A device's identity is a 32-byte private key generated once and kept private. Its public face is the
 * device id: a 128-bit hash of the matching public key, written as 32 hex characters. An id seen in DNS-SD
 * or in a QR code therefore commits to a key, and a device that cannot prove that key is refused.
 */
object NativeCrypto {
    init {
        System.loadLibrary("share64_core")
    }

    /** A new random identity key (32 bytes), or null if the system has no secure random source. */
    external fun generatePrivateKey(): ByteArray?

    /** The device id (32 hex characters) of the identity with this private key. */
    external fun deviceId(privateKey: ByteArray): String?

    /** Native half of [probe]: `[error code, id, name]`. */
    external fun probe(
        privateKey: ByteArray, ownName: String, host: String, port: Int, timeoutMs: Int, expectId: String,
    ): Array<String?>?

    /** Native half of [pair]: `[error code, id, name]`. */
    external fun pair(
        privateKey: ByteArray, ownName: String, host: String, port: Int, timeoutMs: Int, expectId: String, secret: ByteArray,
    ): Array<String?>?
}

/** Outcome of [NativeCrypto.probe] / [NativeCrypto.pair]. */
data class PeerCheck(val error: ErrorCode, val id: String, val name: String) {
    val ok: Boolean get() = error == ErrorCode.OK

    companion object {
        fun from(raw: Array<String?>?): PeerCheck {
            if (raw == null || raw.isEmpty()) return PeerCheck(ErrorCode.INTERNAL, "", "")
            val code = ErrorCode.from(raw[0]?.toIntOrNull() ?: ErrorCode.INTERNAL.code)
            return PeerCheck(code, raw.getOrNull(1).orEmpty(), raw.getOrNull(2).orEmpty())
        }
    }
}

/**
 * Connects to [host]:[port], learns who is there (their device id and name) and disconnects. Nothing about
 * this device is revealed. If [expectId] is not empty the device must have exactly that id, or the result is
 * [ErrorCode.AUTH].
 */
fun NativeCrypto.probeDevice(
    privateKey: ByteArray, ownName: String, host: String, port: Int, timeoutMs: Int, expectId: String = "",
): PeerCheck = PeerCheck.from(probe(privateKey, ownName, host, port, timeoutMs, expectId))

/**
 * Like [probeDevice], but also proves we scanned the other device's pairing code ([secret], from its QR code),
 * so it learns it can trust us. The other device's id is verified the same way.
 */
fun NativeCrypto.pairWithDevice(
    privateKey: ByteArray, ownName: String, host: String, port: Int, timeoutMs: Int, expectId: String, secret: ByteArray,
): PeerCheck = PeerCheck.from(pair(privateKey, ownName, host, port, timeoutMs, expectId, secret))
