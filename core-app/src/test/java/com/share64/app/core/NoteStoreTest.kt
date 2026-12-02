package com.share64.app.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class NoteStoreTest {
    private lateinit var dir: File

    @Before fun setUp() { dir = Files.createTempDirectory("notes").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    @Test fun savedNotesComeBackNewestFirst() {
        val store = NoteStore(dir)
        store.save(ReceivedNote(1, "Pixel", "first", 1000))
        store.save(ReceivedNote(2, "TV", "second\nwith a second line\n\nand a blank one", 2000))
        val loaded = NoteStore(dir).load()   // a new instance: as after a restart
        assertEquals(listOf(2L, 1L), loaded.map { it.id })
        assertEquals("second\nwith a second line\n\nand a blank one", loaded[0].text)
        assertEquals("TV", loaded[0].sender)
        assertEquals(1000L, loaded[1].atMs)
    }

    @Test fun deletingForgetsTheNote() {
        val store = NoteStore(dir)
        store.save(ReceivedNote(1, "A", "x", 1))
        store.save(ReceivedNote(2, "B", "y", 2))
        store.delete(1)
        assertEquals(listOf(2L), store.load().map { it.id })
        store.delete(99) // no crash
    }

    @Test fun aSenderNameCannotBreakTheFormat() {
        val store = NoteStore(dir)
        store.save(ReceivedNote(5, "Evil\nName\r\nwith lines", "the text", 5))
        val n = store.load().single()
        assertEquals("the text", n.text)
        assertTrue(!n.sender.contains('\n'))
    }

    @Test fun damagedFilesAreDroppedNotShown() {
        File(dir, "7.note").writeText("garbage")
        File(dir, "8.note").writeText("SHARE64NOTE1\nnot-a-number\nA\ntext")
        File(dir, "abc.note").writeText("SHARE64NOTE1\n1\nA\ntext")
        File(dir, "9.note").writeText("SHARE64NOTE1\n1\nA\n")
        val store = NoteStore(dir)
        store.save(ReceivedNote(10, "Good", "ok", 10))
        assertEquals(listOf(10L), store.load().map { it.id })
        assertEquals(1, dir.listFiles()!!.count { it.name.endsWith(".note") })
    }

    @Test fun pruningKeepsTheNewest() {
        val store = NoteStore(dir)
        for (i in 1L..30L) store.save(ReceivedNote(i, "A", "t$i", i))
        store.prune(20)
        val ids = store.load().map { it.id }
        assertEquals(20, ids.size)
        assertEquals(30L, ids.first())
        assertEquals(11L, ids.last())
    }

    @Test fun anEmptyOrMissingFolderIsFine() {
        assertTrue(NoteStore(File(dir, "nope")).load().isEmpty())
    }
}
