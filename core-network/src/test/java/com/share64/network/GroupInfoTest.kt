package com.share64.network

import com.share64.core.GroupInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupInfoTest {
    private val us = "\u001f"

    @Test fun parsesWhatTheEngineSends() {
        val g = GroupInfo.parse("7${us}3${us}4096${us}Photos${us}2024/trip")
        assertEquals(GroupInfo(7, 3, 4096, "Photos", "2024/trip"), g)
        assertEquals("", GroupInfo.parse("7${us}3${us}4096${us}Photos$us")!!.relDir)
    }

    @Test fun rejectsEmptyAndMalformedValues() {
        assertNull(GroupInfo.parse(null))
        assertNull(GroupInfo.parse(""))
        assertNull(GroupInfo.parse("7${us}3${us}4096${us}Photos")) // a part missing
        assertNull(GroupInfo.parse("x${us}3${us}4096${us}Photos$us"))
        assertNull(GroupInfo.parse("0${us}3${us}4096${us}Photos$us")) // id 0 = no folder
        assertNull(GroupInfo.parse("7${us}0${us}4096${us}Photos$us")) // a folder of no files
        assertNull(GroupInfo.parse("7${us}3${us}-1${us}Photos$us"))
        assertNull(GroupInfo.parse("7${us}3${us}4096$us$us"))       // no name
    }

    @Test fun rejectsEveryPathThatCouldLeaveTheFolder() {
        val bad = listOf("..", "../x", "a/../b", "/abs", "a//b", "a/", ".", "a/./b", "a\\b", "a\nb", "x/" + "z".repeat(1100))
        for (rel in bad) assertNull("rel=$rel", GroupInfo.parse("7${us}3${us}10${us}F$us$rel"))
        assertNull(GroupInfo.parse("7${us}3${us}10${us}..${us}a"))
        assertNull(GroupInfo.parse("7${us}3${us}10${us}a/b${us}a"))
    }

    @Test fun acceptsOrdinaryNestedPaths() {
        assertTrue(GroupInfo.isSafeRelDir(""))
        assertTrue(GroupInfo.isSafeRelDir("a b/c.d/e"))
        assertTrue(GroupInfo.isSafeRelDir("2024/ഫോട്ടോ"))
        assertTrue(GroupInfo.isSafeName("..."))  // odd, but it is a name: only "." and ".." escape the folder
        assertFalse(GroupInfo.isSafeName(".."))
        assertFalse(GroupInfo.isSafeName(""))
        assertFalse(GroupInfo.isSafeName("a/b"))
    }

    @Test fun limitsDepth() {
        assertTrue(GroupInfo.isSafeRelDir((1..24).joinToString("/") { "d$it" }))
        assertFalse(GroupInfo.isSafeRelDir((1..25).joinToString("/") { "d$it" }))
    }
}
