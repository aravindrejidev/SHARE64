package com.share64.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockedDevicesTest {
    private class MemoryStore(var text: String? = null) : PairedDevices.Store {
        override fun load(): String? = text
        override fun save(text: String) { this.text = text }
    }

    private val a = "0123456789abcdef0123456789abcdef"
    private val b = "fedcba9876543210fedcba9876543210"

    @Test fun aBlockedDeviceStaysBlockedAfterARestart() {
        val store = MemoryStore()
        assertTrue(BlockedDevices(store).add(a, "Noisy phone", nowMs = 7))
        val again = BlockedDevices(store)
        assertTrue(again.isBlocked(a))
        assertFalse(again.isBlocked(b))
        assertEquals(listOf(BlockedDevice(a, "Noisy phone", 7)), again.devices.value)
    }

    @Test fun blockingTwiceOnlyRenames() {
        val p = BlockedDevices(MemoryStore())
        assertTrue(p.add(a, "Old", nowMs = 1))
        assertFalse(p.add(a, "New", nowMs = 2))
        assertEquals(listOf(BlockedDevice(a, "New", 1)), p.devices.value)
    }

    @Test fun unblockingForgetsTheDeviceForGood() {
        val store = MemoryStore()
        val p = BlockedDevices(store)
        p.add(a, "A"); p.add(b, "B")
        p.remove(a)
        assertFalse(p.isBlocked(a))
        assertTrue(p.isBlocked(b))
        assertFalse(BlockedDevices(store).isBlocked(a))
        p.remove(a) // unknown: no harm
        assertEquals(1, p.devices.value.size)
    }

    @Test fun onlyRealDeviceIdsAreAccepted() {
        val p = BlockedDevices(MemoryStore())
        assertFalse(p.add("manual:192.168.1.5:8080", "x"))
        assertFalse(p.add("ABCDEF", "x"))
        assertFalse(p.add("", "x"))
        assertTrue(p.devices.value.isEmpty())
    }

    @Test fun namesWithTabsAndNewlinesCannotBreakTheStoredList() {
        val store = MemoryStore()
        val p = BlockedDevices(store)
        p.add(a, "Bad\tname\nwith lines", nowMs = 3)
        p.add(b, "Fine", nowMs = 4)
        val again = BlockedDevices(store).devices.value
        assertEquals(2, again.size)
        assertEquals(a, again[0].id)
        assertEquals("Fine", again[1].name)
    }

    @Test fun garbageInTheStoreIsIgnored() {
        val store = MemoryStore("nonsense\n\t\t\nzzzz\t12\tx\n$a\tnotanumber\tx\n$b\t5\tGood")
        val p = BlockedDevices(store)
        assertEquals(listOf(BlockedDevice(b, "Good", 5)), p.devices.value)
    }
}
