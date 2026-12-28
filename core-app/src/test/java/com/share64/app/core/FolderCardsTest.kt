package com.share64.app.core

import com.share64.core.Direction
import com.share64.core.ErrorCode
import com.share64.core.GroupInfo
import com.share64.core.TransferSnapshot
import com.share64.core.TransferState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class FolderCardsTest {
    private val en = Locale.US
    private val mb = 1024L * 1024
    private val g = GroupInfo(7, 5, 50 * mb, "Photos", "")

    private fun m(
        id: Long, state: TransferState, dir: Direction = Direction.RECEIVE, done: Long = 0, bps: Long = 0,
        error: ErrorCode = ErrorCode.OK, message: String = "", group: GroupInfo? = g, size: Long = 10 * mb, name: String = "f$id.jpg",
    ) = TransferSnapshot(id, dir, name, size, done, 0, bps, state, error, message, 0, null, "Phone", "peerA", false, group)

    @Test fun aRunningFolderIsOneRowWithTotals() {
        val item = TransferPresenter.presentFolder(
            listOf(m(1, TransferState.COMPLETED), m(2, TransferState.COMPLETED), m(3, TransferState.ACTIVE, done = 5 * mb, bps = 5 * mb)),
            sendingLeft = false, idleMs = 0, locale = en,
        )
        assertEquals("Photos", item.title)
        assertEquals(7L, item.groupId)
        assertEquals(7L, item.id)
        assertEquals(TransferState.ACTIVE, item.state)
        assertTrue(item.status, item.status.startsWith("Receiving · 2 of 5 files"))
        assertTrue(item.status, item.status.contains("MB/s"))
        assertEquals(25f / 50f, item.progress, 0.001f)
        assertTrue(item.canCancel)
        assertFalse(item.canDismiss)
    }

    @Test fun aFinishedFolderIsComplete() {
        val all = (1L..5L).map { m(it, TransferState.COMPLETED) }
        val item = TransferPresenter.presentFolder(all, false, 0, en, savedTo = "Download/SHARE64/Photos")
        assertEquals(TransferState.COMPLETED, item.state)
        assertEquals("Folder received and verified", item.status)
        assertTrue(item.detail, item.detail.contains("Saved to Download/SHARE64/Photos"))
        assertEquals(1f, item.progress, 0f)
        assertTrue(item.canDismiss)
        val sent = TransferPresenter.presentFolder(all.map { it.copy(direction = Direction.SEND) }, false, 0, en)
        assertEquals("Folder sent and verified", sent.status)
    }

    @Test fun aFirstOfferIsAskedOnceForTheWholeFolder() {
        val item = TransferPresenter.presentFolder(listOf(m(1, TransferState.OFFERED)), false, 0, en)
        assertEquals(TransferState.OFFERED, item.state)
        assertEquals("Waiting for your answer", item.status)
        assertTrue(item.detail, item.detail.startsWith("5 files"))
        assertFalse("cannot be cancelled before it is answered", item.canCancel)
    }

    @Test fun aFolderStillBeingFedStaysActiveBetweenFiles() {
        val done = (1L..2L).map { m(it, TransferState.COMPLETED, dir = Direction.SEND) }
        val item = TransferPresenter.presentFolder(done, sendingLeft = true, idleMs = 0, locale = en)
        assertEquals(TransferState.ACTIVE, item.state)
        assertTrue(item.status.startsWith("Sending · 2 of 5 files"))
    }

    @Test fun aQuietIncompleteReceivedFolderBecomesStopped() {
        val some = (1L..2L).map { m(it, TransferState.COMPLETED) }
        assertEquals(TransferState.ACTIVE, TransferPresenter.presentFolder(some, false, idleMs = 5_000, locale = en).state)
        val stopped = TransferPresenter.presentFolder(some, false, idleMs = TransferPresenter.FOLDER_IDLE_MS + 1, locale = en)
        assertEquals(TransferState.FAILED, stopped.state)
        assertEquals("Stopped after 2 of 5 files", stopped.status)
    }

    @Test fun filesThatFailedAreCountedAndExplained() {
        val members = listOf(m(1, TransferState.COMPLETED), m(2, TransferState.COMPLETED), m(3, TransferState.COMPLETED),
            m(4, TransferState.COMPLETED), m(5, TransferState.FAILED, error = ErrorCode.IO))
        val item = TransferPresenter.presentFolder(members, false, 0, en)
        assertEquals(TransferState.FAILED, item.state)
        assertTrue(item.detail, item.detail.contains("1 failed"))
    }

    @Test fun anOldDeviceIsToldToUpdate() {
        val item = TransferPresenter.presentFolder(
            listOf(m(1, TransferState.FAILED, Direction.SEND, error = ErrorCode.VERSION, message = "cannot receive folders")), false, 0, en,
        )
        assertEquals(TransferState.FAILED, item.state)
        assertEquals("Update SHARE64 on the other device to send it folders", item.status)
    }

    @Test fun aDeclinedFolderSaysSo() {
        val item = TransferPresenter.presentFolder(
            listOf(m(1, TransferState.FAILED, Direction.SEND, error = ErrorCode.REJECTED)), false, 0, en,
        )
        assertEquals("The other device declined the folder", item.status)
    }

    @Test fun aCancelledFolderIsCancelled() {
        val item = TransferPresenter.presentFolder(
            listOf(m(1, TransferState.COMPLETED), m(2, TransferState.CANCELLED), m(3, TransferState.CANCELLED)), false, 0, en,
        )
        assertEquals(TransferState.CANCELLED, item.state)
    }

    @Test fun reconnectingShowsWhenEveryRunningFileIsReconnecting() {
        val item = TransferPresenter.presentFolder(listOf(m(1, TransferState.RETRYING), m(2, TransferState.RETRYING)), false, 0, en)
        assertEquals(TransferState.RETRYING, item.state)
        assertTrue(item.indeterminate)
    }

    @Test fun itemsMergeFolderFilesAndKeepSingleFiles() {
        val all = listOf(
            m(10, TransferState.COMPLETED, group = null, name = "single.txt"),
            m(1, TransferState.COMPLETED), m(2, TransferState.ACTIVE, done = mb), m(3, TransferState.COMPLETED),
            m(20, TransferState.COMPLETED, dir = Direction.SEND, group = GroupInfo(9, 1, 10 * mb, "Docs", "")),
        )
        val items = TransferPresenter.items(all, { false }, { null }, locale = en)
        assertEquals("one row per folder plus the single file", 3, items.size)
        assertEquals("the running folder comes first", 7L, items[0].groupId)
        assertEquals(setOf("Photos", "Docs", "single.txt"), items.map { it.title }.toSet())
        assertEquals(1, items.count { it.groupId == 9L })
    }

    @Test fun theSameFolderIdInTwoDirectionsStaysTwoRows() {
        val all = listOf(m(1, TransferState.COMPLETED), m(2, TransferState.COMPLETED, dir = Direction.SEND))
        assertEquals(2, TransferPresenter.items(all, { false }, { null }, locale = en).size)
    }

    @Test fun anIncompleteFolderThatIsBeingFedIsNotFinished() {
        val all = listOf(m(1, TransferState.COMPLETED, dir = Direction.SEND))
        val items = TransferPresenter.items(all, { false }, { null }, sendingFolders = setOf(7L), locale = en)
        assertEquals(TransferState.ACTIVE, items.single().state)
    }
}
