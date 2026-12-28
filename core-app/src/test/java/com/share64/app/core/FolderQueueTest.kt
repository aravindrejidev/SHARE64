package com.share64.app.core

import com.share64.core.Direction
import com.share64.core.ErrorCode
import com.share64.core.GroupInfo
import com.share64.core.TransferSnapshot
import com.share64.core.TransferState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class FolderQueueTest {
    private val transfers = MutableStateFlow<Map<Long, TransferSnapshot>>(emptyMap())
    private val nextId = AtomicInteger(1)

    private fun entries(n: Int) = (1..n).map { FolderEntry("sub", "f$it.bin", 10L) { null } }

    private fun snap(id: Long, state: TransferState, error: ErrorCode = ErrorCode.OK) =
        TransferSnapshot(id, Direction.SEND, "f", 10, 0, 0, 0, state, error, "", 0, null, null, null, false, GroupInfo(1, 1, 10, "F", ""))

    private val group = { e: FolderEntry -> GroupInfo(1, 10, 100, "F", e.relDir) }

    /** A pretend engine: every started file is active, and finishes a little later with [resultFor]. */
    private fun CoroutineScopeLike.engine(resultFor: (Long) -> Pair<TransferState, ErrorCode>): (FolderEntry, GroupInfo) -> Long = { _, _ ->
        val id = nextId.getAndIncrement().toLong()
        transfers.update { it + (id to snap(id, TransferState.ACTIVE)) }
        maxActive.accumulateAndGet(transfers.value.values.count { !it.state.isTerminal }) { a, b -> maxOf(a, b) }
        launcher {
            delay(15)
            val (st, err) = resultFor(id)
            transfers.update { it + (id to snap(id, st, err)) }
        }
        id
    }

    private class CoroutineScopeLike(val scope: kotlinx.coroutines.CoroutineScope, val maxActive: AtomicInteger) {
        fun launcher(block: suspend () -> Unit) { scope.launch { block() } }
    }

    private fun run(
        n: Int,
        concurrency: Int = 3,
        cancelAfterStarted: Int = -1,
        dispatchZeroFor: Set<Int> = emptySet(),
        resultFor: (Long) -> Pair<TransferState, ErrorCode> = { TransferState.COMPLETED to ErrorCode.OK },
    ): Triple<FolderOutcome, Int, Int> = runBlocking {
        val maxActive = AtomicInteger()
        val started = AtomicInteger()
        val h = CoroutineScopeLike(this, maxActive)
        val inner = h.engine(resultFor)
        lateinit var queue: FolderQueue
        val dispatch = { e: FolderEntry, g: GroupInfo ->
            val index = started.incrementAndGet()
            if (index in dispatchZeroFor) 0L else inner(e, g)
        }
        queue = FolderQueue(entries(n), group, { e, g ->
            val id = dispatch(e, g)
            if (cancelAfterStarted > 0 && started.get() >= cancelAfterStarted) queue.cancelled = true
            id
        }, transfers, concurrency, pollMs = 50)
        val outcome = queue.run()
        Triple(outcome, started.get(), maxActive.get())
    }

    @Test fun everyFileIsSentAndNeverMoreThanTheLimitAtOnce() {
        val (o, dispatched, maxActive) = run(25, concurrency = 3)
        assertEquals(25, o.started)
        assertEquals(0, o.failedToStart)
        assertNull(o.refusedWith)
        assertEquals(25, dispatched)
        assertTrue("at most 3 in flight, saw $maxActive", maxActive <= 3)
        assertTrue("and really in parallel, saw $maxActive", maxActive >= 2)
    }

    @Test fun aFileThatFailsDoesNotStopTheFolder() {
        val (o, _, _) = run(12) { id -> if (id % 4L == 0L) TransferState.FAILED to ErrorCode.IO else TransferState.COMPLETED to ErrorCode.OK }
        assertEquals(12, o.started)
        assertNull(o.refusedWith)
    }

    @Test fun aRefusalStopsTheWholeFolder() {
        val (o, dispatched, _) = run(40) { id -> TransferState.FAILED to ErrorCode.REJECTED }
        assertEquals(ErrorCode.REJECTED, o.refusedWith)
        assertTrue("stopped early, started only ${o.started}", o.started < 40)
        assertTrue(dispatched < 40)
    }

    @Test fun anOldDeviceStopsTheFolderToo() {
        val (o, _, _) = run(30) { TransferState.FAILED to ErrorCode.VERSION }
        assertEquals(ErrorCode.VERSION, o.refusedWith)
        assertTrue(o.started < 30)
    }

    @Test fun cancellingStopsFeedingFiles() {
        val (o, _, _) = run(50, cancelAfterStarted = 5)
        assertTrue("started ${o.started}", o.started in 5..9)
    }

    @Test fun aFileThatCannotBeStartedIsCountedAndTheRestGoOn() {
        val (o, _, _) = run(10, dispatchZeroFor = setOf(2, 5))
        assertEquals(8, o.started)
        assertEquals(2, o.failedToStart)
        assertNull(o.refusedWith)
    }

    @Test fun aTransferThatNeverReportsDoesNotHangTheFolder() {
        var t = 0L
        val outcome = runBlocking {
            val q = FolderQueue(
                entries(3), group,
                { _, _ -> nextId.getAndIncrement().toLong() }, // started, but the engine never reports anything
                transfers, concurrency = 3, clock = { t += 20_000; t }, pollMs = 5,
            )
            q.run()
        }
        assertEquals(3, outcome.started)
    }

    @Test fun anEmptyFolderFinishesAtOnce() {
        val (o, dispatched, _) = run(0)
        assertEquals(0, o.started)
        assertEquals(0, dispatched)
    }
}
