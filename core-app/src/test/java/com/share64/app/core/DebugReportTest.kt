package com.share64.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugReportTest {
    private fun input(logs: List<String> = emptyList(), state: List<Pair<String, String>> = emptyList()) = DebugReport.Input(
        generatedAt = "2026-11-30 10:00", appVersion = "1.2.0 (120)", device = "Google Pixel 8", android = "15 (API 35)",
        abis = "arm64-v8a", settings = listOf("port" to "52364", "auto accept" to "off"), state = state,
        peers = listOf(DebugReport.Peer("phone", 2, reachable = true, paired = true, manual = false)),
        transfers = listOf(DebugReport.Transfer("send", "FAILED", "TIMEOUT", 3, 1_000_000, 5_000_000)),
        pairedCount = 1, logLines = logs,
    )

    @Test fun addressesKeepOnlyTheNetworkPart() {
        assertEquals("connect to 192.168.x.x port 52364", DebugReport.mask("connect to 192.168.1.23 port 52364"))
        assertEquals("a 10.0.x.x b 172.20.x.x", DebugReport.mask("a 10.0.0.7 b 172.20.10.2"))
    }

    @Test fun macsPathsAndFullIdsAreHidden() {
        val id = "0123456789abcdef0123456789abcdef"
        assertEquals("peer 01234567\u2026 ok", DebugReport.mask("peer $id ok"))
        assertEquals("hw xx:xx:xx:xx:xx:xx", DebugReport.mask("hw aa:bb:cc:dd:ee:ff"))
        assertEquals("saved <path>", DebugReport.mask("saved /storage/emulated/0/Download/SHARE64/holiday.jpg"))
        assertEquals("open <path>", DebugReport.mask("open content://media/external/file/42"))
    }

    @Test fun theReportListsWhatMattersAndNothingPersonal() {
        val text = DebugReport.format(input(logs = listOf("W/Share64: peer 192.168.1.50 timed out"), state = listOf("address" to "192.168.1.23")))
        assertTrue(text.contains("1.2.0 (120)"))
        assertTrue(text.contains("Google Pixel 8"))
        assertTrue(text.contains("port: 52364"))
        assertTrue(text.contains("phone, protocol 2, reachable, paired"))
        assertTrue(text.contains("send, FAILED, error=TIMEOUT, attempt 3"))
        assertTrue(text.contains("192.168.x.x"))
        assertFalse(text.contains("192.168.1.23"))
        assertFalse(text.contains("192.168.1.50"))
    }

    @Test fun anEmptyLogIsSaidSo() {
        assertTrue(DebugReport.format(input()).contains("no log lines available"))
    }

    @Test fun aHugeLogIsCutNotCrashed() {
        val big = DebugReport.format(input(logs = List(5_000) { "line number $it with some padding text to make it long enough" }))
        assertTrue(big.length < 125_000)
        assertTrue(big.endsWith("[cut]"))
    }
}
