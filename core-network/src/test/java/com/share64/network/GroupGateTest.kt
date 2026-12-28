package com.share64.network

import com.share64.core.Direction
import com.share64.core.ErrorCode
import com.share64.core.GroupInfo
import com.share64.core.TransferSnapshot
import com.share64.core.TransferState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupGateTest {
    private val mb = 1024L * 1024

    private fun offer(id: Long, peer: String? = "peerA", group: GroupInfo? = GroupInfo(7, 3, 30 * mb, "Photos", "a"), size: Long = 10 * mb) =
        TransferSnapshot(id, Direction.RECEIVE, "f$id.jpg", size, 0, 0, 0, TransferState.OFFERED, ErrorCode.OK, "", 0, null, "Phone", peer, false, group)

    @Test fun anUnansweredFolderAsksTheFirstTime() {
        assertEquals(GroupGate.Reaction.ASK, GroupGate().react(offer(1)))
    }

    @Test fun singleFilesAreNeverDecidedHere() {
        val gate = GroupGate()
        assertEquals(GroupGate.Reaction.ASK, gate.react(offer(1, group = null)))
        assertFalse(gate.accept(offer(1, group = null)))
    }

    @Test fun afterYesTheNextFilesOfTheFolderAreAccepted() {
        val gate = GroupGate()
        assertTrue(gate.accept(offer(1)))
        assertEquals(GroupGate.Reaction.ACCEPT, gate.react(offer(1)))
        assertEquals(GroupGate.Reaction.ACCEPT, gate.react(offer(2)))
        assertEquals(GroupGate.Reaction.ACCEPT, gate.react(offer(3)))
    }

    @Test fun afterNoEveryFileOfTheFolderIsRefused() {
        val gate = GroupGate()
        assertTrue(gate.decline(offer(1)))
        assertEquals(GroupGate.Reaction.DECLINE, gate.react(offer(1)))
        assertEquals(GroupGate.Reaction.DECLINE, gate.react(offer(2)))
    }

    @Test fun moreFilesThanAnnouncedAreRefused() {
        val gate = GroupGate()
        gate.accept(offer(1))
        for (id in 1L..3L) assertEquals(GroupGate.Reaction.ACCEPT, gate.react(offer(id)))
        assertEquals("a fourth file in a folder of three", GroupGate.Reaction.DECLINE, gate.react(offer(4)))
    }

    @Test fun theSameFileOfferedAgainIsNotCountedTwice() {
        val gate = GroupGate()
        gate.accept(offer(1))
        repeat(5) { assertEquals(GroupGate.Reaction.ACCEPT, gate.react(offer(1))) }
        assertEquals(GroupGate.Reaction.ACCEPT, gate.react(offer(2)))
        assertEquals(GroupGate.Reaction.ACCEPT, gate.react(offer(3)))
    }

    @Test fun moreBytesThanAnnouncedAreRefusedButASmallGrowthIsFine() {
        val gate = GroupGate()
        val g = GroupInfo(8, 5, 100 * mb, "Big", "")
        gate.accept(offer(1, group = g, size = 10 * mb))
        assertEquals(GroupGate.Reaction.ACCEPT, gate.react(offer(1, group = g, size = 10 * mb)))
        // a file that grew a little since the folder was counted
        assertEquals(GroupGate.Reaction.ACCEPT, gate.react(offer(2, group = g, size = 95 * mb)))
        // but 1 GB from a folder that announced 100 MB is not that
        assertEquals(GroupGate.Reaction.DECLINE, gate.react(offer(3, group = g, size = 1024 * mb)))
    }

    @Test fun anotherDeviceCannotUseTheAnswer() {
        val gate = GroupGate()
        gate.accept(offer(1, peer = "peerA"))
        assertEquals("same folder id from another device must ask on its own", GroupGate.Reaction.ASK, gate.react(offer(2, peer = "peerB")))
        assertEquals(GroupGate.Reaction.ASK, gate.react(offer(3, peer = null)))
        assertFalse(gate.accept(offer(4, peer = null)))
    }

    @Test fun anotherFolderOfTheSameDeviceAsksAgain() {
        val gate = GroupGate()
        gate.accept(offer(1))
        assertEquals(GroupGate.Reaction.ASK, gate.react(offer(2, group = GroupInfo(99, 2, 5 * mb, "Other", ""))))
    }

    @Test fun oldAnswersAreForgotten() {
        var now = 1_000L
        val gate = GroupGate { now }
        gate.accept(offer(1))
        assertTrue(gate.knows("peerA", 7))
        now += 25L * 60 * 60 * 1000
        gate.accept(offer(2, group = GroupInfo(8, 1, mb, "New", ""))) // recording prunes
        assertFalse(gate.knows("peerA", 7))
        assertEquals(GroupGate.Reaction.ASK, gate.react(offer(3)))
    }

    @Test fun theMemoryOfAnswersIsBounded() {
        var now = 1L
        val gate = GroupGate { now++ }
        for (i in 1L..200L) gate.accept(offer(i, group = GroupInfo(1000 + i, 1, mb, "F$i", "")))
        assertFalse("the oldest answers make room", gate.knows("peerA", 1001))
        assertTrue(gate.knows("peerA", 1200))
    }

    @Test fun slackIsAtLeastSixteenMegabytes() {
        assertEquals(16 * mb, GroupGate.slack(1 * mb))
        assertEquals(50 * mb, GroupGate.slack(1000 * mb))
        assertNull(null)
    }
}
