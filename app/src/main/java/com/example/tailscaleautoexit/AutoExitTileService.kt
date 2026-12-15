package com.example.tailscaleautoexit

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class AutoExitTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val prefs = Prefs(this)
        if (!prefs.isEnabled && !prefs.runAsExitNodeMode && prefs.exitNodeName.isBlank()) {
            syncTile(subtitleOverride = "Set exit node in app")
            return
        }
        prefs.isEnabled = !prefs.isEnabled
        if (prefs.shouldRunService) {
            if (MonitorService.isServiceRunning) {
                MonitorService.refresh(this)
            } else {
                MonitorService.start(this)
            }
        } else {
            MonitorService.stop(this)
        }
        syncTile()
    }

    private fun syncTile(subtitleOverride: String? = null) {
        val tile = qsTile ?: return
        val prefs = Prefs(this)
        tile.label = "Auto Exit"
        tile.state = if (prefs.isEnabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitleOverride ?: when {
                !prefs.isEnabled -> "Off"
                prefs.runAsExitNodeMode -> "This device"
                prefs.exitNodeName.isNotBlank() -> prefs.exitNodeName
                else -> "On"
            }
        }
        tile.updateTile()
    }
}
