package com.share64.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SpaceCheckTest {
    private val mb = 1024L * 1024

    @Test fun theNeededBytesFollowTheEnginesRule() {
        // the file + the 64-byte resume header + 32 bytes of hash per 2 MB chunk
        assertEquals(0L, SpaceCheck.bytesNeeded(0))
        assertEquals(1L + 64 + 32, SpaceCheck.bytesNeeded(1))
        assertEquals(2 * mb + 64 + 32, SpaceCheck.bytesNeeded(2 * mb))
        assertEquals(2 * mb + 1 + 64 + 64, SpaceCheck.bytesNeeded(2 * mb + 1))
        assertEquals(100 * mb + 64 + 50 * 32, SpaceCheck.bytesNeeded(100 * mb))
    }

    @Test fun aFileThatFitsIsNotAShortage() {
        assertNull(SpaceCheck.shortage(10 * mb, free = 10 * mb + 1000, reserved = false))
        assertNull(SpaceCheck.shortage(10 * mb, free = 10 * mb + 64 + 5 * 32, reserved = false))
    }

    @Test fun aFileThatDoesNotFitSaysWhatIsMissing() {
        val s = SpaceCheck.shortage(10 * mb, free = 5 * mb, reserved = false)
        assertEquals(SpaceCheck.Shortage(SpaceCheck.bytesNeeded(10 * mb), 5 * mb), s)
        // one byte short is still short
        val needed = SpaceCheck.bytesNeeded(10 * mb)
        assertTrue(SpaceCheck.shortage(10 * mb, free = needed - 1, reserved = false) != null)
        assertNull(SpaceCheck.shortage(10 * mb, free = needed, reserved = false))
    }

    @Test fun unknownFreeSpaceNeverWarns() {
        assertNull(SpaceCheck.shortage(1000 * mb, free = -1, reserved = false))
    }

    @Test fun aResumedTransferAlreadyHoldsItsSpace() {
        // the partial file of an interrupted transfer was created at full size: nothing more is needed
        assertNull(SpaceCheck.shortage(1000 * mb, free = 0, reserved = true))
    }

    @Test fun thePartialFileIsNamedAfterTheIdsLittleEndianBytes() {
        val dir = File("/tmp/received")
        assertEquals("/tmp/received/.share64/0807060504030201.part", SpaceCheck.partFile(dir, 0x0102030405060708L).path)
        assertEquals("/tmp/received/.share64/0100000000000000.part", SpaceCheck.partFile(dir, 1L).path)
        assertEquals("/tmp/received/.share64/ffffffffffffffff.part", SpaceCheck.partFile(dir, -1L).path)
    }

    @Test fun theMessageNamesBothSizes() {
        val text = SpaceCheck.describe(SpaceCheck.Shortage(3 * 1024 * mb, 512 * mb))
        assertTrue(text, text.startsWith("Not enough free space"))
        assertTrue(text, text.contains("3") && text.contains("512"))
    }
}
