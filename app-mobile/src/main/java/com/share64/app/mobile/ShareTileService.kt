package com.share64.app.mobile

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.share64.app.core.AppSettings
import com.share64.app.core.ShareService
import com.share64.app.core.WebShareHost

/**
 * Quick Settings tile: switches sharing on and off without opening the app, exactly like the switch on the
 * Receive screen (same setting, same service).
 */
class ShareTileService : TileService() {
    override fun onStartListening() {
        refresh()
    }

    override fun onClick() {
        val settings = AppSettings(applicationContext)
        if (settings.sharingEnabled) {
            settings.sharingEnabled = false
            WebShareHost.stop()
            ShareService.stop(applicationContext)
        } else {
            settings.sharingEnabled = true
            // Android may refuse a foreground service started from here: then the app itself starts it.
            if (!startSharing()) openApp()
        }
        refresh()
    }

    private fun startSharing(): Boolean = try {
        val i = Intent(applicationContext, ShareService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
        true
    } catch (_: Exception) {
        false
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val on = AppSettings(applicationContext).sharingEnabled
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "SHARE64"
        tile.subtitle = if (on) "Sharing on" else "Sharing off"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_share)
        tile.updateTile()
    }
}
