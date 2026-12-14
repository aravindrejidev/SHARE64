package com.share64.app.mobile.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import com.share64.app.core.AppInfo
import com.share64.app.core.BatteryOptimization
import com.share64.app.core.PortRules
import com.share64.app.core.UpdateManager
import com.share64.app.core.UpdateState
import com.share64.app.core.UpdateText
import com.share64.app.core.isActionable
import com.share64.app.core.ThemeMode
import com.share64.app.mobile.MainViewModel
import com.share64.network.BlockedDevice
import com.share64.network.PairedDevice
import com.share64.network.PeerTxt
import com.share64.network.web.WebShareLimits

/** Full-screen settings: big title, then colour-accented groups of rounded rows. */
@Composable
fun SettingsScreen(vm: MainViewModel, onBack: () -> Unit, onOpenAbout: () -> Unit) {
    val settings by vm.settingsState.collectAsStateWithLifecycle()
    val ui by vm.state.collectAsStateWithLifecycle()
    val updateState by UpdateManager.state.collectAsStateWithLifecycle()
    var editName by remember { mutableStateOf(false) }
    var editPort by remember { mutableStateOf(false) }
    val dynamicSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val context = LocalContext.current
    val appBuild = remember { AppInfo.read(context) }
    val scope = rememberCoroutineScope()
    val paired by vm.pairedDevices.collectAsStateWithLifecycle()
    var showPaired by remember { mutableStateOf(false) }
    val blocked by vm.blockedDevices.collectAsStateWithLifecycle()
    var showBlocked by remember { mutableStateOf(false) }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.setDownloadFolder(uri)
    }

    // Battery optimisation can pause a locked phone's transfers; re-read the state when the
    // system screen closes again.
    var batteryRefresh by remember { mutableIntStateOf(0) }
    val batteryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        batteryRefresh++
    }
    val batteryAllowed = remember(batteryRefresh) { BatteryOptimization.isIgnoring(context) }

    Scaffold { padding ->
        LazyColumn(
            // The status bar's height is padding of the list itself (not of its content), so what scrolls up is
            // cut off below the clock instead of running underneath it.
            modifier = Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 4.dp,
                bottom = padding.calculateBottomPadding() + 40.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            item { ScreenHeader(title = "Settings", subtitle = "Make SHARE64 yours", onBack = onBack) }

            // ---- Device -------------------------------------------------------------
            item { SectionLabel("Device") }
            item {
                SettingRow(
                    index = 0, count = 1, accent = 0,
                    icon = Icons.Default.Person,
                    title = "Device name",
                    subtitle = settings.deviceName,
                    onClick = { editName = true },
                )
            }

            // ---- Network ------------------------------------------------------------
            item { SectionLabel("Network") }
            item {
                val active = ui.port
                SettingRow(
                    index = 0, count = 7, accent = 1,
                    icon = ShareIcons.Lan,
                    title = "Port",
                    subtitle = if (active > 0 && active != settings.port) "${settings.port} (in use: $active)" else settings.port.toString(),
                    onClick = { editPort = true },
                )
            }
            item {
                SettingRow(
                    index = 1, count = 7, accent = 1,
                    icon = Icons.Default.Settings,
                    title = "Keep receiving in background",
                    subtitle = "Stay visible to other devices while SHARE64 is closed",
                    onClick = { vm.setReceiveInBackground(!settings.receiveInBackground) },
                    trailing = { Switch(checked = settings.receiveInBackground, onCheckedChange = null) },
                )
            }
            item {
                SettingRow(
                    index = 2, count = 7, accent = 1,
                    icon = Icons.Default.Settings,
                    title = "Accept files automatically",
                    subtitle = "Anyone on your Wi-Fi can send you files without asking. Leave off unless you trust the network.",
                    onClick = { vm.setAutoAccept(!settings.autoAccept) },
                    trailing = { Switch(checked = settings.autoAccept, onCheckedChange = null) },
                )
            }
            item {
                SettingRow(
                    index = 3, count = 7, accent = 1,
                    icon = Icons.Default.CheckCircle,
                    title = "Accept from paired devices",
                    subtitle = "Files from devices you paired by scanning a QR code arrive without asking.",
                    onClick = { vm.setAutoAcceptTrusted(!settings.autoAcceptTrusted) },
                    trailing = { Switch(checked = settings.autoAcceptTrusted, onCheckedChange = null) },
                )
            }
            item {
                SettingRow(
                    index = 4, count = 7, accent = 1,
                    icon = Icons.Default.Person,
                    title = "Paired devices",
                    subtitle = if (paired.isEmpty()) "None yet. Scan another device's QR code to pair."
                    else paired.joinToString(", ") { it.name },
                    onClick = if (paired.isEmpty()) null else ({ showPaired = true }),
                )
            }
            item {
                SettingRow(
                    index = 5, count = 7, accent = 1,
                    icon = Icons.Default.Close,
                    title = "Blocked devices",
                    subtitle = if (blocked.isEmpty()) "None. Block a device from its incoming-file prompt."
                    else blocked.joinToString(", ") { it.name },
                    onClick = if (blocked.isEmpty()) null else ({ showBlocked = true }),
                )
            }
            item {
                SettingRow(
                    index = 6, count = 7, accent = 1,
                    icon = ShareIcons.Lan,
                    title = "Your address",
                    subtitle = if (ui.addresses.isEmpty()) "Not connected to a network"
                    else ui.addresses.joinToString("\n") { if (ui.port > 0) "$it:${ui.port}" else it },
                )
            }

            // ---- Reliability --------------------------------------------------------
            item { SectionLabel("Reliability") }
            item {
                SettingRow(
                    index = 0, count = 1, accent = 2,
                    icon = Icons.Default.CheckCircle,
                    title = "Keep running with the screen off",
                    subtitle = if (batteryAllowed) {
                        "Allowed. Android won't pause SHARE64 while the phone is locked."
                    } else {
                        "Recommended: stops Android from pausing big transfers when the screen turns off."
                    },
                    onClick = {
                        try {
                            batteryLauncher.launch(
                                if (batteryAllowed) BatteryOptimization.settingsIntent()
                                else BatteryOptimization.requestIntent(context),
                            )
                        } catch (_: Exception) {
                            runCatching { batteryLauncher.launch(BatteryOptimization.settingsIntent()) }
                        }
                    },
                )
            }

            // ---- Storage ------------------------------------------------------------
            item { SectionLabel("Storage") }
            val folderRows = if (settings.customDownloadFolder) 2 else 1
            item {
                SettingRow(
                    index = 0, count = folderRows + 1, accent = 2,
                    icon = ShareIcons.Folder,
                    title = "Download folder",
                    subtitle = settings.downloadLabel,
                    onClick = { folderPicker.launch(null) },
                )
            }
            if (settings.customDownloadFolder) {
                item {
                    SettingRow(
                        index = 1, count = 3, accent = 2,
                        icon = Icons.Default.Refresh,
                        title = "Use the default folder",
                        subtitle = "Downloads/SHARE64",
                        onClick = { vm.setDownloadFolder(null) },
                    )
                }
            }
            item {
                SettingRow(
                    index = folderRows, count = folderRows + 1, accent = 2,
                    icon = ShareIcons.Folder,
                    title = "Sort files by type",
                    subtitle = "Photos go to Pictures, videos to Movies and music to Music (in SHARE64 folders). Everything else stays in the download folder.",
                    onClick = { vm.setSortByType(!settings.sortByType) },
                    trailing = { Switch(checked = settings.sortByType, onCheckedChange = null) },
                )
            }

            // ---- Share with anyone --------------------------------------------------
            item { SectionLabel("Share with anyone") }
            item {
                SettingRow(
                    index = 0, count = 3, accent = 1,
                    icon = Icons.Default.CheckCircle,
                    title = "Ask for a PIN",
                    subtitle = "A new 4-digit PIN for every session, shown next to the QR code. Browsers must type it before they can ask to join.",
                    onClick = { vm.setWebRequirePin(!settings.webRequirePin) },
                    trailing = { Switch(checked = settings.webRequirePin, onCheckedChange = null) },
                )
            }
            item {
                SettingRow(
                    index = 1, count = 3, accent = 1,
                    icon = Icons.Default.Refresh,
                    title = "Time limit",
                    subtitle = webTimeLabel(settings.webTimeLimitMinutes) + ". Tap to change. The session ends by itself.",
                    onClick = { vm.setWebTimeLimit(nextChoice(WebShareLimits.MINUTES, settings.webTimeLimitMinutes)) },
                )
            }
            item {
                SettingRow(
                    index = 2, count = 3, accent = 1,
                    icon = ShareIcons.ArrowDown,
                    title = "Download limit",
                    subtitle = webDownloadsLabel(settings.webDownloadLimit) + ". Tap to change. A ZIP counts as one.",
                    onClick = { vm.setWebDownloadLimit(nextChoice(WebShareLimits.DOWNLOADS, settings.webDownloadLimit)) },
                )
            }

            // ---- Appearance ---------------------------------------------------------
            item { SectionLabel("Appearance") }
            item {
                val modes = ThemeMode.entries
                SettingRow(
                    index = 0, count = 3, accent = 0,
                    icon = ShareIcons.DarkMode,
                    title = "Theme",
                    content = {
                        ExpressiveToggleGroup(
                            options = modes.map { mode ->
                                when (mode) {
                                    ThemeMode.SYSTEM -> "System"
                                    ThemeMode.LIGHT -> "Light"
                                    ThemeMode.DARK -> "Dark"
                                }
                            },
                            selectedIndex = modes.indexOf(settings.themeMode),
                            onSelect = { vm.setThemeMode(modes[it]) },
                        )
                    },
                )
            }
            item {
                SettingRow(
                    index = 1, count = 3, accent = 0,
                    icon = ShareIcons.Palette,
                    title = "Dynamic color",
                    subtitle = if (dynamicSupported) "Use colors from your wallpaper (Material You)" else "Needs Android 12 or newer",
                    enabled = dynamicSupported,
                    onClick = { vm.setDynamicColor(!settings.dynamicColor) },
                    trailing = { Switch(checked = settings.dynamicColor && dynamicSupported, onCheckedChange = null, enabled = dynamicSupported) },
                )
            }
            item {
                SettingRow(
                    index = 2, count = 3, accent = 0,
                    icon = ShareIcons.DarkMode,
                    title = "AMOLED dark mode",
                    subtitle = "Pure black backgrounds in dark theme. Saves battery on OLED screens.",
                    onClick = { vm.setAmoled(!settings.amoled) },
                    trailing = { Switch(checked = settings.amoled, onCheckedChange = null) },
                )
            }

            // ---- Updates ------------------------------------------------------------
            item { SectionLabel("Updates") }
            item {
                SettingRow(
                    index = 0, count = 2, accent = 1,
                    icon = ShareIcons.Download,
                    title = "Check for updates",
                    subtitle = UpdateText.settingsStatus(updateState, UpdateManager.lastCheckMs, System.currentTimeMillis()),
                    enabled = updateState != UpdateState.Checking,
                    onClick = { if (updateState.isActionable) UpdateManager.showSheet() else UpdateManager.checkNow() },
                    trailing = {
                        if (updateState == UpdateState.Checking) ExpressiveLoading(indicatorSize = 30.dp)
                    },
                )
            }
            item {
                SettingRow(
                    index = 1, count = 2, accent = 1,
                    icon = Icons.Default.Refresh,
                    title = "Check when the app opens",
                    subtitle = "Looks for a new release on GitHub, at most every few hours",
                    onClick = { vm.setAutoUpdateCheck(!settings.autoUpdateCheck) },
                    trailing = { Switch(checked = settings.autoUpdateCheck, onCheckedChange = null) },
                )
            }

            // ---- About --------------------------------------------------------------
            item { SectionLabel("About") }
            item {
                SettingRow(
                    index = 0, count = 2, accent = 2,
                    icon = Icons.Default.Info,
                    title = "About SHARE64",
                    subtitle = "Version ${appBuild.versionName} · ${appBuild.abiLabel} · developer and links",
                    onClick = onOpenAbout,
                )
            }
            item {
                SettingRow(
                    index = 1, count = 2, accent = 2,
                    icon = Icons.Default.Share,
                    title = "Share debug log",
                    subtitle = "A report to send when something does not work. It has no file names or device names.",
                    onClick = { scope.launch { shareDebugReport(context, vm.buildDebugReport()) } },
                )
            }
        }
    }

    if (showBlocked) {
        BlockedDevicesDialog(
            devices = blocked,
            onUnblock = vm::unblock,
            onDismiss = { showBlocked = false },
        )
    }

    if (showPaired) {
        PairedDevicesDialog(
            devices = paired,
            onForget = vm::forgetPaired,
            onDismiss = { showPaired = false },
        )
    }

    if (editName) {
        TextInputDialog(
            title = "Device name",
            label = "Name",
            initial = settings.deviceName,
            supporting = "This is how other devices see you. Sharing restarts when you change it.",
            maxLength = PeerTxt.MAX_NAME_CHARS,
            validate = { if (it.isBlank()) "Name can't be empty" else null },
            onConfirm = {
                vm.setDeviceName(it)
                editName = false
            },
            onDismiss = { editName = false },
        )
    }

    if (editPort) {
        TextInputDialog(
            title = "Receiver port",
            label = "Port",
            initial = settings.port.toString(),
            supporting = "Devices find each other automatically; you only need this for manual connections. " +
                "Sharing restarts when you change it.",
            keyboardType = KeyboardType.Number,
            maxLength = 5,
            neutralLabel = "Default",
            onNeutral = {
                vm.setPort(PortRules.DEFAULT)
                editPort = false
            },
            validate = { PortRules.error(it) },
            onConfirm = {
                PortRules.parse(it)?.let(vm::setPort)
                editPort = false
            },
            onDismiss = { editPort = false },
        )
    }
}

