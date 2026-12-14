package com.share64.app.core

import java.util.Locale

/** Small texts about a "share with anyone" session, shared by the phone and TV screens. */
object WebShareText {
    /** "14:32", or "1:02:10" from an hour up. Rounds up, so the last second still reads 0:01. */
    fun countdown(remainingMs: Long): String {
        val total = (remainingMs.coerceAtLeast(0L) + 999L) / 1000L
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
    }

    /** The PIN with spaces between the digits so it is easy to read out loud: "4 8 2 1". */
    fun spacedPin(pin: String): String = pin.toList().joinToString(" ")

    /** "2 of 5 files downloaded". */
    fun downloads(done: Int, limit: Int): String = "$done of $limit file${if (limit == 1) "" else "s"} downloaded"
}
