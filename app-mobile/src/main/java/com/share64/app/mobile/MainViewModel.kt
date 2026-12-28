package com.share64.app.mobile

import android.app.Application
import android.content.Intent
import android.os.Build
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.share64.app.core.AppSettings
import com.share64.app.core.DownloadLocations
import com.share64.app.core.FolderActivity
import com.share64.app.core.FolderScan
import com.share64.app.core.FolderScanner
import com.share64.app.core.FolderSender
import com.share64.app.core.Formatting
import com.share64.app.core.TooManyFilesException
import com.share64.app.core.AppInfo
import com.share64.app.core.DebugReport
import com.share64.app.core.OutgoingFile
import com.share64.app.core.OutgoingFiles
import com.share64.app.core.PortRules
import com.share64.app.core.SavedFile
import com.share64.core.Direction
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import com.share64.app.core.ShareRuntime
import com.share64.app.core.SpaceCheck
import com.share64.app.core.WebShareOptions
import com.share64.app.core.ShareService
import com.share64.app.core.ThemeMode
import com.share64.app.core.ReceivedNote
import com.share64.app.core.TextNotes
import com.share64.app.core.TransferItem
import com.share64.app.core.TransferPresenter
import com.share64.app.core.WebDownloadException
import com.share64.app.core.WebDownloader
import com.share64.app.core.WebDownloads
import com.share64.app.core.WebFileInfo
import com.share64.app.core.WebShareHost
import com.share64.core.TransferSnapshot
import com.share64.core.TransferState
import com.share64.network.BlockedDevice
import com.share64.network.BlockedDevices
import com.share64.network.ConnectInfo
import com.share64.network.DeviceIdentity
import com.share64.network.DiscoveryStatus
import com.share64.network.PairedDevice
import com.share64.network.PairedDevices
import com.share64.network.PeerDevice
import com.share64.network.QrConnectResult
import com.share64.network.QrParse
import com.share64.network.QrPayload
import com.share64.network.web.WebClient
import com.share64.network.web.WebShareLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** How long a Direct Share waits for the chosen device to be found. */
private const val DIRECT_SHARE_WAIT_MS = 8_000L

/** [trusted]: the sender is one of our paired devices (its identity was verified when it was paired). */
data class IncomingOffer(
    val id: Long,
    val fileName: String,
    val sender: String,
    val size: String,
    val trusted: Boolean = false,
    /** The size in bytes, to check it against the free space while the offer is still on screen. */
    val sizeBytes: Long = 0L,
    /** The id of the sender's identity key, for "Block this device"; null when unknown. */
    val senderId: String? = null,
    /** Not 0: this offer is a whole folder ([fileName] is its name) with this many files. */
    val files: Int = 0,
)

/** A folder the person picked and that waits for a device to be tapped. */
data class PendingFolder(val name: String, val files: Int, val bytes: Long, val skipped: Int)

data class MainUiState(
    val ready: Boolean = false,
    val deviceName: String = "",
    val status: DiscoveryStatus = DiscoveryStatus.Stopped,
    val addresses: List<String> = emptyList(),
    val port: Int = 0,
    val peers: List<PeerDevice> = emptyList(),
    val transfers: List<TransferItem> = emptyList(),
    val offer: IncomingOffer? = null,
    /** Every device that is waiting for this one to accept its file, newest first. */
    val offers: List<IncomingOffer> = emptyList(),
    /** The files ticked on the Send screen, waiting for a device (or a QR code) to be chosen. */
    val pendingFiles: List<OutgoingFile> = emptyList(),
    /** A picked folder that is waiting for a device (null when none). */
    val pendingFolder: PendingFolder? = null,
    /** Master switch: false means no engine, no listener, no background service, no wake locks. */
    val sharingEnabled: Boolean = true,
    /** Transfers that are moving (or reconnecting) right now. */
    val activeTransfers: Int = 0,
    /** The text of this device's QR code; null while it cannot be reached (no network, sharing off). */
    val qrPayload: String? = null,
    /** Ids (see [PeerDevice.identityId]) of the devices this one is paired with. */
    val pairedIds: Set<String> = emptySet(),
)

/** A running "share with anyone" session, as the screen shows it. */
data class WebShareUi(
    /** One link per local address (home Wi-Fi, hotspot, ...), best first. */
    val urls: List<String>,
    val sender: String,
    val files: List<WebFileInfo>,
    val totalBytes: Long,
    val clients: List<WebClient>,
    val autoAllow: Boolean,
    /** The PIN people must type (shown next to the QR code), or null when the session has none. */
    val pin: String? = null,
    /** When the time limit ends the session (epoch ms); 0 = no limit. */
    val expiresAtMs: Long = 0L,
    /** Files that may be downloaded in total; 0 = no limit. */
    val downloadLimit: Int = 0,
    /** Files downloaded completely so far. */
    val downloads: Int = 0,
)

