package com.share64.network

import com.share64.core.ErrorCode
import com.share64.core.NativeCrypto
import com.share64.core.PeerCheck
import com.share64.core.pairWithDevice
import com.share64.core.probeDevice
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Asks another device "who are you?" with the SHARE64 handshake (done by the native engine: key exchange
 * and identity check, protocol v2). Used to verify typed addresses, scanned QR codes and devices found by
 * a subnet sweep, and to read their names and ids.
 *
 * A check reveals nothing about this device except, for [pair], the proof that we scanned a QR code.
 */
object HandshakeProbe {
    /** [deviceId] is the id of the other device's identity key (32 hex characters). */
    data class Result(val deviceName: String, val protocolVersion: Int, val deviceId: String = "")

    sealed interface Outcome {
        data class Found(val result: Result) : Outcome

        /** [error] is [ErrorCode.AUTH] when a device answered but is not the one we expected. */
        data class Failed(val error: ErrorCode) : Outcome {
            val wrongDevice: Boolean get() = error == ErrorCode.AUTH
        }
    }

    /** How a check is carried out. The app uses the native engine; tests plug in a fake. */
    interface Backend {
        fun probe(key: ByteArray, ownName: String, host: String, port: Int, timeoutMs: Int, expectId: String): PeerCheck
        fun pair(
            key: ByteArray, ownName: String, host: String, port: Int, timeoutMs: Int, expectId: String, secret: ByteArray,
        ): PeerCheck
    }

    private object NativeBackend : Backend {
        override fun probe(key: ByteArray, ownName: String, host: String, port: Int, timeoutMs: Int, expectId: String) =
            NativeCrypto.probeDevice(key, ownName, host, port, timeoutMs, expectId)

        override fun pair(
            key: ByteArray, ownName: String, host: String, port: Int, timeoutMs: Int, expectId: String, secret: ByteArray,
        ) = NativeCrypto.pairWithDevice(key, ownName, host, port, timeoutMs, expectId, secret)
    }

    @Volatile
    internal var backend: Backend = NativeBackend

    /** Plain TCP connect, used for liveness checks. */
    fun isReachable(host: String, port: Int, timeoutMs: Int = 1_200): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
        true
    } catch (_: IOException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun outcome(check: PeerCheck): Outcome =
        if (check.ok) {
            Outcome.Found(Result(PeerTxt.sanitizeName(check.name), PeerTxt.PROTOCOL_VERSION, check.id))
        } else {
            Outcome.Failed(check.error)
        }

    /** Who is at [host]:[port]? If [expectId] is not empty, only a device with exactly that id counts. */
    fun check(
        host: String, port: Int, key: ByteArray, ownName: String,
        expectId: String = "", timeoutMs: Int = 2_500,
    ): Outcome = try {
        outcome(backend.probe(key, ownName, host, port, timeoutMs, expectId))
    } catch (_: RuntimeException) {
        Outcome.Failed(ErrorCode.INTERNAL)
    }

    /** Like [check], and proves we scanned the QR code whose pairing secret is [secret]. */
    fun pair(
        host: String, port: Int, key: ByteArray, ownName: String,
        expectId: String, secret: ByteArray, timeoutMs: Int = 2_500,
    ): Outcome = try {
        outcome(backend.pair(key, ownName, host, port, timeoutMs, expectId, secret))
    } catch (_: RuntimeException) {
        Outcome.Failed(ErrorCode.INTERNAL)
    }

    /** Returns null when nothing answers, the answer is not a SHARE64 device, or it is not who we expected. */
    fun query(
        host: String, port: Int, key: ByteArray, ownName: String = "SHARE64",
        expectId: String = "", timeoutMs: Int = 2_500,
    ): Result? = (check(host, port, key, ownName, expectId, timeoutMs) as? Outcome.Found)?.result
}
