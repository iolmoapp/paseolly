package com.paseolly.app.service

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.paseolly.app.R
import com.paseolly.app.config.PaseollySettingsStore
import com.paseolly.app.daemon.LocalDaemonState

/**
 * Android / HyperOS Control Center Quick Settings Tile (RedEye-style ON/OFF daemon switch).
 *
 * Lets users start or stop the local Paseo daemon directly from the Control Center shade
 * without opening Paseolly, showing live Running/Starting/Stopped status and hostname.
 */
class PaseoDaemonTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileUi()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        syncTileUi()
    }

    override fun onClick() {
        super.onClick()
        val store = PaseollySettingsStore(this)
        val runningService = PaseoDaemonService.instance
        if (runningService != null) {
            runningService.toggleDaemon()
        } else {
            val nextEnabled = !store.load().daemonEnabled
            store.setDaemonEnabled(nextEnabled)
            if (nextEnabled) {
                PaseoDaemonService.ensureStarted(this, PaseoDaemonService.ACTION_START_DAEMON)
            }
        }
        syncTileUi()
    }

    private fun syncTileUi() {
        val tile = qsTile ?: return
        val svcState = PaseoDaemonService.state.value
        val storeSettings = PaseollySettingsStore(this).load()
        val enabled = PaseoDaemonService.instance?.let { svcState.settings.daemonEnabled } ?: storeSettings.daemonEnabled
        val hostName = PaseoDaemonService.instance?.let { svcState.settings.hostName } ?: storeSettings.hostName
        val daemonState = if (PaseoDaemonService.instance != null) {
            svcState.daemonStatus.state
        } else if (enabled) {
            LocalDaemonState.STARTING
        } else {
            LocalDaemonState.STOPPED
        }

        tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_paseolly)
        tile.label = getString(R.string.qs_tile_label)
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !enabled -> "Off"
                daemonState == LocalDaemonState.RUNNING -> "On · $hostName"
                daemonState == LocalDaemonState.EXTRACTING -> "Unpacking…"
                daemonState == LocalDaemonState.ERROR -> "Restarting…"
                else -> "Starting…"
            }
        }
        tile.updateTile()
    }

    companion object {
        fun requestTileUpdate(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, PaseoDaemonTileService::class.java))
            }
        }
    }
}
