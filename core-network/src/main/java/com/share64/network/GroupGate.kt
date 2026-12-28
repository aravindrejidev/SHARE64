package com.share64.network

import com.share64.core.TransferSnapshot

/**
 * One answer for a whole folder. The sender offers a folder's files one by one; the person is asked once (for the
 * first offer of the folder) and this remembers the answer for the files that follow, so they are accepted or
 * refused without asking again.
 *
 * It only ever says yes to files that fit what the person agreed to: the same device (verified by its key), the
 * same folder id, and no more files or bytes than the folder announced. A device that announces a small folder
 * and then keeps sending gets refused.
 */
class GroupGate(private val nowMs: () -> Long = { System.currentTimeMillis() }) {
    enum class Reaction { ASK, ACCEPT, DECLINE }

    private class Entry(val files: Int, val bytes: Long, val accepted: Boolean, val createdMs: Long) {
        val seen = HashSet<Long>()
        var seenBytes = 0L
    }

    private val entries = HashMap<String, Entry>()

    private fun key(peerId: String, groupId: Long) = "$peerId/$groupId"

    /** What to do with an offered file: [Reaction.ASK] when nobody has answered for its folder yet (or it is no folder file). */
    @Synchronized
    fun react(t: TransferSnapshot): Reaction {
        val g = t.group ?: return Reaction.ASK
        val peer = t.peerId.orEmpty()
        if (peer.isEmpty()) return Reaction.ASK
        val e = entries[key(peer, g.id)] ?: return Reaction.ASK
        if (!e.accepted) return Reaction.DECLINE
        if (t.id in e.seen) return Reaction.ACCEPT // the same file offered again (a retry)
        if (e.seen.size >= e.files) return Reaction.DECLINE
        if (e.seenBytes + t.totalBytes > e.bytes + slack(e.bytes)) return Reaction.DECLINE
        e.seen += t.id
        e.seenBytes += t.totalBytes
        return Reaction.ACCEPT
    }

    /** The person said yes to the folder of [t]. False if [t] is not a folder file from a known device. */
    @Synchronized
    fun accept(t: TransferSnapshot): Boolean = record(t, accepted = true)

    /** The person said no to the folder of [t] (or cancelled it): its remaining files are refused. */
    @Synchronized
    fun decline(t: TransferSnapshot): Boolean = record(t, accepted = false)

    private fun record(t: TransferSnapshot, accepted: Boolean): Boolean {
        val g = t.group ?: return false
        val peer = t.peerId.orEmpty()
        if (peer.isEmpty()) return false
        prune()
        entries[key(peer, g.id)] = Entry(g.files, g.bytes, accepted, nowMs())
        return true
    }

    /** True while an answer for this folder is remembered. */
    @Synchronized
    fun knows(peerId: String, groupId: Long): Boolean = entries.containsKey(key(peerId, groupId))

    private fun prune() {
        val cutoff = nowMs() - KEEP_MS
        entries.entries.removeAll { it.value.createdMs < cutoff }
        while (entries.size >= MAX_ENTRIES) {
            val oldest = entries.minByOrNull { it.value.createdMs }?.key ?: break
            entries.remove(oldest)
        }
    }

    companion object {
        private const val KEEP_MS = 24L * 60 * 60 * 1000
        private const val MAX_ENTRIES = 64

        /** A file may grow a little between the moment the folder was counted and the moment it is sent. */
        fun slack(bytes: Long): Long = maxOf(bytes / 20, 16L * 1024 * 1024)
    }
}
