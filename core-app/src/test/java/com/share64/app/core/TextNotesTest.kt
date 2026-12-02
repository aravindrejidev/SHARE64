package com.share64.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextNotesTest {
    @Test fun generatedNamesAreRecognisedAsNotes() {
        val a = TextNotes.newName()
        val b = TextNotes.newName()
        assertTrue(a, TextNotes.isNote(a))
        assertTrue(a != b)
    }

    @Test fun ordinaryFilesAreNeverMistakenForNotes() {
        for (name in listOf(
            "photo.jpg", "SHARE64-text-.s64txt", "SHARE64-text-zzzzzzzz.s64txt", "SHARE64-text-1a2b3c4d.txt",
            "SHARE64-text-1a2b3c4d.s64txt.exe", "x/SHARE64-text-1a2b3c4d.s64txt", "share64-text-1a2b3c4d.s64txt", "",
        )) {
            assertFalse(name, TextNotes.isNote(name))
        }
    }

    @Test fun onlyNonEmptyTextWithinTheLimitFits() {
        assertTrue(TextNotes.fits("hello"))
        assertFalse(TextNotes.fits(""))
        assertFalse(TextNotes.fits("   \n "))
        assertTrue(TextNotes.fits("a".repeat(TextNotes.MAX_BYTES)))
        assertFalse(TextNotes.fits("a".repeat(TextNotes.MAX_BYTES + 1)))
        // the limit is in bytes, not characters
        assertFalse(TextNotes.fits("\u0d05".repeat(TextNotes.MAX_BYTES / 3 + 1)))
    }

    @Test fun previewIsOneShortLine() {
        assertEquals("a b c", TextNotes.preview("  a\n b\t\tc  "))
        val long = TextNotes.preview("word ".repeat(40), max = 20)
        assertTrue(long, long.length <= 20 && long.endsWith("\u2026"))
        assertEquals("short", TextNotes.preview("short", max = 20))
    }

    @Test fun linksAreFoundButOnlyWebOnes() {
        assertEquals("https://example.com/a?b=1", TextNotes.firstLink("see https://example.com/a?b=1 now"))
        assertEquals("http://192.168.1.5:8080/x", TextNotes.firstLink("http://192.168.1.5:8080/x"))
        assertEquals("https://example.com", TextNotes.firstLink("(https://example.com)."))
        assertNull(TextNotes.firstLink("no link here"))
        assertNull(TextNotes.firstLink("javascript:alert(1)"))
        assertNull(TextNotes.firstLink("intent://scan/#Intent;scheme=zxing;end"))
        assertNull(TextNotes.firstLink("file:///sdcard/secret.txt"))
        assertNull(TextNotes.firstLink("tel:+911234567890"))
    }

    @Test fun decodingIsStrictUtf8() {
        assertEquals("héllo \u0d05", TextNotes.decode("héllo \u0d05".toByteArray(Charsets.UTF_8)))
        assertNull(TextNotes.decode(byteArrayOf(0x68, 0xC3.toByte())))          // cut in the middle of a character
        assertNull(TextNotes.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))) // not text at all
        assertNull(TextNotes.decode(ByteArray(0)))
        assertNull(TextNotes.decode(ByteArray(TextNotes.MAX_BYTES + 1) { 'a'.code.toByte() }))
        assertNotNull(TextNotes.decode(ByteArray(TextNotes.MAX_BYTES) { 'a'.code.toByte() }))
    }
}
