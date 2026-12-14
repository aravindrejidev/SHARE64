package com.share64.app.core

import android.content.Context
import android.os.Build
import com.share64.network.PairedDevices
import com.share64.network.BlockedDevices
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Builds the [DebugReport] for the running app straight from the engine and the settings, so any screen
 * (the TV has no phone-style Settings page) can show or save it. No file or device names are included.
 */
object DebugReports {
    fun build(context: Context): String {
        val app = context.applicationContext
        val build = AppInfo.read(app)
        val settings = AppSettings(app)
        val node = ShareRuntime.node.value
        val paired = PairedDevices.get(app).devices.value.mapTo(HashSet()) { it.id }
        val peers = node?.peers?.value.orEmpty()
        val port = node?.listeningPort?.value ?: 0
        val addresses = node?.localAddresses?.value.orEmpty()
        val snapshots = node?.transfers?.value?.values.orEmpty()
        return DebugReport.format(
            DebugReport.Input(
                generatedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()),
                appVersion = "${build.versionName} (${build.versionCode})",
                device = "${Build.MANUFACTURER} ${Build.MODEL}",
                android = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                abis = Build.SUPPORTED_ABIS.joinToString(", "),
                settings = listOf(
                    "port" to settings.port.toString(),
                    "receive in background" to settings.receiveInBackground.toString(),
                    "accept from anyone" to settings.autoAccept.toString(),
                    "accept from paired devices" to settings.autoAcceptTrusted.toString(),
                    "custom download folder" to (settings.downloadTreeUri != null).toString(),
                    "sort by type" to settings.sortByType.toString(),
                    "blocked devices" to BlockedDevices.get(app).devices.value.size.toString(),
                ),
                state = listOf(
                    "sharing" to settings.sharingEnabled.toString(),
                    "listening port" to (if (port > 0) port.toString() else "none"),
                    "addresses" to addresses.joinToString(", ").ifEmpty { "none" },
                    "discovery" to (node?.discoveryStatus?.value?.let { it::class.simpleName } ?: "not running"),
                ),
                peers = peers.map {
                    DebugReport.Peer(it.type.name.lowercase(), it.protocolVersion, it.reachable, it.identityId in paired, it.manual)
                },
                transfers = snapshots.map {
                    DebugReport.Transfer(it.direction.name.lowercase(), it.state.name, it.error.name, it.attempt, it.doneBytes, it.totalBytes)
                },
                pairedCount = paired.size,
                logLines = readLogTail(),
            ),
        )
    }

    /** The last lines of this app's own log (Android only lets an app read its own). Empty if unavailable. */
    fun readLogTail(): List<String> = try {
        val process = ProcessBuilder("logcat", "-d", "-t", "400", "-v", "time").redirectErrorStream(true).start()
        // a stuck logcat must never hang the screen
        Thread { Thread.sleep(3_000); process.destroy() }.apply { isDaemon = true }.start()
        process.inputStream.bufferedReader().useLines { it.toList() }.takeLast(400)
    } catch (_: Exception) {
        emptyList()
    }
}
