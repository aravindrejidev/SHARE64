package com.share64.app.tv.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.share64.app.core.AppInfo
import com.share64.app.core.SpaceCheck
import com.share64.app.core.StorageAccess
import com.share64.app.core.UpdateManager
import com.share64.app.core.UpdateState
import com.share64.app.core.UpdateText
import com.share64.app.core.isActionable
import com.share64.app.core.TransferItem
import com.share64.app.core.R as CoreR
import com.share64.app.tv.TvUiState
import com.share64.app.tv.TvViewModel
import com.share64.network.DiscoveryStatus
import com.share64.network.PeerTxt
import com.share64.network.web.WebShareLimits
import com.share64.network.web.ClientState
import kotlinx.coroutines.delay

/** Why the file picker is open: send to the device that was chosen, or start a "Share with anyone" session. */
private enum class PickPurpose { SEND, WEB }

@Composable
fun TvHomeScreen(vm: TvViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val settings by vm.settingsState.collectAsStateWithLifecycle()
    val pairedCount by vm.pairedCount.collectAsStateWithLifecycle()
    val blockedCount by vm.blockedCount.collectAsStateWithLifecycle()
    val shortage by vm.spaceShortage.collectAsStateWithLifecycle()
    val debugLog by vm.debugLog.collectAsStateWithLifecycle()
    val notes by vm.notes.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showSettings by remember { mutableStateOf(false) }
    var showQr by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    val web by vm.webShare.collectAsStateWithLifecycle()
    val startTick by vm.startTick.collectAsStateWithLifecycle()
    var pickPurpose by remember { mutableStateOf<PickPurpose?>(null) } // in-app file picker open
    var askAccess by remember { mutableStateOf<PickPurpose?>(null) } // "allow access to files" dialog open
    var pickTarget by remember { mutableStateOf("") }
    var showWeb by remember { mutableStateOf(false) }
    val updateState by UpdateManager.state.collectAsStateWithLifecycle()
    val updateSheetVisible by UpdateManager.sheetVisible.collectAsStateWithLifecycle()
    val installedVersion = remember { AppInfo.read(context).versionName }
    var toast by remember { mutableStateOf<String?>(null) }
    val firstItem = remember { FocusRequester() }

    // Fallback for TVs that do have a system picker but won't let SHARE64 browse storage itself.
    val systemPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        vm.onFilesPicked(uris)
    }
    val systemWebPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.startWebShareUris(uris) { ok -> showWeb = ok }
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val purpose = askAccess
        if (granted && purpose != null) {
            askAccess = null
            pickPurpose = purpose
        }
    }

    // Most TV boxes (Fire TV, many Android TV builds) have no system file picker, so SHARE64 has its own.
    fun startPicking(purpose: PickPurpose) {
        if (StorageAccess.granted(context)) pickPurpose = purpose else askAccess = purpose
    }

    fun openWebShare() {
        if (web != null) showWeb = true else startPicking(PickPurpose.WEB)
    }

    fun useSystemPicker(purpose: PickPurpose) {
        try {
            if (purpose == PickPurpose.SEND) systemPicker.launch(arrayOf("*/*")) else systemWebPicker.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            toast = "This TV has no system file picker either."
        }
    }

    fun allowStorage() {
        try {
            if (StorageAccess.needsSettingsScreen) {
                if (!StorageAccess.openSettings(context)) toast = "This TV has no screen for file access. Try the system picker."
            } else {
                storagePermission.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        } catch (_: ActivityNotFoundException) {
            toast = "This TV can't show the permission question. Try the system picker."
        }
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    LaunchedEffect(Unit) { vm.messages.collect { toast = it } }
    LaunchedEffect(toast) {
        if (toast != null) {
            delay(4_000)
            toast = null
        }
    }
    // Back from the system "All files access" screen: carry on with what the person wanted to do.
    LaunchedEffect(startTick) {
        val purpose = askAccess
        if (purpose != null && StorageAccess.granted(context)) {
            askAccess = null
            pickPurpose = purpose
        }
    }
    LaunchedEffect(web == null) { if (web == null) showWeb = false }
    val waitingDevices = web?.clients?.count { it.state == ClientState.PENDING } ?: 0
    LaunchedEffect(waitingDevices) {
        if (waitingDevices > 0 && !showWeb) toast = "A device is waiting for your OK in Share with anyone"
    }
    // Start with focus on the first tile so the remote works immediately.
    LaunchedEffect(Unit) {
        delay(500)
        runCatching { firstItem.requestFocus() }
    }

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // 48 x 27 dp keeps content inside the TV overscan-safe area.
        Column(modifier = Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 27.dp)) {
            TvHeader(state, onAbout = { showAbout = true }, onSettings = { showSettings = true })
            ProblemBanner(state)

            SectionTitle("Send to a nearby device", count = state.peers.size)
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            ) {
                itemsIndexed(state.peers, key = { _, peer -> peer.id }) { index, peer ->
                    DeviceTile(
                        peer = peer,
                        index = index,
                        modifier = if (index == 0) Modifier.focusRequester(firstItem) else Modifier,
                        onClick = {
                            vm.chooseTarget(peer)
                            pickTarget = peer.displayName
                            startPicking(PickPurpose.SEND)
                        },
                    )
                }
                item(key = "manual") {
                    ActionTile(
                        title = "Connect with QR",
                        subtitle = if (state.peers.isEmpty()) "Nothing found yet" else "Scan with your phone",
                        modifier = if (state.peers.isEmpty()) Modifier.focusRequester(firstItem) else Modifier,
                        onClick = { showQr = true },
                    )
                }
                item(key = "web") {
                    ActionTile(
                        title = "Share with anyone",
                        subtitle = when {
                            web == null -> "No app needed"
                            waitingDevices > 0 -> "$waitingDevices waiting for you"
                            else -> "Running \u00B7 open"
                        },
                        icon = TvIcons.Link,
                        highlight = web != null,
                        onClick = { openWebShare() },
                    )
                }
            }
            Spacer(Modifier.height(12.dp))

            Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                TransferColumn(
                    title = "Incoming",
                    emptyText = "Files sent to this TV appear here.",
                    items = state.incoming,
                    vm = vm,
                    context = context,
                    onMessage = { toast = it },
                    modifier = Modifier.weight(1f),
                )
                TransferColumn(
                    title = "Outgoing",
                    emptyText = "Pick a device above to send files.",
                    items = state.outgoing,
                    vm = vm,
                    context = context,
                    onMessage = { toast = it },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        toast?.let { text ->
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.inverseSurface,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 48.dp),
            ) {
                Text(
                    text,
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 14.dp),
                )
            }
        }
    }

    // A text or link from another device (after any file offer has been answered).
    notes.firstOrNull()?.takeIf { state.offer == null }?.let { note ->
        val closeFocus = remember(note.id) { FocusRequester() }
        TvDialog(onDismiss = { vm.dismissNote(note.id) }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                CookieBadge(size = 72.dp, color = MaterialTheme.colorScheme.tertiary, lobes = 9, amplitude = 0.09f, spin = true) {
                    Icon(
                        TvIcons.Link,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiary,
                        modifier = Modifier.size(34.dp),
                    )
                }
                Text("Text from ${note.sender}", style = MaterialTheme.typography.headlineMedium)
            }
            Text(note.text, style = MaterialTheme.typography.titleMedium, maxLines = 12, overflow = TextOverflow.Ellipsis)
            TvButton("Close", onClick = { vm.dismissNote(note.id) }, primary = true, modifier = Modifier.focusRequester(closeFocus))
            LaunchedEffect(note.id) {
                delay(150)
                runCatching { closeFocus.requestFocus() }
            }
        }
    }

    state.offer?.let { offer ->
        val acceptFocus = remember(offer.id) { FocusRequester() }
        val declineFocus = remember(offer.id) { FocusRequester() }
        TvDialog(onDismiss = {}) { // must be answered with Accept or Decline
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                CookieBadge(size = 72.dp, color = MaterialTheme.colorScheme.tertiary, lobes = 9, amplitude = 0.09f, spin = true) {
                    Icon(
                        TvIcons.ArrowDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiary,
                        modifier = Modifier.size(34.dp),
                    )
                }
                Text(if (offer.files > 0) "Incoming folder" else "Incoming file", style = MaterialTheme.typography.headlineMedium)
            }
            Text(
                if (offer.files > 0) "${offer.sender} wants to send you the folder “${offer.fileName}” (${offer.files} files, ${offer.size})."
                else "${offer.sender} wants to send you “${offer.fileName}” (${offer.size}).",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                if (offer.trusted) "Paired device" else "Not paired. Accept only if you know who this is.",
                style = MaterialTheme.typography.bodyLarge,
                color = if (offer.trusted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            shortage?.let {
                // The file will not fit: say so now, not after Accept was pressed and refused.
                Text(
                    SpaceCheck.describe(it),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                TvButton(
                    "Accept",
                    onClick = { vm.accept(offer.id) },
                    primary = true,
                    enabled = shortage == null,
                    modifier = Modifier.focusRequester(acceptFocus),
                )
                TvButton("Decline", onClick = { vm.decline(offer.id) }, modifier = Modifier.focusRequester(declineFocus))
                if (offer.senderId != null) TvButton("Block this device", onClick = { vm.blockSender(offer) })
            }
            LaunchedEffect(offer.id, shortage == null) {
                delay(150)
                runCatching { (if (shortage == null) acceptFocus else declineFocus).requestFocus() }
            }
        }
    }

    askAccess?.let { purpose ->
        TvStorageAccessDialog(
            onAllow = { allowStorage() },
            onSystemPicker = {
                askAccess = null
                useSystemPicker(purpose)
            },
            onDismiss = { askAccess = null },
        )
    }

    pickPurpose?.let { purpose ->
        val sending = purpose == PickPurpose.SEND
        TvFilePicker(
            title = if (sending) "Choose files to send" else "Choose files to share",
            destination = if (sending) pickTarget else "Anyone with the link",
            confirmLabel = { n ->
                when {
                    n == 0 -> if (sending) "Tick files to send" else "Tick files to share"
                    sending -> if (n == 1) "Send 1 file" else "Send $n files"
                    else -> if (n == 1) "Share 1 file" else "Share $n files"
                }
            },
            onConfirmFolder = if (sending) ({ folder: java.io.File -> pickPurpose = null; vm.onFolderChosen(folder) }) else null,
            onConfirm = { files ->
                pickPurpose = null
                if (sending) vm.onFilesChosen(files) else vm.startWebShare(files) { ok -> showWeb = ok }
            },
            onClose = { pickPurpose = null },
        )
    }

    if (showWeb) {
        val session = web
        if (session != null) {
            TvWebShareDialog(
                web = session,
                onStop = {
                    vm.stopWebShare()
                    showWeb = false
                },
                onAutoAllow = vm::setWebAutoAllow,
                onApprove = vm::approveWebClient,
                onDeny = vm::denyWebClient,
                onRemove = vm::removeWebClient,
                onDismiss = { showWeb = false },
            )
        }
    }

    // The pairing secret lives only while this TV's own QR code is on screen.
    DisposableEffect(showQr) {
        vm.setPairingActive(showQr)
        onDispose { vm.setPairingActive(false) }
    }

    if (showQr) {
        TvQrDialog(
            payload = state.qrPayload,
            deviceName = state.deviceName,
            status = state.status,
            address = state.addresses.firstOrNull().orEmpty() + if (state.port > 0) ":${state.port}" else "",
            peers = state.peers,
            onDismiss = { showQr = false },
        )
    }

    if (updateSheetVisible && updateState.isActionable) {
        TvUpdateDialog(
            state = updateState,
            currentVersion = installedVersion,
            onDismiss = { UpdateManager.dismissSheet() },
        )
    }

    if (showAbout) {
        val build = remember { AppInfo.read(context) }
        val closeFocus = remember { FocusRequester() }
        TvDialog(onDismiss = { showAbout = false }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                CookieBadge(size = 120.dp, color = Color(0xFF070607), lobes = 12, amplitude = 0.05f, spin = true) {
                    Image(
                        painter = painterResource(CoreR.drawable.logo_mark),
                        contentDescription = "SHARE64 logo",
                        modifier = Modifier.padding(22.dp),
                    )
                }
                Column {
                    Text(AppInfo.APP_NAME, style = MaterialTheme.typography.headlineLarge)
                    Text(
                        "Version ${build.versionName} · ${build.abiLabel}",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(AppInfo.TAGLINE, style = MaterialTheme.typography.bodyLarge)
            Text(
                "Developer: ${AppInfo.DEVELOPER_NAME} · github.com/${AppInfo.DEVELOPER_GITHUB}",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                "Source code and releases: ${AppInfo.REPO_URL}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TvButton("Close", onClick = { showAbout = false }, primary = true, modifier = Modifier.focusRequester(closeFocus))
            LaunchedEffect(Unit) {
                delay(150)
                runCatching { closeFocus.requestFocus() }
            }
        }
    }

    debugLog?.let { log ->
        val lines = remember(log) { log.lines() }
        val preview = remember(log) { lines.take(DEBUG_PREVIEW_LINES).joinToString("\n") }
        TvDialog(onDismiss = { vm.closeDebugLog() }) {
            Text("Debug log", style = MaterialTheme.typography.headlineMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                TvButton("Save to Downloads", onClick = { vm.saveDebugLog() }, primary = true)
                TvButton("Close", onClick = { vm.closeDebugLog() })
            }
            Text(
                "Saving puts a text file next to your received files. Send it from here to a phone with SHARE64 " +
                    "to attach it to a bug report. It has no file names, device names or keys.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                preview + if (lines.size > DEBUG_PREVIEW_LINES) "\n\u2026 ${lines.size - DEBUG_PREVIEW_LINES} more lines in the saved file" else "",
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )
        }
    }

    if (showSettings) {
        var name by remember(settings.deviceName) { mutableStateOf(settings.deviceName) }
        TvDialog(onDismiss = { showSettings = false }) {
            Text("Settings", style = MaterialTheme.typography.headlineMedium)
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(PeerTxt.MAX_NAME_CHARS) },
                singleLine = true,
                label = { Text("Device name") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (name.isNotBlank()) vm.setDeviceName(name.trim()) }),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                TvButton(
                    "Save name",
                    onClick = { vm.setDeviceName(name.trim()) },
                    primary = true,
                    enabled = name.isNotBlank() && name.trim() != settings.deviceName,
                )
                TvButton("Close", onClick = { showSettings = false })
            }
            TvToggleRow(
                title = "Keep receiving in background",
                subtitle = "Stay visible to other devices while SHARE64 is closed.",
                checked = settings.receiveInBackground,
                onChange = { vm.setReceiveInBackground(it) },
            )
            TvToggleRow(
                title = "Check for updates when the app opens",
                subtitle = UpdateText.settingsStatus(updateState, UpdateManager.lastCheckMs, System.currentTimeMillis()),
                checked = settings.autoUpdateCheck,
                onChange = { vm.setAutoUpdateCheck(it) },
            )
            TvButton(
                if (updateState.isActionable) "Update available \u2014 show" else "Check for updates now",
                onClick = {
                    if (updateState.isActionable) UpdateManager.showSheet() else UpdateManager.checkNow()
                    showSettings = false
                },
                enabled = updateState != UpdateState.Checking,
            )
            TvToggleRow(
                title = "Accept files automatically",
                subtitle = "Anyone on your Wi-Fi can send files without asking.",
                checked = settings.autoAccept,
                onChange = { vm.setAutoAccept(it) },
            )
            TvToggleRow(
                title = "Accept from paired devices",
                subtitle = "Files from devices you paired by scanning this TV's QR code arrive without asking.",
                checked = settings.autoAcceptTrusted,
                onChange = { vm.setAutoAcceptTrusted(it) },
            )
            if (pairedCount > 0) {
                TvButton(
                    "Forget $pairedCount paired device${if (pairedCount == 1) "" else "s"}",
                    onClick = { vm.forgetAllPaired() },
                )
            }
            if (blockedCount > 0) {
                TvButton(
                    "Unblock $blockedCount device${if (blockedCount == 1) "" else "s"}",
                    onClick = { vm.unblockAll() },
                )
            }
            TvToggleRow(
                title = "Sort files by type",
                subtitle = "Photos go to Pictures, videos to Movies and music to Music (in SHARE64 folders).",
                checked = settings.sortByType,
                onChange = { vm.setSortByType(it) },
            )
            TvToggleRow(
                title = "Ask for a PIN when sharing with anyone",
                subtitle = "A new 4-digit PIN for every session, shown next to the QR code.",
                checked = settings.webRequirePin,
                onChange = { vm.setWebRequirePin(it) },
            )
            TvButton(
                "Web share time limit: " + tvTimeLabel(settings.webTimeLimitMinutes),
                onClick = { vm.setWebTimeLimit(tvNextChoice(WebShareLimits.MINUTES, settings.webTimeLimitMinutes)) },
            )
            TvButton(
                "Web share download limit: " + tvDownloadsLabel(settings.webDownloadLimit),
                onClick = { vm.setWebDownloadLimit(tvNextChoice(WebShareLimits.DOWNLOADS, settings.webDownloadLimit)) },
            )
            TvButton("Debug log", onClick = { vm.openDebugLog() })
            Text(
                if (state.addresses.isEmpty()) "Not connected to a network"
                else "Your address: " + state.addresses.joinToString(", ") { if (state.port > 0) "$it:${state.port}" else it },
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Received files are saved in ${vm.saveLocation}.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Cookie logo, big title, a status pill and the About / Settings buttons. */
@Composable
private fun TvHeader(state: TvUiState, onAbout: () -> Unit, onSettings: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        CookieBadge(size = 68.dp, color = scheme.primary, lobes = 9, amplitude = 0.09f, spin = true) {
            Icon(TvIcons.Wifi, contentDescription = null, tint = scheme.onPrimary, modifier = Modifier.size(32.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text("SHARE64", style = MaterialTheme.typography.displaySmall)
            Text(
                "Visible as ${state.deviceName}",
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onSurfaceVariant,
            )
        }
        StatusPill(state)
        TvButton("About", onClick = onAbout, icon = Icons.Default.Info)
        TvButton("Settings", onClick = onSettings, icon = Icons.Default.Settings)
    }
}

@Composable
private fun StatusPill(state: TvUiState) {
    val scheme = MaterialTheme.colorScheme
    val problem = state.status is DiscoveryStatus.NoNetwork || state.status is DiscoveryStatus.Error
    val text = when (val s = state.status) {
        is DiscoveryStatus.NoNetwork -> "No network"
        is DiscoveryStatus.Error -> "Problem"
        is DiscoveryStatus.Running -> "Ready \u00B7 ${s.address}${if (state.port > 0) ":${state.port}" else ""}"
        is DiscoveryStatus.Stopped -> "Starting\u2026"
    }
    val container = when {
        problem -> scheme.errorContainer
        state.status is DiscoveryStatus.Running -> scheme.tertiaryContainer
        else -> scheme.surfaceContainerHigh
    }
    val content = when {
        problem -> scheme.onErrorContainer
        state.status is DiscoveryStatus.Running -> scheme.onTertiaryContainer
        else -> scheme.onSurface
    }
    Surface(shape = CircleShape, color = container, contentColor = content) {
        Text(
            text,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
        )
    }
}

/** The long explanation, shown only when something is wrong. */
@Composable
private fun ProblemBanner(state: TvUiState) {
    val scheme = MaterialTheme.colorScheme
    val text = when (val s = state.status) {
        is DiscoveryStatus.NoNetwork -> "No network. Connect this TV to the same Wi-Fi or Ethernet as the other device."
        is DiscoveryStatus.Error -> "Discovery problem (${s.message}). Retrying\u2026"
        else -> return
    }
    Surface(
        shape = RoundedCornerShape(32.dp),
        color = scheme.errorContainer,
        contentColor = scheme.onErrorContainer,
        modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CookieBadge(size = 44.dp, color = scheme.error, lobes = 8, amplitude = 0.08f) {
                Icon(Icons.Default.Warning, contentDescription = null, tint = scheme.onError, modifier = Modifier.size(24.dp))
            }
            Text(text, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun TransferColumn(
    title: String,
    emptyText: String,
    items: List<TransferItem>,
    vm: TvViewModel,
    context: Context,
    onMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        SectionTitle(title, count = items.size)
        if (items.isEmpty()) {
            Text(emptyText, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(vertical = 8.dp, horizontal = 8.dp),
            ) {
                items(items, key = { it.id }) { t ->
                    TvTransferRow(
                        item = t,
                        onCancel = { vm.cancel(t.id) },
                        onDismiss = { vm.dismiss(t.id) },
                        onOpen = {
                            val uri = vm.receivedUri(t.id)
                            if (uri == null || !openFile(context, uri)) onMessage("No app on this TV can open that file")
                        },
                    )
                }
            }
        }
    }
}

private fun openFile(context: Context, uri: Uri): Boolean {
    val mime = context.contentResolver.getType(uri) ?: "*/*"
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}

/** How many lines of the debug report the TV shows; the saved file has all of it. */
private const val DEBUG_PREVIEW_LINES = 45

/** The next value of [choices] after [current], wrapping around (a value that is not in the list starts over). */
private fun tvNextChoice(choices: List<Int>, current: Int): Int {
    val i = choices.indexOf(current)
    return choices[(i + 1) % choices.size]
}

private fun tvTimeLabel(minutes: Int): String = when {
    minutes <= 0 -> "none"
    minutes < 60 -> "$minutes min"
    minutes == 60 -> "1 hour"
    else -> "${minutes / 60} hours"
}

private fun tvDownloadsLabel(count: Int): String = if (count <= 0) "none" else "$count file${if (count == 1) "" else "s"}"
