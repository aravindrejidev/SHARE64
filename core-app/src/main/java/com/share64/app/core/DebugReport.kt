package com.share64.app.core

/**
 * The text a person can share when something does not work: what device and app version this is, the
 * settings, what the app sees on the network and how transfers ended, plus the tail of the app's own log.
 *
 * It is written to be safe to post in a public issue: no file names, no device names, no keys, and IP
 * addresses are cut down to their network part.
 */
object DebugReport {
    data class Peer(val type: String, val protocolVersion: Int, val reachable: Boolean, val paired: Boolean, val manual: Boolean)

    data class Transfer(
        val direction: String, val state: String, val error: String, val attempt: Int, val doneBytes: Long, val totalBytes: Long,
    )

    data class Input(
        val generatedAt: String,
        val appVersion: String,
        val device: String,
        val android: String,
        val abis: String,
        val settings: List<Pair<String, String>>,
        val state: List<Pair<String, String>>,
        val peers: List<Peer>,
        val transfers: List<Transfer>,
        val pairedCount: Int,
        val logLines: List<String>,
    )

    private val IPV4 = Regex("\\b(\\d{1,3})\\.(\\d{1,3})\\.\\d{1,3}\\.\\d{1,3}\\b")
    private val MAC = Regex("\\b[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}\\b")
    private val DEVICE_ID = Regex("\\b[0-9a-f]{32}\\b")
    private val PATH = Regex("(/storage/|/sdcard/|/data/user/|/data/data/|content://)\\S*")

    /** Keeps the network part of an address (192.168.x.x) and hides the host part. */
    fun mask(line: String): String =
        line.replace(IPV4) { "${it.groupValues[1]}.${it.groupValues[2]}.x.x" }
            .replace(MAC, "xx:xx:xx:xx:xx:xx")
            .replace(DEVICE_ID) { it.value.take(8) + "\u2026" }
            .replace(PATH, "<path>")

    fun format(i: Input): String = buildString {
        appendLine("SHARE64 debug report")
        appendLine("Generated: ${i.generatedAt}")
        appendLine()
        appendLine("App:     ${i.appVersion}")
        appendLine("Device:  ${i.device}")
        appendLine("Android: ${i.android}")
        appendLine("ABIs:    ${i.abis}")
        appendLine()
        appendLine("Settings")
        for ((k, v) in i.settings) appendLine("  $k: $v")
        appendLine()
        appendLine("State")
        for ((k, v) in i.state) appendLine("  $k: ${mask(v)}")
        appendLine("  paired devices: ${i.pairedCount}")
        appendLine()
        appendLine("Devices seen: ${i.peers.size}")
        i.peers.forEachIndexed { n, p ->
            appendLine("  #${n + 1} ${p.type}, protocol ${p.protocolVersion}, ${if (p.reachable) "reachable" else "not responding"}" +
                (if (p.paired) ", paired" else "") + (if (p.manual) ", added by QR/address" else ""))
        }
        appendLine()
        appendLine("Transfers: ${i.transfers.size}")
        i.transfers.forEachIndexed { n, t ->
            val size = if (t.totalBytes > 0) "${Formatting.bytes(t.doneBytes)} of ${Formatting.bytes(t.totalBytes)}" else "size unknown"
            appendLine("  #${n + 1} ${t.direction}, ${t.state}, error=${t.error}, attempt ${t.attempt}, $size")
        }
        appendLine()
        appendLine("Log (newest last, addresses shortened)")
        if (i.logLines.isEmpty()) appendLine("  (no log lines available)")
        for (line in i.logLines) appendLine("  " + mask(line))
    }.let { if (it.length > MAX_CHARS) it.take(MAX_CHARS) + "\n[cut]" else it }

    private const val MAX_CHARS = 120_000
}
