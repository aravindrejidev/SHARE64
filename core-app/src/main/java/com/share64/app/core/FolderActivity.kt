package com.share64.app.core

/**
 * Remembers when something last happened in each folder transfer, so a received folder that went quiet with
 * files still missing (the sender gave up or went away) can be shown as stopped instead of "receiving" forever.
 * A folder counts as active whenever its [signature] (a number that changes with every bit of progress) changes.
 */
class FolderActivity(private val now: () -> Long = { System.currentTimeMillis() }) {
    private class Seen(var signature: Long, var changedAt: Long)

    private val seen = HashMap<Long, Seen>()

    /** Milliseconds since [signature] last changed for folder [groupId] (0 the first time it is seen). */
    @Synchronized
    fun idleMs(groupId: Long, signature: Long): Long {
        val t = now()
        val s = seen[groupId]
        if (s == null) {
            seen[groupId] = Seen(signature, t)
            return 0L
        }
        if (s.signature != signature) {
            s.signature = signature
            s.changedAt = t
        }
        return t - s.changedAt
    }

    /** Forgets folders that are no longer in the list. */
    @Synchronized
    fun retainOnly(ids: Set<Long>) {
        seen.keys.retainAll(ids)
    }

    companion object {
        /** A number that changes whenever a file of the folder starts, moves, finishes or fails. */
        fun signature(members: Collection<com.share64.core.TransferSnapshot>): Long {
            var h = 1125899906842597L
            for (m in members) {
                h = 31 * h + m.id
                h = 31 * h + m.state.ordinal
                h = 31 * h + m.doneBytes
            }
            return h
        }
    }
}
