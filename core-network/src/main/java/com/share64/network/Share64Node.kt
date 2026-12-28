package com.share64.network

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.util.Log
import com.share64.core.GroupInfo
import com.share64.core.Direction
import com.share64.core.TransferSnapshot
import com.share64.core.TransferState
import com.share64.core.TransferEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One SHARE64 endpoint: native engine (receiver + senders) + DNS-SD discovery.
 *
 * Typical use from a foreground service / ViewModel:
 * ```
 * val node = Share64Node(context, saveDir = File(getExternalFilesDir(null), "Received"))
 * node.start()
 * node.peers.collect { ... }          // who is around
 * node.transfers.collect { ... }      // progress, offers, results
 * node.send(peer, file)
 * ```
 */
class Share64Node(
    context: Context,
    private val saveDir: File,
    autoAccept: Boolean = false,
    /** Accept files without asking, but only from paired devices. */
    autoAcceptTrusted: Boolean = false,
    /** Port to listen on first; if it is busy any free port is used and advertised instead. */
    private val preferredPort: Int = TransferEngine.DEFAULT_PORT,
    val identity: DeviceIdentity = DeviceIdentity(context),
    /** The devices this one trusts (see [PairedDevices]). */
    val paired: PairedDevices = PairedDevices.get(context),
    /** The devices that may not send anything here (see [BlockedDevices]). */
    val blocked: BlockedDevices = BlockedDevices.get(context),
) : AutoCloseable {
    // A failure in a background observer must never take the whole app down.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, t -> Log.e(TAG, "background task failed", t) },
    )
    private var monitors: List<Job> = emptyList()
    private val closed = AtomicBoolean(false)

    val engine = TransferEngine(
        deviceName = identity.displayName,
        identity = identity.privateKey,
        autoAccept = autoAccept,
        autoAcceptTrusted = autoAcceptTrusted,
    )
    private val discovery = DiscoveryManager(context, scope, identity.local(), identity.privateKey)

    private val _pairingCode = MutableStateFlow<String?>(null)

    /**
     * The pairing secret inside the QR code on display (URL-safe base64), or null when no code is being shown.
     * While it is set, a device that scans the code and proves it becomes a paired device.
     */
    val pairingCode: StateFlow<String?> = _pairingCode.asStateFlow()
    private var pairingExpiry: Job? = null

    private val _newlyPaired = MutableSharedFlow<PairedDevice>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Fires when a device pairs with this one by scanning our code. */
    val newlyPaired: SharedFlow<PairedDevice> = _newlyPaired.asSharedFlow()

    val peers get() = discovery.peers
    val localAddresses get() = discovery.localAddresses
    val discoveryStatus get() = discovery.status
    /** Which kind of network we are on (home Wi-Fi, hotspot, ...), detected automatically. */
    val network get() = discovery.profile
    val transfers get() = engine.transfers
    val events get() = engine.events
    val listeningPort get() = engine.listeningPort

    /** Starts the receiver and begins advertising/discovering. Returns the listening port. */
    @Synchronized
    fun start(): Int {
        check(!closed.get()) { "Share64Node is closed" }
        // Blocked devices must be refused from the very first connection, before the monitors start.
        engine.setBlocked(blocked.devices.value.map { it.id })
        val port = try {
            engine.startReceiver(saveDir, preferredPort)
        } catch (_: IOException) {
            engine.startReceiver(saveDir, 0) // preferred port busy: any free port, advertised via DNS-SD
        }
        discovery.start(port)
        if (monitors.isEmpty()) monitors = startMonitors()
        return port
    }

    /**
     * Keeps the native engine in step with what Android says about connectivity:
     *  - the address list changed  -> tell the engine (it drops dead connections at once, waits
     *    while offline and reconnects/resumes the moment the net is back);
     *  - a peer re-appeared under a new address -> running sends switch to it immediately.
     */
    private fun startMonitors(): List<Job> = listOf(
        // The engine decides who gets in without asking: keep its list of paired devices current.
        scope.launch { paired.devices.collect { list -> engine.setTrusted(list.map { it.id }) } },
        // Blocked devices are refused by the engine before anything is shown.
        scope.launch { blocked.devices.collect { list -> engine.setBlocked(list.map { it.id }) } },
        // Files of a folder the person already answered for are accepted / refused without asking again.
        scope.launch { engine.transfers.collect { reactToFolderOffers(it) } },
        // Someone scanned our code and proved it: remember them, and show a fresh code to the next person.
        scope.launch {
            engine.paired.collect { p ->
                if (paired.add(p.id, p.name)) {
                    paired.devices.value.firstOrNull { it.id == p.id }?.let { _newlyPaired.tryEmit(it) }
                }
                if (_pairingCode.value != null) beginPairing()
            }
        },
        scope.launch {
            var previous: List<String>? = null
            discovery.localAddresses.collect { next ->
                val action = NetworkPolicy.decide(previous, next)
                previous = next
                if (action != null) engine.networkChanged(action.up, action.dropConnections)
            }
        },
        scope.launch {
            val lastAddress = HashMap<String, Pair<String, Int>>()
            discovery.peers.collect { list ->
                for (p in list) {
                    if (p.manual || PeerRegistry.isScanned(p)) continue
                    val now = p.host to p.port
                    val before = lastAddress.put(p.id, now)
                    if (before != null && before != now) engine.updatePeerAddress(p.id, p.host, p.port)
                }
            }
        },
        scope.launch { learnAboutVisitors() },
    )

    /**
     * Somebody said hello to our receiver (they scanned our QR code, probed us, sent a file). If we do
     * not know them yet, knock back on their default port: a QR scan then makes both devices see each
     * other, and discovery that only works in one direction heals itself.
     */
    private suspend fun learnAboutVisitors() {
        val lastTry = HashMap<String, Long>()
        engine.peerSeen.collect { seen ->
            val ip = seen.ip
            if (!QrPayload.isPrivateIpv4(ip)) return@collect
            if (ip in discovery.localAddresses.value) return@collect
            if (discovery.peers.value.any { it.host == ip || (seen.id.isNotEmpty() && it.identityId == seen.id) }) return@collect
            val now = System.currentTimeMillis()
            if (now - (lastTry[ip] ?: 0L) < VISITOR_COOLDOWN_MS) return@collect
            lastTry[ip] = now
            withContext(Dispatchers.IO) {
                val port = TransferEngine.DEFAULT_PORT
                // The visitor's id is known from its handshake: the device that answers must be that one.
                val reply = HandshakeProbe.query(ip, port, identity.privateKey, identity.displayName, expectId = seen.id, timeoutMs = 1_500)
                if (reply != null && reply.protocolVersion == PeerTxt.PROTOCOL_VERSION) {
                    discovery.addSeenPeer(ip, port, reply.deviceName.ifBlank { seen.name }, reply.protocolVersion, reply.deviceId)
                }
            }
        }
    }

    /** What the other device needs to connect to us (the content of our QR code); null while we are not reachable. */
    fun connectInfo(): ConnectInfo? {
        val port = listeningPort.value
        val addresses = localAddresses.value
        if (port <= 0 || addresses.isEmpty()) return null
        val me = identity.local()
        return ConnectInfo(me.id, me.displayName, me.type, port, addresses, _pairingCode.value)
    }

    /**
     * Call when this device's QR code appears: a fresh random secret goes into the code and into the engine,
     * so whoever scans it can pair. It lapses by itself after a few minutes, or at [endPairing].
     */
    @Synchronized
    fun beginPairing() {
        val secret = ByteArray(PAIR_SECRET_BYTES).also { SecureRandom().nextBytes(it) }
        engine.setPairingSecret(secret)
        _pairingCode.value = Base64.encodeToString(secret, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        pairingExpiry?.cancel()
        pairingExpiry = scope.launch {
            delay(PAIRING_WINDOW_MS)
            endPairing()
        }
    }

    /** Call when the QR code goes away: nobody can pair with the old code any more. */
    @Synchronized
    fun endPairing() {
        pairingExpiry?.cancel()
        pairingExpiry = null
        engine.setPairingSecret(null)
        _pairingCode.value = null
    }

    /**
     * Connects to the device whose QR code was scanned: tries every address in the code at once, keeps the
     * one that answers, and adds the device under its real id (so resume survives address changes).
     * Our own handshake also tells the other side about us, so it adds us back by itself.
     */
    suspend fun connectFromQr(text: String): QrConnectResult = withContext(Dispatchers.IO) {
        val info = when (val parsed = QrPayload.parse(text)) {
            is QrParse.Invalid -> return@withContext QrConnectResult.Invalid(parsed.reason)
            is QrParse.Ok -> parsed.info
        }
        if (info.id == identity.local().id) return@withContext QrConnectResult.OwnCode
        val secret = info.pairSecret?.let { runCatching { Base64.decode(it, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP) }.getOrNull() }
        // The id in the code is a hash of the other device's key: only that device can answer. With the code's
        // secret we also prove we saw it, so the other device pairs with us at the same moment.
        val wrongDevice = AtomicBoolean(false)
        val reached = QrConnector.firstReachable(info.addresses) { host ->
            val outcome = if (secret != null) {
                HandshakeProbe.pair(host, info.port, identity.privateKey, identity.displayName, info.id, secret, QR_PROBE_TIMEOUT_MS)
            } else {
                HandshakeProbe.check(host, info.port, identity.privateKey, identity.displayName, info.id, QR_PROBE_TIMEOUT_MS)
            }
            when (outcome) {
                is HandshakeProbe.Outcome.Found -> outcome.result
                is HandshakeProbe.Outcome.Failed -> {
                    if (outcome.wrongDevice) wrongDevice.set(true)
                    null
                }
            }
        }
        if (reached == null) {
            return@withContext if (wrongDevice.get()) QrConnectResult.WrongDevice(info) else QrConnectResult.Unreachable(info)
        }
        if (reached.reply.protocolVersion != PeerTxt.PROTOCOL_VERSION) {
            return@withContext QrConnectResult.Incompatible(info, reached.reply.protocolVersion)
        }
        val didPair = secret != null
        if (didPair) paired.add(info.id, info.name.ifBlank { reached.reply.deviceName })
        val peer = PeerDevice(
            id = info.id,
            serviceName = "",
            displayName = info.name.ifBlank { reached.reply.deviceName.ifBlank { reached.host } },
            type = info.type,
            host = reached.host,
            port = info.port,
            protocolVersion = reached.reply.protocolVersion,
            reachable = true,
            lastSeenMs = System.currentTimeMillis(),
            manual = true,
            deviceId = info.id,
        )
        discovery.addManualPeer(peer)
        QrConnectResult.Connected(peer, paired = didPair)
    }

    @Synchronized
    fun stop() {
        monitors.forEach { it.cancel() }
        monitors = emptyList()
        discovery.stop()
        engine.stopReceiver()
    }

    /** Peer ids are stable, so an interrupted transfer resumes even after the peer's IP changed. */
    fun send(peer: PeerDevice, file: File, displayName: String = file.name, group: GroupInfo? = null): Long =
        engine.sendFile(peer.host, peer.port, file, peerKey = peer.identityId, displayName = displayName, group = group)

    /** For content:// sources; the engine takes ownership of [descriptor]. [group]: the file is part of a folder. */
    fun send(peer: PeerDevice, descriptor: ParcelFileDescriptor, displayName: String, group: GroupInfo? = null): Long =
        engine.sendDescriptor(peer.host, peer.port, descriptor, displayName, peerKey = peer.identityId, group = group)

    /** Fallback when mDNS is blocked (AP isolation, some routers): verifies a typed address by handshake. */
    suspend fun connectManually(input: String): Result<PeerDevice> = withContext(Dispatchers.IO) {
        val addr = AddressParser.parse(input)
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid address"))
        val port = addr.port ?: TransferEngine.DEFAULT_PORT
        val reply = HandshakeProbe.query(addr.host, port, identity.privateKey, identity.displayName)
            ?: return@withContext Result.failure(IOException("No SHARE64 device at ${addr.host}:$port"))
        if (reply.protocolVersion != PeerTxt.PROTOCOL_VERSION) {
            return@withContext Result.failure(IOException("Incompatible protocol version ${reply.protocolVersion}"))
        }
        val peer = PeerDevice(
            id = "manual:${addr.host}:$port",
            serviceName = "",
            displayName = reply.deviceName.ifBlank { addr.host },
            type = DeviceType.OTHER,
            host = addr.host,
            port = port,
            protocolVersion = reply.protocolVersion,
            reachable = true,
            lastSeenMs = System.currentTimeMillis(),
            manual = true,
            deviceId = reply.deviceId,
        )
        discovery.addManualPeer(peer)
        Result.success(peer)
    }

    fun removePeer(id: String) = discovery.removePeer(id)

    // Closed-safe: the UI may still hold this node for a moment after the service shut it down.
    fun accept(transferId: Long) = engine.accept(transferId)
    fun decline(transferId: Long) = engine.decline(transferId)

    // ---------------------------------------------------------------- folders

    private val groupGate = GroupGate()
    private val groupAnswered = HashSet<Long>()

    /** Answers the offered files whose folder was already answered. Called for every change of [transfers]. */
    private fun reactToFolderOffers(map: Map<Long, TransferSnapshot>) {
        val todo = ArrayList<Pair<Long, Boolean>>()
        synchronized(groupAnswered) {
            groupAnswered.retainAll(map.keys)
            for (t in map.values) {
                if (t.state != TransferState.OFFERED || t.direction != Direction.RECEIVE || t.group == null) continue
                if (t.id in groupAnswered) continue
                when (groupGate.react(t)) {
                    GroupGate.Reaction.ACCEPT -> { groupAnswered += t.id; todo += t.id to true }
                    GroupGate.Reaction.DECLINE -> { groupAnswered += t.id; todo += t.id to false }
                    GroupGate.Reaction.ASK -> Unit
                }
            }
        }
        for ((id, yes) in todo) if (yes) engine.accept(id) else engine.decline(id)
    }

    /** "Accept" on a folder: this offer and every later file of the same folder from the same device. */
    fun acceptFolder(transferId: Long) {
        val offer = transfers.value[transferId] ?: return
        if (!groupGate.accept(offer)) { engine.accept(transferId); return }
        reactToFolderOffers(transfers.value)
    }

    /** "Decline" on a folder. */
    fun declineFolder(transferId: Long) {
        val offer = transfers.value[transferId] ?: return
        if (!groupGate.decline(offer)) { engine.decline(transferId); return }
        reactToFolderOffers(transfers.value)
    }

    /** "Block this device" on a folder: its files are refused and the device is blocked like [blockSenderOf]. */
    fun blockFolderSender(transferId: Long): BlockedDevice? {
        val offer = transfers.value[transferId]
        if (offer != null) groupGate.decline(offer)
        val device = blockSenderOf(transferId)
        reactToFolderOffers(transfers.value)
        return device
    }

    /**
     * Stops a folder, in either direction: running files are cancelled, waiting offers refused, and the files
     * that would still come from the same device are refused.
     */
    fun cancelFolder(groupId: Long, direction: Direction) {
        val members = transfers.value.values.filter { it.group?.id == groupId && it.direction == direction }
        for (t in members) {
            if (direction == Direction.RECEIVE) groupGate.decline(t)
            when (t.state) {
                TransferState.OFFERED -> engine.decline(t.id)
                TransferState.ACTIVE, TransferState.RETRYING, TransferState.INTERRUPTED -> engine.cancel(t.id)
                else -> Unit
            }
        }
    }

    /** Removes the finished files of a folder from [transfers]. */
    fun dismissFolder(groupId: Long, direction: Direction) {
        for (t in transfers.value.values) {
            if (t.group?.id == groupId && t.direction == direction && t.state.isTerminal) engine.dismiss(t.id)
        }
    }

    /**
     * Declines the offer and blocks (and unpairs) the device that sent it, so nothing more from it ever
     * reaches the person. Returns the blocked device, or null when the sender is not known (the offer is
     * still declined).
     */
    fun blockSenderOf(transferId: Long): BlockedDevice? {
        val offer = transfers.value[transferId]
        engine.decline(transferId)
        val id = offer?.peerId?.takeIf { it.isNotEmpty() } ?: return null
        blocked.add(id, offer.peerName.orEmpty())
        paired.remove(id)
        return blocked.devices.value.firstOrNull { it.id == id }
    }
    fun cancel(transferId: Long) = engine.cancel(transferId)
    fun dismiss(transferId: Long) = engine.dismiss(transferId)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            monitors.forEach { it.cancel() }
            discovery.stop()
            engine.close() // stops the receiver, cancels and joins all native threads
            scope.cancel()
        }
    }

    private companion object {
        const val TAG = "SHARE64"
        const val VISITOR_COOLDOWN_MS = 30_000L
        const val QR_PROBE_TIMEOUT_MS = 2_500
        const val PAIR_SECRET_BYTES = 16
        const val PAIRING_WINDOW_MS = 10 * 60_000L
    }
}
