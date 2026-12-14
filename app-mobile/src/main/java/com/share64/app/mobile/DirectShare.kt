package com.share64.app.mobile

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

/**
 * Direct Share: the devices that files were sent to most recently appear in Android's share sheet, so a
 * photo from the gallery can go to "Aravind's TV" in one tap. They are published as sharing shortcuts;
 * Android hands the chosen one back to [MainActivity] as the shortcut id, which [keyOf] turns into a device.
 */
object DirectShare {
    const val CATEGORY = "com.share64.app.category.RECENT_DEVICE"

    private const val PREFS = "share64_recent_targets"
    private const val KEY = "targets"
    private const val ID_PREFIX = "dev:"
    const val MAX_TARGETS = 4

    /** A device by the id of its identity key ([com.share64.network.PeerDevice.identityId]) and its name. */
    data class Target(val key: String, val name: String)

    fun shortcutId(key: String): String = ID_PREFIX + key

    /** The device key behind a shortcut id from the share sheet, or null when it is not one of ours. */
    fun keyOf(shortcutId: String?): String? =
        shortcutId?.takeIf { it.startsWith(ID_PREFIX) }?.removePrefix(ID_PREFIX)?.takeIf { it.isNotEmpty() }

    /** [t] first, then the older ones without a second copy of it, at most [max] in all. */
    internal fun remember(list: List<Target>, t: Target, max: Int = MAX_TARGETS): List<Target> =
        (listOf(t) + list.filter { it.key != t.key }).take(max)

    private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    /** One device per line: key, tab, name. */
    internal fun encode(list: List<Target>): String = list.joinToString("\n") { clean(it.key) + "\t" + clean(it.name) }

    internal fun decode(text: String?): List<Target> {
        if (text.isNullOrBlank()) return emptyList()
        val out = ArrayList<Target>()
        for (line in text.split('\n')) {
            val parts = line.split('\t', limit = 2)
            if (parts.size == 2 && parts[0].isNotEmpty() && out.none { it.key == parts[0] }) out += Target(parts[0], parts[1])
        }
        return out
    }

    /** Call after files started going to [name]: it moves to the top of the share sheet. Never throws. */
    fun remember(context: Context, key: String, name: String) {
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val next = remember(decode(prefs.getString(KEY, null)), Target(key, name))
            prefs.edit().putString(KEY, encode(next)).apply()
            publish(context, next)
        } catch (_: Exception) {
            // sharing shortcuts are a convenience: a failure must never get in the way of a transfer
        }
    }

    private fun publish(context: Context, targets: List<Target>) {
        val app = context.applicationContext
        val limit = minOf(MAX_TARGETS, ShortcutManagerCompat.getMaxShortcutCountPerActivity(app))
        if (limit <= 0 || targets.isEmpty()) return
        val shortcuts = targets.take(limit).mapIndexed { index, t ->
            ShortcutInfoCompat.Builder(app, shortcutId(t.key))
                .setShortLabel(t.name)
                .setLongLabel("Send to ${t.name}")
                .setIcon(IconCompat.createWithResource(app, R.drawable.ic_direct_share))
                .setIntent(Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
                .setCategories(setOf(CATEGORY))
                .setLongLived(true)
                .setRank(index)
                .build()
        }
        ShortcutManagerCompat.setDynamicShortcuts(app, shortcuts)
    }
}
