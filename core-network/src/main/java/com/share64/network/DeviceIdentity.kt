package com.share64.network

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.share64.core.NativeCrypto
import java.io.File

/**
 * This device: its secret identity key, the id that key gives it, and the user-editable display name.
 *
 * The key is generated once and kept in the app's private, backup-excluded storage. The device id is a hash
 * of the matching public key, so nobody can claim this id without the key.
 */
class DeviceIdentity(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("share64_identity", Context.MODE_PRIVATE)

    /** 32 secret bytes. Never log it, show it or send it anywhere. */
    val privateKey: ByteArray = loadOrCreateKey(appContext)

    /** 32 hex characters: the hash of the public key. Safe to show, advertise and put in a QR code. */
    val id: String = NativeCrypto.deviceId(privateKey)
        ?: throw IllegalStateException("could not derive the device id")

    /** Takes effect for a new [Share64Node]; the running engine keeps the name it started with. */
    var displayName: String
        get() = prefs.getString("name", null)?.takeIf { it.isNotBlank() }
            ?: PeerTxt.sanitizeName(Build.MODEL ?: "Android")
        set(value) {
            prefs.edit().putString("name", PeerTxt.sanitizeName(value)).apply()
        }

    val type: DeviceType =
        if (appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) DeviceType.TV
        else DeviceType.PHONE

    fun local(): LocalDevice = LocalDevice(id, displayName, type)

    private companion object {
        private const val KEY_FILE = "identity.key"
        private val lock = Any()
        @Volatile private var cached: ByteArray? = null

        /** One key per process, created at most once even when the service and the UI ask at the same time. */
        fun loadOrCreateKey(context: Context): ByteArray {
            cached?.let { return it }
            synchronized(lock) {
                cached?.let { return it }
                val file = File(context.noBackupFilesDir, KEY_FILE)
                val existing = runCatching { file.readBytes() }.getOrNull()
                if (existing != null && existing.size == 32) return existing.also { cached = it }
                val fresh = NativeCrypto.generatePrivateKey()
                    ?: throw IllegalStateException("no secure random source for the device key")
                val tmp = File(context.noBackupFilesDir, "$KEY_FILE.tmp")
                tmp.writeBytes(fresh)
                tmp.setReadable(false, false)
                tmp.setReadable(true, true)
                tmp.setWritable(false, false)
                tmp.setWritable(true, true)
                check(tmp.renameTo(file)) { "could not store the device key" }
                cached = fresh
                return fresh
            }
        }
    }
}
