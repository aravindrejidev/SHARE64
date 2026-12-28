package com.share64.app.core

import com.share64.core.Direction
import com.share64.core.ErrorCode
import com.share64.core.TransferSnapshot
import com.share64.core.TransferState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class FolderActivityTest {
    @Test fun idleTimeCountsFromTheLastChange() {
        var now = 1_000L
        val a = FolderActivity { now }
        assertEquals(0L, a.idleMs(1, 111))
        now += 4_000
        assertEquals(4_000L, a.idleMs(1, 111))
        now += 6_000
        assertEquals(10_000L, a.idleMs(1, 111))
        assertEquals("progress resets it", 0L, a.idleMs(1, 222))
        now += 1_000
        assertEquals(1_000L, a.idleMs(1, 222))
    }

    @Test fun foldersAreIndependentAndForgettable() {
        var now = 0L
        val a = FolderActivity { now }
        a.idleMs(1, 1); now += 5_000; a.idleMs(2, 1)
        now += 5_000
        assertEquals(10_000L, a.idleMs(1, 1))
        assertEquals(5_000L, a.idleMs(2, 1))
        a.retainOnly(setOf(2))
        assertEquals("a forgotten folder starts again", 0L, a.idleMs(1, 1))
    }

    private fun s(id: Long, state: TransferState, done: Long) =
        TransferSnapshot(id, Direction.RECEIVE, "f", 100, done, 0, 0, state, ErrorCode.OK, "", 0, null, null)

    @Test fun theSignatureChangesWithProgress() {
        val a = FolderActivity.signature(listOf(s(1, TransferState.ACTIVE, 10)))
        assertEquals(a, FolderActivity.signature(listOf(s(1, TransferState.ACTIVE, 10))))
        assertNotEquals(a, FolderActivity.signature(listOf(s(1, TransferState.ACTIVE, 11))))
        assertNotEquals(a, FolderActivity.signature(listOf(s(1, TransferState.COMPLETED, 10))))
        assertNotEquals(a, FolderActivity.signature(listOf(s(1, TransferState.ACTIVE, 10), s(2, TransferState.OFFERED, 0))))
    }
}
