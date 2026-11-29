package com.share64.network

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A device we have paired with: we know its identity and it knows ours. */
data class PairedDevice(val id: String, val name: String, val pairedAtMs: Long)

/**
 * The devices this one trusts. A device becomes paired when its QR code is scanned with the code's
 * secret (or when it scans ours), so only someone standing next to the screen can do it. The list is
 * kept across restarts. Files from paired devices can be accepted without asking.
 */
class PairedDevices(private val store: Store) {
    /** Where the list lives. The app uses SharedPreferences; tests use memory. */
    interface Store {
        fun load(): String?
        fun save(text: String)
    }

    constructor(context: Context) : this(PrefsStore(context.applicationContext))

    private val _devices = MutableStateFlow(decode(store.load()))
    val devices: StateFlow<List<PairedDevice>> = _devices.asStateFlow()

    val ids: Set<String> get() = _devices.value.mapTo(HashSet()) { it.id }

    fun isPaired(id: String): Boolean = _devices.value.any { it.id == id }

    /** Adds or renames a device. Returns true if it was not paired before. */
    @Synchronized
    fun add(id: String, name: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!ID.matches(id)) return false
        val clean = PeerTxt.sanitizeName(name)
        val old = _devices.value.firstOrNull { it.id == id }
        val next = if (old == null) _devices.value + PairedDevice(id, clean, nowMs)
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

    private class PrefsStore(context: Context) : Store {
        private val prefs = context.getSharedPreferences("share64_paired", Context.MODE_PRIVATE)
        override fun load(): String? = prefs.getString("devices", null)
        override fun save(text: String) { prefs.edit().putString("devices", text).apply() }
    }

    companion object {
        private val ID = Regex("[0-9a-f]{32}")

        @Volatile
        private var shared: PairedDevices? = null

        /**
         * The one list for this process. The service, the screens and the settings all use it, so a device
         * paired in one place shows up in every other at once.
         */
        fun get(context: Context): PairedDevices =
            shared ?: synchronized(this) { shared ?: PairedDevices(context.applicationContext).also { shared = it } }

        /** One device per line: id, time paired and name, separated by tabs. Names never contain tabs or newlines. */
        internal fun encode(list: List<PairedDevice>): String =
            list.joinToString("\n") { "${it.id}\t${it.pairedAtMs}\t${it.name.replace('\t', ' ').replace('\n', ' ')}" }

        internal fun decode(text: String?): List<PairedDevice> {
            if (text.isNullOrBlank()) return emptyList()
            val out = ArrayList<PairedDevice>()
            for (line in text.split('\n')) {
                val parts = line.split('\t', limit = 3)
                if (parts.size != 3 || !ID.matches(parts[0])) continue
                val at = parts[1].toLongOrNull() ?: continue
                if (out.none { it.id == parts[0] }) out += PairedDevice(parts[0], parts[2], at)
            }
            return out
        }
    }
}