/** Receiving a "share with anyone" session inside the app (after scanning its QR code). */
sealed interface WebDownloadUi {
    data object Idle : WebDownloadUi
    data class Connecting(val host: String) : WebDownloadUi
    data class Waiting(val sender: String) : WebDownloadUi
    /** The share is protected: the person must type its PIN ([wrong]: the last one was not right). */
    data class NeedsPin(val host: String, val wrong: Boolean = false) : WebDownloadUi
    data class Ready(val sender: String, val files: List<WebFileInfo>) : WebDownloadUi
    data class Downloading(val sender: String, val files: List<WebFileInfo>, val index: Int, val doneBytes: Long, val totalBytes: Long) : WebDownloadUi
    data class Done(val sender: String, val saved: List<SavedFile>) : WebDownloadUi
    data class Failed(val title: String, val detail: String) : WebDownloadUi
}

/** Where a QR scan stands. */
sealed interface QrUiState {
    data object Idle : QrUiState
    data object Connecting : QrUiState
    data class Connected(val peer: PeerDevice) : QrUiState
    data class Failed(val title: String, val detail: String) : QrUiState
}

data class SettingsState(
    val deviceName: String,
    val receiveInBackground: Boolean,
    val autoAccept: Boolean,
    /** Accept files without asking when they come from a paired device. */
    val autoAcceptTrusted: Boolean,
    /** Port the receiver tries first; the active one is [MainUiState.port]. */
    val port: Int,
    /** Human-readable download folder, e.g. "Downloads/SHARE64". */
    val downloadLabel: String,
    val customDownloadFolder: Boolean,
    val themeMode: ThemeMode,
    val dynamicColor: Boolean,
    val amoled: Boolean,
    /** Look for a new release whenever the app opens. */
    val autoUpdateCheck: Boolean,
    /** Put received photos, videos and music into Pictures, Movies and Music. */
    val sortByType: Boolean = false,
    /** "Share with anyone": ask for a PIN. */
    val webRequirePin: Boolean = false,
    /** "Share with anyone": minutes until the session ends by itself; 0 = no limit. */
    val webTimeLimitMinutes: Int = 0,
    /** "Share with anyone": files that may be downloaded in total; 0 = no limit. */
    val webDownloadLimit: Int = 0,
)