/** Opens the share sheet with the debug report as text (email, a chat app, a note...). */
private fun shareDebugReport(context: Context, report: String) {
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_SUBJECT, "SHARE64 debug report")
        .putExtra(Intent.EXTRA_TEXT, report)
    context.startActivity(Intent.createChooser(send, "Share debug log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** The devices this one is paired with, each with a Forget button. */
@Composable
private fun PairedDevicesDialog(devices: List<PairedDevice>, onForget: (String) -> Unit, onDismiss: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(40.dp),
        containerColor = scheme.surfaceContainerHigh,
        title = { Text("Paired devices", style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (devices.isEmpty()) {
                    Text("No paired devices.", style = MaterialTheme.typography.bodyLarge)
                }
                devices.forEach { d ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(d.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "ID " + d.id.take(8),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        ExpressiveButton(onClick = { onForget(d.id) }, kind = ButtonKind.Tonal) { Text("Forget") }
                    }
                }
                Text(
                    "A forgotten device asks before sending again. It can pair again by scanning a QR code.",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { ExpressiveButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun BlockedDevicesDialog(devices: List<BlockedDevice>, onUnblock: (String) -> Unit, onDismiss: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(40.dp),
        containerColor = scheme.surfaceContainerHigh,
        title = { Text("Blocked devices", style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (devices.isEmpty()) {
                    Text("No blocked devices.", style = MaterialTheme.typography.bodyLarge)
                }
                devices.forEach { d ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(d.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "ID " + d.id.take(8),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        ExpressiveButton(onClick = { onUnblock(d.id) }, kind = ButtonKind.Tonal) { Text("Unblock") }
                    }
                }
                Text(
                    "A blocked device can't send you anything, and you are never asked about it. It is not told that it was blocked.",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { ExpressiveButton(onClick = onDismiss) { Text("Done") } },
    )
}

/** The next value of [choices] after [current], wrapping around (a value that is not in the list starts over). */
private fun nextChoice(choices: List<Int>, current: Int): Int {
    val i = choices.indexOf(current)
    return choices[(i + 1) % choices.size]
}

private fun webTimeLabel(minutes: Int): String = when {
    minutes <= 0 -> "No time limit"
    minutes < 60 -> "Ends after $minutes minutes"
    minutes == 60 -> "Ends after 1 hour"
    else -> "Ends after ${minutes / 60} hours"
}

private fun webDownloadsLabel(count: Int): String = when {
    count <= 0 -> "No download limit"
    count == 1 -> "Ends after 1 file is downloaded"
    else -> "Ends after $count files are downloaded"
}

/**
 * One row of a segmented settings group. [accent] picks the colour of the cookie icon badge
 * (0 primary, 1 tertiary, 2 secondary). [content] sits under the text (e.g. a button group).
 */
@Composable
private fun SettingRow(
    index: Int,
    count: Int,
    accent: Int,
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null,
    content: @Composable (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val palette = cardPalette(accent)
    val shape = segmentedShape(index, count)
    val body: @Composable () -> Unit = {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CookieBadge(
                    size = 50.dp,
                    color = if (enabled) palette.container else scheme.surfaceVariant,
                    lobes = 8,
                    amplitude = 0.07f,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (enabled) palette.onContainer else scheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        color = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.38f),
                    )
                    if (subtitle != null) {
                        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                    }
                }
                trailing?.invoke()
            }
            content?.invoke()
        }
    }
    if (onClick != null) {
        Surface(
            onClick = onClick,
            enabled = enabled,
            shape = shape,
            color = scheme.surfaceContainerHigh,
            modifier = modifier.fillMaxWidth(),
            content = body,
        )
    } else {
        Surface(shape = shape, color = scheme.surfaceContainerHigh, modifier = modifier.fillMaxWidth(), content = body)
    }
}
