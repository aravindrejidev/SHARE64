package com.share64.app.tv

import android.app.Application
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.share64.app.core.AppSettings
import com.share64.app.core.DebugReports
import com.share64.app.core.FileExporter
import com.share64.app.core.FolderActivity
import com.share64.app.core.FolderScanner
import com.share64.app.core.FolderSender
import com.share64.app.core.TooManyFilesException
import com.share64.app.core.Formatting
import com.share64.app.core.OutgoingFile
import com.share64.app.core.OutgoingFiles
import com.share64.core.Direction
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import com.share64.app.core.ShareRuntime
import com.share64.app.core.ShareService
import com.share64.app.core.SpaceCheck
import com.share64.app.core.TransferItem
import com.share64.app.core.ReceivedNote
import com.share64.app.core.TextNotes
import com.share64.app.core.TransferPresenter
import com.share64.app.core.WebFileInfo
import com.share64.app.core.WebShareHost
import com.share64.app.core.WebShareOptions
import com.share64.core.TransferSnapshot
import com.share64.core.TransferState
import com.share64.network.BlockedDevices
import com.share64.network.ConnectInfo
import com.share64.network.DeviceIdentity
import com.share64.network.DiscoveryStatus
import com.share64.network.PeerDevice
import com.share64.network.PairedDevice
import com.share64.network.PairedDevices
import com.share64.network.QrPayload
import com.share64.network.web.WebClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** [trusted]: the sender is one of our paired devices. */
data class TvOffer(
    val id: Long,
    val fileName: String,
    val sender: String,
    val size: String,
    val trusted: Boolean = false,
    /** The size in bytes, to check it against the free space while the offer is on screen. */
    val sizeBytes: Long = 0L,
    /** The id of the sender's identity key, for "Block this device"; null when unknown. */
    val senderId: String? = null,
    /** Not 0: the offer is a whole folder ([fileName] is its name) with this many files. */
    val files: Int = 0,
)

data class TvUiState(
    val ready: Boolean = false,
    val deviceName: String = "",
    val status: DiscoveryStatus = DiscoveryStatus.Stopped,
    val addresses: List<String> = emptyList(),
    val port: Int = 0,
    val peers: List<PeerDevice> = emptyList(),
    val incoming: List<TransferItem> = emptyList(),
    val outgoing: List<TransferItem> = emptyList(),
    val offer: TvOffer? = null,
    /** Text of this TV's QR code (a phone scans it); null while the TV cannot be reached. */
    val qrPayload: String? = null,
)

/** What the "Share with anyone" dialog shows while a web share session runs. */
data class TvWebShareUi(
    /** One link per network this TV is on (usually one). */
    val urls: List<String>,
    val sender: String,
    val files: List<WebFileInfo>,
    val totalBytes: Long,
    val clients: List<WebClient>,
    val autoAllow: Boolean,
    /** The PIN people must type, or null when the session has none. */
    val pin: String? = null,
    /** When the time limit ends the session (epoch ms); 0 = no limit. */
    val expiresAtMs: Long = 0L,
    /** Files that may be downloaded in total; 0 = no limit. */
    val downloadLimit: Int = 0,
    /** Files downloaded completely so far. */
    val downloads: Int = 0,
)

data class TvSettings(
    val deviceName: String,
    val receiveInBackground: Boolean,
    val autoAccept: Boolean,
    val autoAcceptTrusted: Boolean,
    val autoUpdateCheck: Boolean,
    val sortByType: Boolean = false,
    val webRequirePin: Boolean = false,
    val webTimeLimitMinutes: Int = 0,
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
    val pairingCode: String? = null,
)

class TvViewModel(app: Application) : AndroidViewModel(app) {
    private val appContext: Application = app
    private val settings = AppSettings(app)
    private val identity = DeviceIdentity(app)
    private val paired = PairedDevices.get(app)
    private val blocked = BlockedDevices.get(app)

