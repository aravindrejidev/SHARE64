package com.share64.network

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A device the person does not want offers from. [id] is the id of its identity key (see [DeviceIdentity]). */
data class BlockedDevice(val id: String, val name: String, val blockedAtMs: Long)

/**
 * The devices that may not send anything to this one. The list is kept across restarts and handed to the
 * native engine, which refuses a blocked device right after the handshake (nothing is shown to the person,
 * even with "accept automatically" on). Blocking is undone from Settings.
 */
class BlockedDevices(private val store: PairedDevices.Store) {
    constructor(context: Context) : this(PrefsStore(context.applicationContext))

    private val _devices = MutableStateFlow(decode(store.load()))
    val devices: StateFlow<List<BlockedDevice>> = _devices.asStateFlow()

    fun isBlocked(id: String): Boolean = _devices.value.any { it.id == id }

    /** Adds or renames a device. Returns true if it was not blocked before. */
    @Synchronized
    fun add(id: String, name: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!ID.matches(id)) return false
        val clean = PeerTxt.sanitizeName(name)
        val old = _devices.value.firstOrNull { it.id == id }
        val next = if (old == null) _devices.value + BlockedDevice(id, clean, nowMs)
        else _devices.value.map { if (it.id == id) it.copy(name = clean) else it }
        _devices.value = next
        store.save(encode(next))
        return old == null
    }

    @Synchronized
    fun remove(id: String) {
        val next = _devices.value.filterNot { it.id == id }
        if (next.size == _devices.value.size) return
        _devices.value = next
        store.save(encode(next))
    }

    private class PrefsStore(context: Context) : PairedDevices.Store {
        private val prefs = context.getSharedPreferences("share64_blocked", Context.MODE_PRIVATE)
        override fun load(): String? = prefs.getString("devices", null)
        override fun save(text: String) { prefs.edit().putString("devices", text).apply() }
    }

    companion object {
        private val ID = Regex("[0-9a-f]{32}")

        @Volatile
        private var shared: BlockedDevices? = null

        /** The one list for this process: the service, the screens and the settings all see the same devices. */
        fun get(context: Context): BlockedDevices =
            shared ?: synchronized(this) { shared ?: BlockedDevices(context.applicationContext).also { shared = it } }

        /** One device per line: id, time blocked and name, separated by tabs. Names never contain tabs or newlines. */
        internal fun encode(list: List<BlockedDevice>): String =
            list.joinToString("\n") { "${it.id}\t${it.blockedAtMs}\t${it.name.replace('\t', ' ').replace('\n', ' ')}" }

        internal fun decode(text: String?): List<BlockedDevice> {
            if (text.isNullOrBlank()) return emptyList()
            val out = ArrayList<BlockedDevice>()
            for (line in text.split('\n')) {
                val parts = line.split('\t', limit = 3)
                if (parts.size != 3 || !ID.matches(parts[0])) continue
                val at = parts[1].toLongOrNull() ?: continue
                if (out.none { it.id == parts[0] }) out += BlockedDevice(parts[0], parts[2], at)
            }
            return out
        }
    }
}
