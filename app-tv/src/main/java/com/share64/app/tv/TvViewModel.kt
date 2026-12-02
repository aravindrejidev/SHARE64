package com.share64.app.tv

import android.app.Application
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.share64.app.core.AppSettings
import com.share64.app.core.Formatting
import com.share64.app.core.OutgoingFile
import com.share64.app.core.OutgoingFiles
import com.share64.app.core.ShareRuntime
import com.share64.app.core.ShareService
import com.share64.app.core.TransferItem
import com.share64.app.core.ReceivedNote
import com.share64.app.core.TextNotes
import com.share64.app.core.TransferPresenter
import com.share64.app.core.WebFileInfo
import com.share64.app.core.WebShareHost
import com.share64.core.TransferSnapshot
import com.share64.core.TransferState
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
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

/** [trusted]: the sender is one of our paired devices. */
data class TvOffer(val id: Long, val fileName: String, val sender: String, val size: String, val trusted: Boolean = false)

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
)

data class TvSettings(
    val deviceName: String,
    val receiveInBackground: Boolean,
    val autoAccept: Boolean,
    val autoAcceptTrusted: Boolean,
    val autoUpdateCheck: Boolean,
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

    val state: StateFlow<TvUiState> = combine(nodeState, ShareRuntime.receivedUris, ShareRuntime.receivedLocations) { node, received, locations ->
        val ordered = TransferPresenter.order(node.transfers.values)
        val items = ordered.map { TransferPresenter.present(it, received.containsKey(it.id), savedTo = locations[it.id]) }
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
                TvOffer(
                    it.id,
                    if (TextNotes.isNote(it.name)) "a text message" else it.name,
                    it.peerName ?: "another device",
                    Formatting.bytes(it.totalBytes),
                    it.trusted,
                )
            },
            qrPayload = qrPayloadFor(node),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TvUiState(deviceName = identity.displayName))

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
            combine(s.server.clients, s.server.autoAllow, addressesFlow) { clients, auto, addresses ->
                TvWebShareUi(addresses.map { s.server.url(it) }, s.sender, s.files, s.totalBytes, clients, auto)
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
            WebShareHost.start(appContext, files, identity.displayName, settings.webAutoAllow) == null -> {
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

    fun accept(id: Long) { ShareRuntime.node.value?.accept(id) }
    fun decline(id: Long) { ShareRuntime.node.value?.decline(id) }
    fun cancel(id: Long) { ShareRuntime.node.value?.cancel(id) }
    fun dismiss(id: Long) { ShareRuntime.node.value?.dismiss(id) }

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
        )
}
