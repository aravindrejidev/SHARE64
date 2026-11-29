package com.share64.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairedDevicesTest {
    private class MemoryStore(var text: String? = null) : PairedDevices.Store {
        override fun load(): String? = text
        override fun save(text: String) { this.text = text }
    }

    private val a = "0123456789abcdef0123456789abcdef"
    private val b = "fedcba9876543210fedcba9876543210"

    @Test fun addingADeviceMakesItPairedAndKeepsItAcrossRestarts() {
        val store = MemoryStore()
        val first = PairedDevices(store)
        assertTrue(first.add(a, "Pixel 8", nowMs = 1000))
        assertTrue(first.isPaired(a))
        assertFalse(first.isPaired(b))
        val second = PairedDevices(store)   // "restart"
        assertEquals(listOf(PairedDevice(a, "Pixel 8", 1000)), second.devices.value)
        assertEquals(setOf(a), second.ids)
    }

    @Test fun pairingTheSameDeviceAgainOnlyRenamesIt() {
        val p = PairedDevices(MemoryStore())
        assertTrue(p.add(a, "Old name", nowMs = 5))
        assertFalse(p.add(a, "New name", nowMs = 99))
        assertEquals(listOf(PairedDevice(a, "New name", 5)), p.devices.value)
    }

    @Test fun removingForgetsTheDevice() {
        val store = MemoryStore()
        val p = PairedDevices(store)
        p.add(a, "A")
        p.add(b, "B")
        p.remove(a)
        assertEquals(setOf(b), p.ids)
        assertEquals(setOf(b), PairedDevices(store).ids)
        p.remove("not-there")   // no crash, no change
        assertEquals(setOf(b), p.ids)
    }

    @Test fun onlyRealKeyIdsAreAccepted() {
        val p = PairedDevices(MemoryStore())
        assertFalse(p.add("scan:192.168.1.5:52364", "X"))
        assertFalse(p.add("manual:host:1", "X"))
        assertFalse(p.add(a.uppercase(), "X"))
        assertTrue(p.devices.value.isEmpty())
    }

    @Test fun namesAreCleanedAndNeverBreakTheFormat() {
        val store = MemoryStore()
        val p = PairedDevices(store)
        p.add(a, "Evil\tName\nwith\u0000controls")
        val reloaded = PairedDevices(store).devices.value.single()
        assertEquals(a, reloaded.id)
        assertFalse(reloaded.name.contains('\t') || reloaded.name.contains('\n'))
        p.add(b, "   ")
        assertEquals("Device", PairedDevices(store).devices.value.first { it.id == b }.name)
    }

    @Test fun aDamagedFileLosesOnlyTheDamagedLines() {
        val good = "$a\t12\tGood"
        val store = MemoryStore("garbage\n$good\n$b\tnot-a-number\tX\n\n$a\t99\tDuplicate")
        val p = PairedDevices(store)
        assertEquals(listOf(PairedDevice(a, "Good", 12)), p.devices.value)
    }

    @Test fun anEmptyOrMissingFileMeansNobodyIsPaired() {
        assertTrue(PairedDevices(MemoryStore(null)).devices.value.isEmpty())
        assertTrue(PairedDevices(MemoryStore("")).devices.value.isEmpty())
    }
}
