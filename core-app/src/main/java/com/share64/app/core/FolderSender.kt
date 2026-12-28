package com.share64.app.core

import com.share64.core.ErrorCode
import com.share64.core.GroupInfo
import com.share64.core.TransferSnapshot
import com.share64.core.TransferState
import com.share64.network.PeerDevice
import com.share64.network.Share64Node
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How a folder send ended: files started, files that could not even be started, and why it was stopped early (if it was). */
class FolderOutcome(val started: Int, val failedToStart: Int, val refusedWith: ErrorCode?)

/**
 * Feeds the files of a folder to the engine a few at a time. The engine runs one transfer per file, and a folder
 * may hold thousands, so they are not all started at once: [concurrency] files are in flight and the next one
 * starts when one finishes.
 *
 * A file that fails does not stop the folder. The whole folder stops only when the other device refuses it
 * (declined, blocked, too old, wrong identity) or the person cancels, because every further file would just be
 * refused again.
 */
internal class FolderQueue(
    private val entries: List<FolderEntry>,
    private val group: (FolderEntry) -> GroupInfo,
    /** Starts one file; returns its transfer id, or 0 if it could not be started. */
    private val dispatch: (FolderEntry, GroupInfo) -> Long,
    private val transfers: StateFlow<Map<Long, TransferSnapshot>>,
    private val concurrency: Int = FolderSender.CONCURRENCY,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val pollMs: Long = 5_000L,
) {
    @Volatile
    var cancelled = false

    suspend fun run(): FolderOutcome {
        var next = 0
        var started = 0
        var failedToStart = 0
        var refused: ErrorCode? = null
        val active = HashSet<Long>()
        val missingSince = HashMap<Long, Long>()
        while (!cancelled && refused == null) {
            while (!cancelled && active.size < concurrency && next < entries.size) {
                val e = entries[next++]
                val id = dispatch(e, group(e))
                if (id == 0L) failedToStart++ else { started++; active += id }
            }
            if (active.isEmpty()) break // nothing running, and nothing left to start
            val map = withTimeoutOrNull(pollMs) {
                transfers.first { m -> active.any { id -> m[id]?.state?.isTerminal == true } }
            } ?: transfers.value
            val finished = ArrayList<Long>()
            for (id in active) {
                val t = map[id]
                if (t == null) {
                    // never reported (or already dismissed): do not wait for it forever
                    val since = missingSince.getOrPut(id) { clock() }
                    if (clock() - since > MISSING_MS) finished += id
                    continue
                }
                missingSince.remove(id)
                if (!t.state.isTerminal) continue
                finished += id
                if (t.state == TransferState.FAILED && t.error in REFUSALS) refused = t.error
                if (t.state == TransferState.CANCELLED && !cancelled) refused = ErrorCode.CANCELLED
            }
            active.removeAll(finished.toSet())
        }
        return FolderOutcome(started, failedToStart, refused)
    }

    companion object {
        /** Errors that mean "this device does not want the folder": the rest of its files would fail the same way. */
        val REFUSALS = setOf(ErrorCode.REJECTED, ErrorCode.VERSION, ErrorCode.AUTH, ErrorCode.CANCELLED)
        private const val MISSING_MS = 30_000L
    }
}

/** Sends folders. One call to [start] per folder and device; the files appear in the engine's transfer list. */
object FolderSender {
    /** Files in flight at once per folder. A few small files at once hide the per-file connection set-up. */
    const val CONCURRENCY = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queues = ConcurrentHashMap<Long, FolderQueue>()
    private val _running = MutableStateFlow<Set<Long>>(emptySet())

    /** Ids of the folders that are still being fed to the engine (the service stays awake for them). */
    val running: StateFlow<Set<Long>> = _running.asStateFlow()

    /** Starts sending [scan] to [peer]. Returns the folder's id; the files show up as transfers with that id. */
    fun start(node: Share64Node, peer: PeerDevice, scan: FolderScan, onFinished: (FolderOutcome) -> Unit = {}): Long {
        val id = newId()
        val files = scan.entries.size
        val bytes = scan.totalBytes
        val queue = FolderQueue(
            entries = scan.entries,
            group = { e -> GroupInfo(id, files, bytes, scan.name, e.relDir) },
            dispatch = { e, g ->
                val pfd = e.open()
                if (pfd == null) 0L else node.send(peer, pfd, e.name, g)
            },
            transfers = node.transfers,
        )
        queues[id] = queue
        _running.update { it + id }
        scope.launch {
            val outcome = try {
                queue.run()
            } finally {
                queues.remove(id)
                _running.update { it - id }
            }
            onFinished(outcome)
        }
        return id
    }

    /** Stops feeding the folder; the caller cancels the files already running (Share64Node.cancelFolder). */
    fun cancel(groupId: Long) {
        queues[groupId]?.cancelled = true
    }

    private fun newId(): Long {
        val r = SecureRandom()
        while (true) {
            val v = r.nextLong() and Long.MAX_VALUE
            if (v != 0L) return v
        }
    }
}
