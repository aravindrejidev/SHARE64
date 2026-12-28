package com.share64.app.core

import android.content.Context
import android.os.StatFs
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * Tells the person that a file will not fit while the offer is still on screen, instead of after they
 * pressed Accept. The engine makes the same check when it accepts (and still does: this is only an early
 * warning), so the numbers here follow its rule exactly: the file, the 64-byte resume header and 32 bytes
 * of hash per 2 MB chunk must fit in the free space of the receive folder.
 */
object SpaceCheck {
    /** [needed] bytes are required, [free] are available. */
    data class Shortage(val needed: Long, val free: Long)

    /** One offer to check: the transfer [id] (it names the partial file of a resumed transfer) and its [size]. */
    data class Offer(val id: Long, val size: Long, val files: Int = 1)

    private const val CHUNK = 2L * 1024 * 1024
    private const val META_HEADER = 64L
    private const val HASH = 32L
    private const val POLL_MS = 2_000L

    /** Where the engine puts incoming files until they are exported (see ShareService). */
    fun receiveDir(context: Context): File =
        context.getExternalFilesDir("Received") ?: File(context.filesDir, "Received")

    /** Bytes the engine wants free before it accepts a file of [size] bytes. */
    fun bytesNeeded(size: Long): Long {
        if (size <= 0L) return 0L
        val chunks = (size + CHUNK - 1) / CHUNK
        return size + META_HEADER + chunks * HASH
    }

    /**
     * Null when the file fits, or when we cannot tell ([free] < 0). [reserved] is true for a resumed transfer:
     * its partial file already holds the full size, so nothing more is needed.
     */
    fun shortage(size: Long, free: Long, reserved: Boolean, files: Int = 1): Shortage? {
        if (free < 0L || reserved) return null
        // a folder: every file also has its own resume header
        val needed = bytesNeeded(size) + (files - 1).coerceAtLeast(0) * META_HEADER
        return if (free < needed) Shortage(needed, free) else null
    }

    /** The partial file the engine keeps for transfer [id] (named after the id's 8 little-endian bytes in hex). */
    fun partFile(dir: File, id: Long): File {
        val hex = buildString {
            for (i in 0 until 8) append("%02x".format(((id ushr (8 * i)) and 0xFF).toInt()))
        }
        return File(File(dir, ".share64"), "$hex.part")
    }

    fun freeBytes(dir: File): Long = try {
        dir.mkdirs()
        StatFs(dir.path).availableBytes
    } catch (_: Exception) {
        -1L
    }

    /** The offers (by id) that do not fit right now. */
    fun shortages(dir: File, offers: List<Offer>): Map<Long, Shortage> {
        if (offers.isEmpty()) return emptyMap()
        val free = freeBytes(dir)
        val out = HashMap<Long, Shortage>()
        for (o in offers) {
            val part = partFile(dir, o.id)
            val reserved = o.files <= 1 && part.isFile && part.length() == o.size
            shortage(o.size, free, reserved, o.files)?.let { out[o.id] = it }
        }
        return out
    }

    /** The shortage of a single offer, or null. For places that look once (the notification). */
    fun shortageOf(context: Context, id: Long, size: Long, files: Int = 1): Shortage? =
        shortages(receiveDir(context), listOf(Offer(id, size, files)))[id]

    /** Re-checks every couple of seconds, so a card turns normal again once the person frees some space. */
    fun watch(context: Context, offers: List<Offer>): Flow<Map<Long, Shortage>> {
        val dir = receiveDir(context)
        return flow {
            while (true) {
                emit(shortages(dir, offers))
                delay(POLL_MS)
            }
        }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }

    /** "Needs 1.2 GB, only 300 MB free" */
    fun describe(s: Shortage): String =
        "Not enough free space: needs ${Formatting.bytes(s.needed)}, only ${Formatting.bytes(s.free)} free"
}