private data class NodeSnapshot(
    val ready: Boolean = false,
    val deviceName: String = "",
    val status: DiscoveryStatus = DiscoveryStatus.Stopped,
    val addresses: List<String> = emptyList(),
    val port: Int = 0,
    val peers: List<PeerDevice> = emptyList(),
    val transfers: Map<Long, TransferSnapshot> = emptyMap(),
    /** The pairing secret inside the QR code on display, or null when no code is shown. */
    val pairingCode: String? = null,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val appContext: Application = app
    private val settings = AppSettings(app)
    private val identity = DeviceIdentity(app)
    private val paired = PairedDevices.get(app)
    private val blocked = BlockedDevices.get(app)

    /** The devices this one is paired with (Settings lists them, with a way to forget each). */
    val pairedDevices: StateFlow<List<PairedDevice>> = paired.devices

    /** Devices that may not send anything here; they are listed in Settings, where each can be unblocked. */
    val blockedDevices: StateFlow<List<BlockedDevice>> = blocked.devices

    private val _settings = MutableStateFlow(readSettings())
    val settingsState: StateFlow<SettingsState> = _settings.asStateFlow()

    private val sharing = MutableStateFlow(settings.sharingEnabled)

    private val pending = MutableStateFlow<List<OutgoingFile>>(emptyList())
    private val pendingFolderScan = MutableStateFlow<FolderScan?>(null)
    private val folderActivity = FolderActivity()

    /** Folders that are still being fed to the engine, and a clock that ticks so a quiet folder can turn to "stopped". */
    private val folderTicker: Flow<Pair<Set<Long>, Long>> = combine(
        FolderSender.running,
        flow { while (true) { emit(System.currentTimeMillis()); delay(2_000) } },
    ) { running, now -> running to now }
    /** Set when the user tapped a device card before picking files: send straight to it. */
    private var targetPeer: PeerDevice? = null

    private val _messages = Channel<String>(Channel.BUFFERED)
    /** One-shot messages for the snackbar. */
    val messages: Flow<String> = _messages.receiveAsFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val nodeState: Flow<NodeSnapshot> = ShareRuntime.node.flatMapLatest { node ->
        if (node == null) {
            flowOf(NodeSnapshot())
        } else {
            combine(node.peers, node.transfers, node.discoveryStatus, node.localAddresses, node.listeningPort) {
                    peers, transfers, status, addresses, port ->
                NodeSnapshot(true, node.identity.displayName, status, addresses, port, peers, transfers)
            }.combine(node.pairingCode) { snapshot, code -> snapshot.copy(pairingCode = code) }
        }
    }

    val state: StateFlow<MainUiState> = combine(
        nodeState.combine(paired.devices) { node, devices -> node to devices.mapTo(HashSet()) { it.id } }
            .combine(folderTicker) { nodeAndIds, folders -> Triple(nodeAndIds.first, nodeAndIds.second, folders.first) },
        pending.combine(pendingFolderScan) { files, folder -> files to folder },
        ShareRuntime.receivedUris,
        ShareRuntime.receivedLocations,
        sharing,
    ) { nodeAndPaired, filesAndFolder, received, locations, sharingOn ->
        val node = nodeAndPaired.first
        val files = filesAndFolder.first
        val ordered = TransferPresenter.order(node.transfers.values)
        // A folder is asked about once: its first waiting file stands for all of them.
        val seenFolders = HashSet<Long>()
        val waiting = ordered.filter { it.state == TransferState.OFFERED }
            .filter { it.group == null || seenFolders.add(it.group!!.id) }
            .map {
                val g = it.group
                if (g != null) {
                    IncomingOffer(it.id, g.name, it.peerName ?: "another device", Formatting.bytes(g.bytes), it.trusted, g.bytes, it.peerId, g.files)
                } else {
                    val shown = if (TextNotes.isNote(it.name)) "a text message" else it.name
                    IncomingOffer(it.id, shown, it.peerName ?: "another device", Formatting.bytes(it.totalBytes), it.trusted, it.totalBytes, it.peerId)
                }
            }
        val members = node.transfers.values.filter { it.group != null }.groupBy { it.group!!.id }
        folderActivity.retainOnly(members.keys)
        val offer = waiting.firstOrNull()
        MainUiState(
            ready = node.ready,
            deviceName = node.deviceName.ifEmpty { identity.displayName },
            status = node.status,
            addresses = node.addresses,
            port = node.port,
            peers = node.peers,
            transfers = TransferPresenter.items(
                node.transfers.values,
                openable = { received.containsKey(it) },
                savedTo = { locations[it] },
                sendingFolders = FolderSender.running.value,
                idleMs = { gid -> folderActivity.idleMs(gid, FolderActivity.signature(members[gid].orEmpty())) },
            ),
            offer = offer,
            offers = waiting,
            pendingFiles = files,
            pendingFolder = filesAndFolder.second?.let { PendingFolder(it.name, it.entries.size, it.totalBytes, it.skipped) },
            qrPayload = qrPayloadFor(node),
            pairedIds = nodeAndPaired.second,
            sharingEnabled = sharingOn,
            activeTransfers = ordered.count { it.state == TransferState.ACTIVE || it.state == TransferState.RETRYING },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MainUiState(deviceName = identity.displayName))

    /**
     * The waiting offers (by id) that will not fit in the free space, re-checked every couple of seconds so
     * the card is back to normal once some space is freed. Empty while nothing is waiting.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val spaceShortages: StateFlow<Map<Long, SpaceCheck.Shortage>> = state
        .map { s -> s.offers.map { SpaceCheck.Offer(it.id, it.sizeBytes, maxOf(it.files, 1)) } }
        .distinctUntilChanged()
        .flatMapLatest { offers ->
            if (offers.isEmpty()) flowOf(emptyMap<Long, SpaceCheck.Shortage>()) else SpaceCheck.watch(appContext, offers)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    // ---------------------------------------------------------------- sending

    /** Call right before launching the file picker from a device card. */
    fun chooseTarget(peer: PeerDevice?) { targetPeer = peer }

    fun onFilesPicked(uris: List<Uri>) {
        val target = targetPeer
        targetPeer = null
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val files = uris.map { OutgoingFiles.describe(appContext, it) }
            if (target != null) sendTo(target, files) else pending.value = (pending.value + files).distinctBy { it.uri.toString() }
        }
    }

    /**
     * Files shared into the app from another app's share sheet. [shortcutId] is set when the person picked
     * one of the recent devices right in the share sheet (Direct Share): the files then go straight to it.
     */
    fun onSharedUris(uris: List<Uri>, shortcutId: String? = null) {
        targetPeer = null
        val key = DirectShare.keyOf(shortcutId)
        if (key == null) {
            onFilesPicked(uris)
            return
        }
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) { sendToRecent(key, uris.map { OutgoingFiles.describe(appContext, it) }) }
    }

    /**
     * Direct Share: waits a few seconds for the device to show up (the app may just have started), then sends.
     * If it is not nearby, the files wait on the Send screen so nothing is lost.
     */
    private suspend fun sendToRecent(key: String, files: List<OutgoingFile>) {
        val peer = withTimeoutOrNull(DIRECT_SHARE_WAIT_MS) {
            state.map { s -> s.peers.firstOrNull { it.identityId == key && it.reachable } }.first { it != null }
        }
        if (peer != null) {
            sendTo(peer, files)
            return
        }
        pending.value = (pending.value + files).distinctBy { it.uri.toString() }
        _messages.send("That device isn't nearby right now. Pick it on the Send screen once it shows up.")
    }

    /** The person picked a folder with the system folder picker. Sent at once to [targetPeer], or kept for the next tap on a device. */
    fun onFolderPicked(tree: Uri?) {
        val target = targetPeer
        targetPeer = null
        if (tree == null) return
        viewModelScope.launch(Dispatchers.IO) {
            val scan = try {
                FolderScanner.scanTree(appContext, tree)
            } catch (e: TooManyFilesException) {
                _messages.send("That folder has more than ${e.limit} files. Send it in parts.")
                return@launch
            } catch (e: Exception) {
                _messages.send("Couldn't read that folder")
                return@launch
            }
            if (scan.entries.isEmpty()) {
                _messages.send("That folder has no files to send")
                return@launch
            }
            if (target != null) {
                sendFolderTo(target, scan)
            } else {
                pendingFolderScan.value = scan
                _messages.send("Folder \u201C${scan.name}\u201D: ${scan.entries.size} files, ${Formatting.bytes(scan.totalBytes)}. Pick a device to send it to.")
            }
        }
    }

    fun clearPendingFolder() { pendingFolderScan.value = null }

    /** Hands a folder to the engine one file at a time (see [FolderSender]). */
    private suspend fun sendFolderTo(peer: PeerDevice, scan: FolderScan) {
        val node = ShareRuntime.node.value
        if (node == null) {
            _messages.send(if (settings.sharingEnabled) "SHARE64 is still starting — try again in a moment" else "Sharing is off. Turn it on first.")
            return
        }
        if (!peer.supportsFolders) {
            // An older SHARE64 would drop the folder structure and mix the files together, so nothing is sent.
            _messages.send("${peer.displayName} has an older SHARE64. Update it there to receive folders.")
            return
        }
        FolderSender.start(node, peer, scan)
        if (peer.identityId.isNotEmpty()) DirectShare.remember(appContext, peer.identityId, peer.displayName)
        val skipped = if (scan.skipped > 0) " (${scan.skipped} items skipped)" else ""
        _messages.send("Sending folder \u201C${scan.name}\u201D (${scan.entries.size} files) to ${peer.displayName}$skipped")
    }

    fun sendPendingTo(peer: PeerDevice) {
        val files = pending.value
        val folder = pendingFolderScan.value
        pending.value = emptyList()
        pendingFolderScan.value = null
        viewModelScope.launch(Dispatchers.IO) {
            if (files.isNotEmpty()) sendTo(peer, files)
            if (folder != null) sendFolderTo(peer, folder)
        }
    }

    fun clearPending() { pending.value = emptyList() }

    /** Takes one file out of the selection on the Send screen. */
    fun removePending(file: OutgoingFile) {
        pending.value = pending.value.filterNot { it.uri == file.uri }
    }

    private suspend fun sendTo(peer: PeerDevice, files: List<OutgoingFile>) {
        val node = ShareRuntime.node.value
        if (node == null) {
            _messages.send(
                if (settings.sharingEnabled) "SHARE64 is still starting — try again in a moment"
                else "Sharing is off. Turn it on first.",
            )
            return
        }
        var started = 0
        for (f in files) if (OutgoingFiles.send(appContext, node, peer, f) != 0L) started++
        if (started > 0 && peer.identityId.isNotEmpty()) DirectShare.remember(appContext, peer.identityId, peer.displayName)
        _messages.send(
            when {
                started == 0 -> "Couldn't open the selected file${if (files.size == 1) "" else "s"}"
                started < files.size -> "Sending $started of ${files.size} files to ${peer.displayName}"
                started == 1 -> "Sending ${files[0].name} to ${peer.displayName}"
                else -> "Sending $started files to ${peer.displayName}"
            },
        )
    }

    // ---------------------------------------------------------------- transfer actions

    /** Accepting a folder accepts all its files. */
    fun accept(id: Long) {
        val n = ShareRuntime.node.value ?: return
        if (n.transfers.value[id]?.group != null) n.acceptFolder(id) else n.accept(id)
    }

    fun decline(id: Long) {
        val n = ShareRuntime.node.value ?: return
        if (n.transfers.value[id]?.group != null) n.declineFolder(id) else n.decline(id)
    }

    /** Declines this offer and never shows an offer from the same device again (undo in Settings). */
    fun blockSender(offer: IncomingOffer) {
        val n = ShareRuntime.node.value
        val isFolder = n?.transfers?.value?.get(offer.id)?.group != null
        val device = if (isFolder) n?.blockFolderSender(offer.id) else n?.blockSenderOf(offer.id)
        postMessage(if (device != null) "Blocked ${device.name}" else "Declined")
    }

    fun unblock(id: String) { blocked.remove(id) }

    /** [id] is a transfer id, or the id of a folder row (all the files of the folder are meant then). */
    fun cancel(id: Long) {
        val n = ShareRuntime.node.value ?: return
        val members = n.transfers.value.values.filter { it.group?.id == id }
        if (members.isEmpty()) { n.cancel(id); return }
        for (dir in members.map { it.direction }.toSet()) {
            if (dir == Direction.SEND) FolderSender.cancel(id) // stop handing out the rest first
            n.cancelFolder(id, dir)
        }
    }

    fun dismiss(id: Long) {
        val n = ShareRuntime.node.value ?: return
        val members = n.transfers.value.values.filter { it.group?.id == id }
        if (members.isEmpty()) { n.dismiss(id); return }
        for (dir in members.map { it.direction }.toSet()) n.dismissFolder(id, dir)
    }

    fun receivedUri(id: Long): Uri? = ShareRuntime.receivedUris.value[id]

    fun connectManually(input: String) {
        viewModelScope.launch {
            val node = ShareRuntime.node.value
            if (node == null) {
                _messages.send(
                    if (settings.sharingEnabled) "SHARE64 is still starting — try again in a moment"
                    else "Sharing is off. Turn it on first.",
                )
                return@launch
            }
            node.connectManually(input).fold(
                onSuccess = { _messages.send("Added ${it.displayName}") },
                onFailure = { _messages.send(it.message ?: "Could not connect") },
            )
        }
    }

    fun postMessage(text: String) { _messages.trySend(text) }

    // ---------------------------------------------------------------- QR pairing

    private val _qr = MutableStateFlow<QrUiState>(QrUiState.Idle)
    val qr: StateFlow<QrUiState> = _qr.asStateFlow()

    private fun qrPayloadFor(node: NodeSnapshot): String? {
        if (!node.ready || node.port <= 0 || node.addresses.isEmpty()) return null
        val me = identity.local()
        return QrPayload.encode(
            ConnectInfo(me.id, node.deviceName.ifEmpty { me.displayName }, me.type, node.port, node.addresses, node.pairingCode),
        )
    }

    /** A code came out of the camera. Only the first one counts until the result is dealt with. */
    fun onQrScanned(text: String) {
        if (openWebLink(text)) return // a "share with anyone" link: download through the app instead of pairing
        if (_qr.value != QrUiState.Idle) return
        _qr.value = QrUiState.Connecting
        viewModelScope.launch {
            val node = ShareRuntime.node.value
            _qr.value = if (node == null) {
                if (settings.sharingEnabled) QrUiState.Failed("Still starting", "SHARE64 is getting ready. Try again in a moment.")
                else QrUiState.Failed("Sharing is off", "Turn sharing on, then scan again.")
            } else {
                when (val r = node.connectFromQr(text)) {
                    is QrConnectResult.Connected -> QrUiState.Connected(r.peer)
                    is QrConnectResult.WrongDevice -> QrUiState.Failed(
                        "That's not ${r.info.name}",
                        "A different device answered at that address, so nothing was shared. Ask for a new code and scan again.",
                    )
                    is QrConnectResult.Unreachable -> QrUiState.Failed(
                        "Couldn't reach ${r.info.name}",
                        "Both devices must be on the same Wi-Fi, or one on the other's hotspot. Then try again.",
                    )
                    is QrConnectResult.Incompatible -> QrUiState.Failed(
                        "Different SHARE64 version",
                        "${r.info.name} runs a version that can't talk to this one. Update both apps.",
                    )
                    is QrConnectResult.OwnCode -> QrUiState.Failed("That's this phone's code", "Scan the code shown on the other device.")
                    is QrConnectResult.Invalid -> when (r.reason) {
                        QrParse.Reason.NOT_SHARE64 -> QrUiState.Failed("Not a SHARE64 code", "Scan the code shown in SHARE64 on the other device.")
                        QrParse.Reason.NEWER_VERSION -> QrUiState.Failed("Newer SHARE64 code", "Update SHARE64 on this phone, then scan again.")
                        QrParse.Reason.OLDER_VERSION -> QrUiState.Failed("Old SHARE64 code", "Update SHARE64 on the other device, then scan its new code.")
                        else -> QrUiState.Failed("Damaged code", "Ask the other device to show its code again.")
                    }
                }
            }
        }
    }

    /** Back to scanning (after a failure, or when leaving the screen). */
    fun resetQr() {
        _qr.value = QrUiState.Idle
    }

    // ---------------------------------------------------------------- share with anyone: hosting

    @OptIn(ExperimentalCoroutinesApi::class)
    private val addressesFlow: Flow<List<String>> = ShareRuntime.node.flatMapLatest { it?.localAddresses ?: flowOf(emptyList()) }

    @OptIn(ExperimentalCoroutinesApi::class)
    val webShare: StateFlow<WebShareUi?> = WebShareHost.session.flatMapLatest { s ->
        if (s == null) {
            flowOf(null)
        } else {
            combine(s.server.clients, s.server.autoAllow, addressesFlow, s.server.downloads) { clients, auto, addresses, downloads ->
                WebShareUi(
                    addresses.map { s.server.url(it) }, s.sender, s.files, s.totalBytes, clients, auto,
                    pin = s.pin, expiresAtMs = s.expiresAtMs, downloadLimit = s.downloadLimit, downloads = downloads,
                )
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun startWebShare(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) { startWebShareFiles(uris.map { OutgoingFiles.describe(appContext, it) }) }
    }

    /** Starts a "share with anyone" session with the files selected on the Send screen (the selection stays). */
    fun startWebShareFromSelected() {
        val files = pending.value
        if (files.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) { startWebShareFiles(files) }
    }

    private suspend fun startWebShareFiles(files: List<OutgoingFile>) {
        if (ShareRuntime.node.value == null) {
            _messages.send(
                if (settings.sharingEnabled) "SHARE64 is still starting — try again in a moment"
                else "Sharing is off. Turn it on first.",
            )
            return
        }
        if (WebShareHost.start(appContext, files, identity.displayName, settings.webAutoAllow, WebShareOptions.from(settings)) == null) {
            _messages.send("Couldn't start web sharing")
        }
    }

    fun stopWebShare() = WebShareHost.stop()

    fun setWebAutoAllow(on: Boolean) {
        settings.webAutoAllow = on
        WebShareHost.session.value?.server?.setAutoAllow(on)
    }

    fun approveWebClient(id: String) { WebShareHost.session.value?.server?.approve(id) }
    fun denyWebClient(id: String) { WebShareHost.session.value?.server?.deny(id) }
    fun removeWebClient(id: String) { WebShareHost.session.value?.server?.remove(id) }

    // ---------------------------------------------------------------- share with anyone: receiving in the app

    private val _web = MutableStateFlow<WebDownloadUi>(WebDownloadUi.Idle)
    val webDownload: StateFlow<WebDownloadUi> = _web.asStateFlow()
    private var webJob: Job? = null
    private var webDownloader: WebDownloader? = null
    private var webLink: WebShareLink? = null
    private var closedLink: WebShareLink? = null
    private var closedAtMs = 0L

    @OptIn(ExperimentalCoroutinesApi::class)
    private val pairingEvents: Flow<PairedDevice> = ShareRuntime.node.flatMapLatest { it?.newlyPaired ?: emptyFlow() }

    init {
        // Someone scanned our QR code and proved it: say so.
        viewModelScope.launch { pairingEvents.collect { postMessage("Paired with ${it.name}") } }
        // Texts received while the app was closed are still there; notes made for sending are cleaned up.
        viewModelScope.launch(Dispatchers.IO) {
            ShareRuntime.initNotes(appContext)
            OutgoingFiles.purgeOldNotes(appContext)
        }
    }

    private fun setWeb(state: WebDownloadUi) {
        _web.value = state
        ShareRuntime.setWebBusy(state is WebDownloadUi.Connecting || state is WebDownloadUi.Waiting || state is WebDownloadUi.Downloading)
    }

    /**
     * A scanned QR code or opened link that points at a "share with anyone" session. Returns true when it
     * was one (the app then connects and shows the file list); false for anything else.
     */
    fun openWebLink(text: String): Boolean {
        val link = WebShareLink.parse(text) ?: return false
        if (_web.value != WebDownloadUi.Idle) return true
        // the camera may still be pointing at the code we just closed
        if (link == closedLink && System.currentTimeMillis() - closedAtMs < 6_000) return true
        startWebSession(link)
        return true
    }

    private fun startWebSession(link: WebShareLink, pin: String? = null) {
        webLink = link
        setWeb(WebDownloadUi.Connecting(link.host))
        val downloader = WebDownloads.create(appContext, link, identity.displayName, settings.downloadTreeUri, settings.sortByType)
        webDownloader = downloader
        webJob = viewModelScope.launch {
            try {
                val manifest = downloader.connect(pin) { sender -> setWeb(WebDownloadUi.Waiting(sender)) }
                setWeb(WebDownloadUi.Ready(manifest.sender, manifest.files))
            } catch (e: CancellationException) {
                throw e
            } catch (e: WebDownloadException) {
                when (e.kind) {
                    WebDownloadException.Kind.PIN_REQUIRED -> setWeb(WebDownloadUi.NeedsPin(link.host))
                    WebDownloadException.Kind.BAD_PIN -> setWeb(WebDownloadUi.NeedsPin(link.host, wrong = true))
                    else -> setWeb(webFailure(e))
                }
            } catch (e: Exception) {
                setWeb(WebDownloadUi.Failed("Something went wrong", e.message.orEmpty()))
            }
        }
    }

    /** The person looked at the file list and chose to download everything. */
    fun startWebDownload() {
        val ready = _web.value as? WebDownloadUi.Ready ?: return
        val downloader = webDownloader ?: return
        val total = ready.files.sumOf { maxOf(it.size, 0L) }
        setWeb(WebDownloadUi.Downloading(ready.sender, ready.files, 0, 0, total))
        webJob = viewModelScope.launch {
            var lastUi = 0L
            try {
                val saved = downloader.downloadAll(ready.files) { index, _, done ->
                    val now = System.currentTimeMillis()
                    if (now - lastUi >= 120) { // ~8 updates a second is plenty for a progress bar
                        lastUi = now
                        setWeb(WebDownloadUi.Downloading(ready.sender, ready.files, index, done, total))
                    }
                }
                setWeb(WebDownloadUi.Done(ready.sender, saved))
            } catch (e: CancellationException) {
                throw e
            } catch (e: WebDownloadException) {
                setWeb(webFailure(e))
            } catch (e: Exception) {
                setWeb(WebDownloadUi.Failed("Download failed", e.message.orEmpty()))
            }
        }
    }

    /** The person typed the PIN of a protected share: connect again with it. */
    fun submitWebPin(pin: String) {
        val link = webLink ?: return closeWeb()
        val clean = pin.trim()
        if (clean.isEmpty()) return
        webDownloader?.cancel()
        webJob?.cancel()
        startWebSession(link, clean)
    }

    /** Cancel, or close the result: back to normal. A partly downloaded file is kept and resumes next time. */
    fun closeWeb() {
        webDownloader?.cancel()
        webJob?.cancel()
        webJob = null
        webDownloader = null
        closedLink = webLink
        closedAtMs = System.currentTimeMillis()
        setWeb(WebDownloadUi.Idle)
    }

    fun retryWeb() {
        val link = webLink ?: return closeWeb()
        webDownloader?.cancel()
        webJob?.cancel()
        startWebSession(link)
    }

    private fun webFailure(e: WebDownloadException): WebDownloadUi.Failed = when (e.kind) {
        WebDownloadException.Kind.UNREACHABLE -> WebDownloadUi.Failed("Couldn't reach the sender", "Be on the same Wi-Fi, or on the sender's hotspot, then try again.")
        WebDownloadException.Kind.DENIED -> WebDownloadUi.Failed("The sender declined", "They didn't allow this device.")
        WebDownloadException.Kind.FULL -> WebDownloadUi.Failed("This share is full", "Ask the sender to remove a device, then try again.")
        WebDownloadException.Kind.TIMED_OUT -> WebDownloadUi.Failed("No answer", "The sender didn't tap Allow in time. Ask them and try again.")
        WebDownloadException.Kind.REVOKED -> WebDownloadUi.Failed("Access was removed", "The sender stopped allowing this device or ended the share.")
        WebDownloadException.Kind.DISK -> WebDownloadUi.Failed("Not enough space", "Free up some storage and try again; the part already downloaded is kept.")
        WebDownloadException.Kind.FAILED -> WebDownloadUi.Failed("Download failed", e.message.orEmpty().ifBlank { "Check the connection and try again." })
        WebDownloadException.Kind.PIN_REQUIRED, WebDownloadException.Kind.BAD_PIN ->
            WebDownloadUi.Failed("PIN needed", "This share is protected. Open the link again and type the PIN shown on the sender's screen.")
        WebDownloadException.Kind.ENDED -> WebDownloadUi.Failed("This share has ended", "Its time limit or download limit was reached. Ask the sender to share again.")
        WebDownloadException.Kind.LIMIT -> WebDownloadUi.Failed("Download limit reached", "The sender allowed only a few downloads and they are used up. Files that were already saved are kept.")
        WebDownloadException.Kind.TOO_MANY_TRIES -> WebDownloadUi.Failed("Too many wrong PINs", "Wait a minute and try again.")
    }

    override fun onCleared() {
        ShareRuntime.setWebBusy(false)
        super.onCleared()
    }

    // ---------------------------------------------------------------- master switch

    /**
     * Starts or stops the whole sharing stack. Off: the native engine closes its sockets, the
     * background service stops, wake locks are released and the notification disappears; unfinished
     * receives keep their partial data and resume when the file is sent again. On: everything
     * starts again from scratch.
     */
    /** The Quick Settings tile may have switched sharing while the app was in the background. */
    fun syncSharingSetting() {
        val on = settings.sharingEnabled
        if (sharing.value != on) sharing.value = on
    }

    fun setSharingEnabled(enabled: Boolean) {
        if (settings.sharingEnabled == enabled && sharing.value == enabled) return
        settings.sharingEnabled = enabled
        sharing.value = enabled
        if (enabled) {
            ShareService.start(appContext)
            postMessage("Sharing is on")
        } else {
            pending.value = emptyList()
            targetPeer = null
            WebShareHost.stop()
            ShareService.stop(appContext)
            postMessage("Sharing is off")
        }
    }

    // ---------------------------------------------------------------- settings

    fun setDeviceName(name: String) {
        if (name.isBlank()) return
        identity.displayName = name
        _settings.value = readSettings()
        ShareService.restart(appContext) // the advertised name is fixed per engine instance
    }

    fun setPort(port: Int) {
        if (port !in PortRules.MIN..PortRules.MAX || port == settings.port) return
        settings.port = port
        _settings.value = readSettings()
        ShareService.restart(appContext) // re-binds the listener
        postMessage("Port set to $port")
    }

    /** Pass null to go back to Downloads/SHARE64. */
    fun setDownloadFolder(tree: Uri?) {
        val old = settings.downloadTreeUri
        if (tree != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                appContext.contentResolver.takePersistableUriPermission(tree, flags)
            } catch (_: SecurityException) {
                postMessage("Couldn't get permission for that folder")
                return
            }
            if (!DownloadLocations.isUsable(appContext, tree)) {
                postMessage("That folder can't be written to. Pick a different one.")
                return
            }
            settings.downloadTreeUri = tree.toString()
        } else {
            settings.downloadTreeUri = null
        }
        if (old != null && old != tree?.toString()) {
            runCatching {
                appContext.contentResolver.releasePersistableUriPermission(
                    Uri.parse(old),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
        _settings.value = readSettings()
        postMessage("Files will be saved to ${_settings.value.downloadLabel}")
    }

    fun setReceiveInBackground(enabled: Boolean) {
        settings.receiveInBackground = enabled
        _settings.value = readSettings()
    }

    fun setSortByType(enabled: Boolean) {
        settings.sortByType = enabled
        _settings.value = readSettings()
    }

    fun setWebRequirePin(enabled: Boolean) {
        settings.webRequirePin = enabled
        _settings.value = readSettings()
    }

    fun setWebTimeLimit(minutes: Int) {
        settings.webTimeLimitMinutes = minutes
        _settings.value = readSettings()
    }

    fun setWebDownloadLimit(count: Int) {
        settings.webDownloadLimit = count
        _settings.value = readSettings()
    }

    fun setAutoAccept(enabled: Boolean) {
        settings.autoAccept = enabled
        _settings.value = readSettings()
        ShareService.restart(appContext)
    }

    fun setThemeMode(mode: ThemeMode) {
        settings.themeMode = mode
        _settings.value = readSettings()
    }

    fun setDynamicColor(enabled: Boolean) {
        settings.dynamicColor = enabled
        _settings.value = readSettings()
    }

    fun setAmoled(enabled: Boolean) {
        settings.amoled = enabled
        _settings.value = readSettings()
    }

    fun setAutoUpdateCheck(enabled: Boolean) {
        settings.autoUpdateCheck = enabled
        _settings.value = readSettings()
    }

    fun setAutoAcceptTrusted(enabled: Boolean) {
        settings.autoAcceptTrusted = enabled
        _settings.value = readSettings()
        ShareService.restart(appContext)
    }

    /** Texts and links received from other devices, newest first (the Receive screen shows them). */
    val notes: StateFlow<List<ReceivedNote>> = ShareRuntime.notes

    fun dismissNote(id: Long) = ShareRuntime.dismissNote(id)

    /** A typed or shared text or link joins the selection on the Send screen, like a file. */
    fun addNote(text: String, directKey: String? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            val note = OutgoingFiles.fromText(appContext, text)
            if (note == null) {
                _messages.send(if (text.isBlank()) "Nothing to send" else "That text is too long (the limit is 64 KB)")
            } else if (directKey != null) {
                sendToRecent(directKey, listOf(note))
            } else {
                pending.value = pending.value + note
            }
        }
    }

    /** Text shared into SHARE64 from another app's share sheet (a link from the browser, say). */
    fun onSharedText(text: String, shortcutId: String? = null) {
        targetPeer = null
        addNote(text, DirectShare.keyOf(shortcutId))
    }

    /**
     * What a person can send along when something does not work: versions, settings, what the app sees on
     * the network and how transfers ended, plus the tail of the app's own log. No file or device names.
     */
    suspend fun buildDebugReport(): String = withContext(Dispatchers.IO) {
        val s = state.value
        val build = AppInfo.read(appContext)
        val set = readSettings()
        val snapshots = ShareRuntime.node.value?.transfers?.value?.values.orEmpty()
        DebugReport.format(
            DebugReport.Input(
                generatedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()),
                appVersion = "${build.versionName} (${build.versionCode})",
                device = "${Build.MANUFACTURER} ${Build.MODEL}",
                android = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                abis = Build.SUPPORTED_ABIS.joinToString(", "),
                settings = listOf(
                    "port" to set.port.toString(),
                    "receive in background" to set.receiveInBackground.toString(),
                    "accept from anyone" to set.autoAccept.toString(),
                    "accept from paired devices" to set.autoAcceptTrusted.toString(),
                    "custom download folder" to set.customDownloadFolder.toString(),
                ),
                state = listOf(
                    "sharing" to s.sharingEnabled.toString(),
                    "listening port" to (if (s.port > 0) s.port.toString() else "none"),
                    "addresses" to s.addresses.joinToString(", ").ifEmpty { "none" },
                    "discovery" to (s.status::class.simpleName ?: "unknown"),
                ),
                peers = s.peers.map {
                    DebugReport.Peer(it.type.name.lowercase(), it.protocolVersion, it.reachable, it.identityId in s.pairedIds, it.manual)
                },
                transfers = snapshots.map {
                    DebugReport.Transfer(it.direction.name.lowercase(), it.state.name, it.error.name, it.attempt, it.doneBytes, it.totalBytes)
                },
                pairedCount = s.pairedIds.size,
                logLines = readLogTail(),
            ),
        )
    }

    /** The last lines of this app's own log (Android only lets an app read its own). Empty if unavailable. */
    private fun readLogTail(): List<String> = try {
        val process = ProcessBuilder("logcat", "-d", "-t", "400", "-v", "time").redirectErrorStream(true).start()
        // a stuck logcat must never hang the screen
        Thread { Thread.sleep(3_000); process.destroy() }.apply { isDaemon = true }.start()
        process.inputStream.bufferedReader().useLines { it.toList() }.takeLast(400)
    } catch (_: Exception) {
        emptyList()
    }

    /** Stops trusting a paired device. It can pair again by scanning a code. */
    fun forgetPaired(id: String) {
        paired.remove(id)
    }

    /**
     * Call with true while this device's own QR code is on screen, false when it goes away. Only while
     * the code is shown can a scanning device pair with this one.
     */
    fun setPairingActive(active: Boolean) {
        val node = ShareRuntime.node.value ?: return
        if (active) node.beginPairing() else node.endPairing()
    }

    private fun readSettings(): SettingsState {
        val tree = settings.downloadTreeUri
        return SettingsState(
            deviceName = identity.displayName,
            receiveInBackground = settings.receiveInBackground,
            autoAccept = settings.autoAccept,
            autoAcceptTrusted = settings.autoAcceptTrusted,
            port = settings.port,
            downloadLabel = DownloadLocations.label(tree),
            customDownloadFolder = tree != null,
            themeMode = settings.themeMode,
            dynamicColor = settings.dynamicColor,
            amoled = settings.amoled,
            autoUpdateCheck = settings.autoUpdateCheck,
            sortByType = settings.sortByType,
            webRequirePin = settings.webRequirePin,
            webTimeLimitMinutes = settings.webTimeLimitMinutes,
            webDownloadLimit = settings.webDownloadLimit,
        )
    }
}
