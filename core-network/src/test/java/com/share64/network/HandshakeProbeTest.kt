package com.share64.network

import com.share64.core.ErrorCode
import com.share64.core.PeerCheck
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

/**
 * The handshake itself (key exchange, identity checks) is native and covered by the engine's host tests.
 * These tests cover what the Kotlin side does around it, with a fake backend.
 */
class HandshakeProbeTest {
    private val key = ByteArray(32) { it.toByte() }
    private val peerId = "0123456789abcdef0123456789abcdef"

    private class Fake(private val reply: PeerCheck) : HandshakeProbe.Backend {
        var expectId: String? = null
        var secret: ByteArray? = null
        var host: String? = null
        var paired = false

        override fun probe(key: ByteArray, ownName: String, host: String, port: Int, timeoutMs: Int, expectId: String): PeerCheck {
            this.expectId = expectId
            this.host = host
            return reply
        }

        override fun pair(
            key: ByteArray, ownName: String, host: String, port: Int, timeoutMs: Int, expectId: String, secret: ByteArray,
        ): PeerCheck {
            paired = true
            this.expectId = expectId
            this.secret = secret
            this.host = host
            return reply
        }
    }

    private var saved: HandshakeProbe.Backend? = null

    @Before fun remember() { saved = HandshakeProbe.backend }
    @After fun restore() { HandshakeProbe.backend = saved!! }

    @Test fun aSuccessfulCheckCarriesNameAndIdAndTheCurrentProtocol() {
        HandshakeProbe.backend = Fake(PeerCheck(ErrorCode.OK, peerId, "Living Room TV"))
        val r = HandshakeProbe.query("192.168.1.9", 52364, key, "Tester")!!
        assertEquals("Living Room TV", r.deviceName)
        assertEquals(peerId, r.deviceId)
        assertEquals(PeerTxt.PROTOCOL_VERSION, r.protocolVersion)
    }

    @Test fun namesAreCleanedBeforeTheyReachTheUi() {
        HandshakeProbe.backend = Fake(PeerCheck(ErrorCode.OK, peerId, "Bad\u0000Name\n"))
        assertEquals("BadName", HandshakeProbe.query("192.168.1.9", 52364, key)!!.deviceName)
    }

    @Test fun theExpectedIdIsHandedToTheHandshake() {
        val fake = Fake(PeerCheck(ErrorCode.OK, peerId, "x"))
        HandshakeProbe.backend = fake
        HandshakeProbe.query("10.0.0.2", 1234, key, expectId = peerId)
        assertEquals(peerId, fake.expectId)
        assertEquals("10.0.0.2", fake.host)
        HandshakeProbe.query("10.0.0.2", 1234, key)
        assertEquals("", fake.expectId)
    }

    @Test fun aDeviceThatIsNotTheExpectedOneIsToldApart() {
        HandshakeProbe.backend = Fake(PeerCheck(ErrorCode.AUTH, "", ""))
        val o = HandshakeProbe.check("10.0.0.2", 1234, key, "me", expectId = peerId)
        assertTrue(o is HandshakeProbe.Outcome.Failed && o.wrongDevice)
        assertNull(HandshakeProbe.query("10.0.0.2", 1234, key, expectId = peerId))
    }

    @Test fun otherFailuresAreNotMistakenForAWrongDevice() {
        for (code in listOf(ErrorCode.IO, ErrorCode.TIMEOUT, ErrorCode.PROTOCOL, ErrorCode.VERSION)) {
            HandshakeProbe.backend = Fake(PeerCheck(code, "", ""))
            val o = HandshakeProbe.check("10.0.0.2", 1234, key, "me")
            assertTrue(code.name, o is HandshakeProbe.Outcome.Failed && !o.wrongDevice)
            assertNull(code.name, HandshakeProbe.query("10.0.0.2", 1234, key))
        }
    }

    @Test fun pairingSendsTheSecretAndTheExpectedId() {
        val fake = Fake(PeerCheck(ErrorCode.OK, peerId, "Scanned"))
        HandshakeProbe.backend = fake
        val secret = ByteArray(16) { (it + 1).toByte() }
        val o = HandshakeProbe.pair("192.168.1.9", 52364, key, "me", peerId, secret)
        assertTrue(o is HandshakeProbe.Outcome.Found)
        assertTrue(fake.paired)
        assertEquals(peerId, fake.expectId)
        assertTrue(secret.contentEquals(fake.secret!!))
    }

    @Test fun aCrashingBackendNeverEscapes() {
        HandshakeProbe.backend = object : HandshakeProbe.Backend {
            override fun probe(key: ByteArray, ownName: String, host: String, port: Int, timeoutMs: Int, expectId: String): PeerCheck =
                throw UnsatisfiedLinkError("native library missing").let { IllegalStateException("boom") }

            override fun pair(
                key: ByteArray, ownName: String, host: String, port: Int, timeoutMs: Int, expectId: String, secret: ByteArray,
            ): PeerCheck = throw IllegalStateException("boom")
        }
        assertNull(HandshakeProbe.query("10.0.0.2", 1234, key))
        assertTrue(HandshakeProbe.pair("10.0.0.2", 1234, key, "me", peerId, ByteArray(16)) is HandshakeProbe.Outcome.Failed)
    }

    @Test fun reachabilityCheck() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        assertTrue(HandshakeProbe.isReachable("127.0.0.1", port, 1000))
        server.close()
        assertFalse(HandshakeProbe.isReachable("127.0.0.1", port, 1000))
    }
}
