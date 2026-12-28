package com.share64.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderSavingTest {
    @Test fun aFreeNameIsKept() {
        assertEquals("Photos", FolderSaving.uniqueName("Photos") { false })
    }

    @Test fun aTakenNameGetsTheNextFreeNumber() {
        assertEquals("Photos (2)", FolderSaving.uniqueName("Photos") { it == "Photos" })
        assertEquals("Photos (4)", FolderSaving.uniqueName("Photos") { it in setOf("Photos", "Photos (2)", "Photos (3)") })
    }

    @Test fun neverGivesUp() {
        val n = FolderSaving.uniqueName("X") { true }
        assertTrue(n, n.startsWith("X ("))
    }

    @Test fun theFilesPlaceInsideTheFolderIsAppended() {
        assertEquals("Photos", FolderSaving.subDir("Photos", ""))
        assertEquals("Photos (2)/2024/trip", FolderSaving.subDir("Photos (2)", "2024/trip"))
    }
}