    /** How many devices are blocked (Settings can unblock them all). */
    val blockedCount: StateFlow<Int> = blocked.devices
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), blocked.devices.value.size)

    /** How many devices this TV is paired with. */
    val pairedCount: StateFlow<Int> = paired.devices
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), paired.devices.value.size)

    private val _settings = MutableStateFlow(readSettings())
    val settingsState: StateFlow<TvSettings> = _settings.asStateFlow()

    /** Where finished files end up, for the settings screen. */
    val saveLocation: String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "Downloads/SHARE64"
        else "Android/data/${app.packageName}/files/Received"

    private var targetPeer: PeerDevice? = null

    private val _messages = Channel<String>(Channel.BUFFERED)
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

    private val folderActivity = FolderActivity()

    /** Folders still being handed to the engine, and a clock so a quiet folder can turn to "stopped". */
    private val folderTicker: Flow<Pair<Set<Long>, Long>> = combine(
        FolderSender.running,
        flow { while (true) { emit(System.currentTimeMillis()); delay(2_000) } },
    ) { running, now -> running to now }

    val state: StateFlow<TvUiState> = combine(
        nodeState, ShareRuntime.receivedUris, ShareRuntime.receivedLocations, folderTicker,
    ) { node, received, locations, folders ->
        val ordered = TransferPresenter.order(node.transfers.values)
        val members = node.transfers.values.filter { it.group != null }.groupBy { it.group!!.id }
        folderActivity.retainOnly(members.keys)
        val items = TransferPresenter.items(
            node.transfers.values,
            openable = { received.containsKey(it) },
            savedTo = { locations[it] },
            sendingFolders = folders.first,
            idleMs = { gid -> folderActivity.idleMs(gid, FolderActivity.signature(members[gid].orEmpty())) },
        )
        val offer = ordered.firstOrNull { it.state == TransferState.OFFERED }
        TvUiState(
            ready = node.ready,
            deviceName = node.deviceName.ifEmpty { identity.displayName },
            status = node.status,
            addresses = node.addresses,
            port = node.port,
            peers = node.peers,
            incoming = items.filter { !it.isSend },
            outgoing = items.filter { it.isSend },
            offer = offer?.let {
                val g = it.group
                if (g != null) {
                    TvOffer(it.id, g.name, it.peerName ?: "another device", Formatting.bytes(g.bytes), it.trusted, g.bytes, it.peerId, g.files)
                } else {
                    TvOffer(
                        it.id,
                        if (TextNotes.isNote(it.name)) "a text message" else it.name,
                        it.peerName ?: "another device",
                        Formatting.bytes(it.totalBytes),
                        it.trusted,
                        it.totalBytes,
                        it.peerId,
                    )
                }
            },
            qrPayload = qrPayloadFor(node),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TvUiState(deviceName = identity.displayName))

    /** The waiting offer, if it will not fit in the free space (re-checked every couple of seconds). */
    @OptIn(ExperimentalCoroutinesApi::class)
    val spaceShortage: StateFlow<SpaceCheck.Shortage?> = state
        .map { s -> s.offer?.let { SpaceCheck.Offer(it.id, it.sizeBytes, maxOf(it.files, 1)) } }
        .distinctUntilChanged()
        .flatMapLatest { offer ->
            if (offer == null) flowOf(null) else SpaceCheck.watch(appContext, listOf(offer)).map { it[offer.id] }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private fun qrPayloadFor(node: NodeSnapshot): String? {
        if (!node.ready || node.port <= 0 || node.addresses.isEmpty()) return null
        val me = identity.local()
        return QrPayload.encode(
            ConnectInfo(me.id, node.deviceName.ifEmpty { me.displayName }, me.type, node.port, node.addresses, node.pairingCode),
        )
    }

    /** Counts how often the screen came back to the front (e.g. after the system "All files access" screen). */
    private val _startTick = MutableStateFlow(0)
    val startTick: StateFlow<Int> = _startTick.asStateFlow()
    fun onActivityStarted() { _startTick.value += 1 }

    // ---------------------------------------------------------------- sending

    /** Remember which device was selected; the file picker result is then sent straight to it. */
    fun chooseTarget(peer: PeerDevice) { targetPeer = peer }

    /** Files ticked in the in-app picker: sent to the device chosen with [chooseTarget]. */
    fun onFilesChosen(files: List<File>) {
        val target = targetPeer
        targetPeer = null
        if (files.isEmpty() || target == null) return
        viewModelScope.launch(Dispatchers.IO) { sendTo(target, files.map { outgoing(it) }) }
    }

    private fun outgoing(f: File) = OutgoingFile(Uri.fromFile(f), f.name, f.length())

    /** A whole folder chosen in the in-app picker: sent with its structure to the device chosen with [chooseTarget]. */
    fun onFolderChosen(folder: File) {
        val target = targetPeer
        targetPeer = null
        if (target == null) return
        viewModelScope.launch(Dispatchers.IO) {
            val scan = try {
                FolderScanner.scan(folder)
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
            val node = ShareRuntime.node.value
            when {
                node == null -> _messages.send("SHARE64 is still starting — try again in a moment")
                !target.supportsFolders ->
                    _messages.send("${target.displayName} has an older SHARE64. Update it there to receive folders.")
                else -> {
                    FolderSender.start(node, target, scan)
                    val skipped = if (scan.skipped > 0) " (${scan.skipped} items skipped)" else ""
                    _messages.send("Sending folder \u201C${scan.name}\u201D (${scan.entries.size} files) to ${target.displayName}$skipped")
                }
            }
        }
    }

    fun onFilesPicked(uris: List<Uri>) {
        val target = targetPeer
        targetPeer = null
        if (uris.isEmpty() || target == null) return
        viewModelScope.launch(Dispatchers.IO) {
            val files = uris.map { OutgoingFiles.describe(appContext, it) }
            sendTo(target, files)
        }
    }

    private suspend fun sendTo(peer: PeerDevice, files: List<OutgoingFile>) {
        val node = ShareRuntime.node.value
        if (node == null) {
            _messages.send("SHARE64 is still starting — try again in a moment")
            return
        }
        var started = 0
        for (f in files) if (OutgoingFiles.send(appContext, node, peer, f) != 0L) started++
        _messages.send(
            when {
                started == 0 -> "Couldn't open the selected file${if (files.size == 1) "" else "s"}"
                started == 1 -> "Sending ${files[0].name} to ${peer.displayName}"
                else -> "Sending $started files to ${peer.displayName}"
            },
        )
    }

    // ---------------------------------------------------------------- share with anyone

    @OptIn(ExperimentalCoroutinesApi::class)
    private val addressesFlow: Flow<List<String>> = ShareRuntime.node.flatMapLatest { it?.localAddresses ?: flowOf(emptyList()) }

    @OptIn(ExperimentalCoroutinesApi::class)
    val webShare: StateFlow<TvWebShareUi?> = WebShareHost.session.flatMapLatest { s ->
        if (s == null) {
            flowOf(null)
        } else {
            combine(s.server.clients, s.server.autoAllow, addressesFlow, s.server.downloads) { clients, auto, addresses, downloads ->
                TvWebShareUi(
                    addresses.map { s.server.url(it) }, s.sender, s.files, s.totalBytes, clients, auto,
                    pin = s.pin, expiresAtMs = s.expiresAtMs, downloadLimit = s.downloadLimit, downloads = downloads,
                )
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Starts a web share of files ticked in the in-app picker. [onResult] runs on the main thread. */
    fun startWebShare(files: List<File>, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) { startWeb(files.map { outgoing(it) }, onResult) }
    }

    /** Same, for files chosen with the system picker (TVs that have one). */
    fun startWebShareUris(uris: List<Uri>, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) { startWeb(uris.map { OutgoingFiles.describe(appContext, it) }, onResult) }
    }

    private suspend fun startWeb(files: List<OutgoingFile>, onResult: (Boolean) -> Unit) {
        val ok = when {
            files.isEmpty() -> false
            ShareRuntime.node.value == null -> {
                _messages.send("SHARE64 is still starting \u2014 try again in a moment")
                false
            }
            WebShareHost.start(appContext, files, identity.displayName, settings.webAutoAllow, WebShareOptions.from(settings)) == null -> {
                _messages.send("Couldn't start web sharing")
                false
            }
            else -> true
        }
        viewModelScope.launch { onResult(ok) }
    }

    fun stopWebShare() = WebShareHost.stop()

    fun setWebAutoAllow(on: Boolean) {
        settings.webAutoAllow = on
        WebShareHost.session.value?.server?.setAutoAllow(on)
    }

    fun approveWebClient(id: String) { WebShareHost.session.value?.server?.approve(id) }
    fun denyWebClient(id: String) { WebShareHost.session.value?.server?.deny(id) }
    fun removeWebClient(id: String) { WebShareHost.session.value?.server?.remove(id) }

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

    /** Declines this offer and never shows an offer from the same device again. */
    fun blockSender(offer: TvOffer) {
        val n = ShareRuntime.node.value
        val isFolder = n?.transfers?.value?.get(offer.id)?.group != null
        val device = if (isFolder) n?.blockFolderSender(offer.id) else n?.blockSenderOf(offer.id)
        postMessage(if (device != null) "Blocked ${device.name}" else "Declined")
    }

    fun unblockAll() {
        for (d in blocked.devices.value) blocked.remove(d.id)
        postMessage("Unblocked all devices")
    }
    /** [id] is a transfer id, or the id of a folder row (all the files of the folder are meant then). */
    fun cancel(id: Long) {
        val n = ShareRuntime.node.value ?: return
        val members = n.transfers.value.values.filter { it.group?.id == id }
        if (members.isEmpty()) { n.cancel(id); return }
        for (dir in members.map { it.direction }.toSet()) {
            if (dir == Direction.SEND) FolderSender.cancel(id)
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
                _messages.send("SHARE64 is still starting — try again in a moment")
                return@launch
            }
            node.connectManually(input).fold(
                onSuccess = { _messages.send("Added ${it.displayName}") },
                onFailure = { _messages.send(it.message ?: "Could not connect") },
            )
        }
    }

    fun postMessage(text: String) { _messages.trySend(text) }

    // ---------------------------------------------------------------- settings

    fun setDeviceName(name: String) {
        if (name.isBlank()) return
        identity.displayName = name
        _settings.value = readSettings()
        ShareService.restart(appContext)
    }

    fun setReceiveInBackground(enabled: Boolean) {
        settings.receiveInBackground = enabled
        _settings.value = readSettings()
    }

    fun setAutoUpdateCheck(enabled: Boolean) {
        settings.autoUpdateCheck = enabled
        _settings.value = readSettings()
    }

    fun setAutoAccept(enabled: Boolean) {
        settings.autoAccept = enabled
        _settings.value = readSettings()
        ShareService.restart(appContext)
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

    // ---------------------------------------------------------------- debug log

    private val _debugLog = MutableStateFlow<String?>(null)

    /** The debug report while its dialog is open (the TV has no share sheet, so it is read on screen or saved). */
    val debugLog: StateFlow<String?> = _debugLog.asStateFlow()

    fun openDebugLog() {
        viewModelScope.launch {
            _debugLog.value = withContext(Dispatchers.IO) { DebugReports.build(appContext) }
        }
    }

    fun closeDebugLog() { _debugLog.value = null }

    /** Saves the report as a text file next to the received files, so it can be sent to a phone with SHARE64. */
    fun saveDebugLog() {
        val text = _debugLog.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val saved = try {
                val tmp = File(appContext.cacheDir, "share64-debug-log.txt")
                tmp.writeText(text)
                FileExporter.export(appContext, tmp, "share64-debug-log.txt", settings.downloadTreeUri)
            } catch (_: Exception) {
                null
            }
            _messages.send(if (saved != null) "Saved the log to ${saved.location}" else "Couldn't save the log")
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val pairingEvents: Flow<PairedDevice> = ShareRuntime.node.flatMapLatest { it?.newlyPaired ?: emptyFlow() }

    init {
        // A device scanned this TV's QR code and proved it: say so.
        viewModelScope.launch { pairingEvents.collect { _messages.send("Paired with ${it.name}") } }
        // Texts received while the app was closed are still there.
        viewModelScope.launch(Dispatchers.IO) { ShareRuntime.initNotes(appContext) }
    }

    /** Texts and links received from other devices, newest first, until dismissed. */
    val notes: StateFlow<List<ReceivedNote>> = ShareRuntime.notes

    fun dismissNote(id: Long) = ShareRuntime.dismissNote(id)

    fun setAutoAcceptTrusted(enabled: Boolean) {
        settings.autoAcceptTrusted = enabled
        _settings.value = readSettings()
        ShareService.restart(appContext)
    }

    /** Stops trusting every paired device; each asks before sending again. */
    fun forgetAllPaired() {
        for (d in paired.devices.value) paired.remove(d.id)
    }

    /** True while this TV's own QR code is on screen: only then can a scanning device pair with it. */
    fun setPairingActive(active: Boolean) {
        val node = ShareRuntime.node.value ?: return
        if (active) node.beginPairing() else node.endPairing()
    }

    private fun readSettings() =
        TvSettings(
            identity.displayName, settings.receiveInBackground, settings.autoAccept, settings.autoAcceptTrusted, settings.autoUpdateCheck,
            settings.sortByType, settings.webRequirePin, settings.webTimeLimitMinutes, settings.webDownloadLimit,
        )
}
