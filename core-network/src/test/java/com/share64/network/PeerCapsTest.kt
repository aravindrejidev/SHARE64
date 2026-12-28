package com.share64.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerCapsTest {
    private fun bytes(m: Map<String, String>) = m.mapValues { it.value.toByteArray() }
    private val base = mapOf("id" to "0123456789abcdef0123456789abcdef", "n" to "Phone", "t" to "phone", "v" to "2")

    @Test fun thisVersionAnnouncesFolders() {
        val local = LocalDevice("0123456789abcdef0123456789abcdef", "Phone", DeviceType.PHONE)
        val txt = PeerTxt.encode(local)
        assertEquals(PeerTxt.LOCAL_CAPS.toString(), txt["c"])
        assertTrue(PeerTxt.decode(bytes(txt))!!.caps and PeerTxt.CAP_FOLDERS != 0)
    }

    @Test fun anOlderVersionAnnouncesNothing() {
        assertEquals(0, PeerTxt.decode(bytes(base))!!.caps)
        assertEquals(0, PeerTxt.decode(bytes(base + ("c" to "junk")))!!.caps)
        assertEquals(0, PeerTxt.decode(bytes(base + ("c" to "-5")))!!.caps)
    }

    private fun peer(caps: Int) = PeerDevice("id", "", "X", DeviceType.PHONE, "10.0.0.2", 1234, 2, caps = caps)

    @Test fun foldersAreOnlyBlockedForKnownOldDevices() {
        assertFalse("an older SHARE64 found by discovery", peer(0).supportsFolders)
        assertTrue(peer(PeerTxt.CAP_FOLDERS).supportsFolders)
        assertTrue("a device added by address is checked when sending", peer(CAPS_UNKNOWN).supportsFolders)
        assertTrue(PeerDevice("id", "", "X", DeviceType.PHONE, "h", 1, 2).supportsFolders)
    }
}
