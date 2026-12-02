package com.share64.app.core

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom

/**
 * Short texts and links, sent between devices as tiny files with a reserved name, so they travel the same
 * encrypted, verified path as any other file. The receiving app recognises the name, shows the text on the
 * Receive screen (Copy / Open link) and deletes the file instead of saving it to Downloads.
 */
object TextNotes {
    /** A note is plain UTF-8 text, at most 64 KB. */
    const val MAX_BYTES = 64 * 1024

    private const val PREFIX = "SHARE64-text-"
    private const val EXTENSION = ".s64txt"
    private val HEX = Regex("[0-9a-f]{8}")
    private val LINK = Regex("https?://[^\\s<>\"']+", RegexOption.IGNORE_CASE)

    /** A fresh file name for an outgoing note, e.g. `SHARE64-text-1a2b3c4d.s64txt`. */
    fun newName(): String {
        val bytes = ByteArray(4).also { SecureRandom().nextBytes(it) }
        return PREFIX + bytes.joinToString("") { "%02x".format(it) } + EXTENSION
    }

    /** True for file names made by [newName]. */
    fun isNote(name: String): Boolean =
        name.startsWith(PREFIX) && name.endsWith(EXTENSION) &&
            HEX.matches(name.substring(PREFIX.length, name.length - EXTENSION.length))

    /** True if [text] can be sent as a note. */
    fun fits(text: String): Boolean {
        if (text.isBlank()) return false
        return text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES
    }

    /** One short line for lists and notifications. */
    fun preview(text: String, max: Int = 60): String {
        val oneLine = text.trim().replace(Regex("\\s+"), " ")
        return if (oneLine.length <= max) oneLine else oneLine.take(max - 1).trimEnd() + "\u2026"
    }

    /** The first web link in the text (http or https only), or null. Never opened without a tap. */
    fun firstLink(text: String): String? = LINK.find(text)?.value?.trimEnd('.', ',', ';', ')', ']')

    /** Strict UTF-8: null if the bytes are not valid text or are too long. */
    fun decode(bytes: ByteArray): String? {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }
}

/** A text that arrived from another device and is waiting on the Receive screen. */
data class ReceivedNote(val id: Long, val sender: String, val text: String, val atMs: Long)
