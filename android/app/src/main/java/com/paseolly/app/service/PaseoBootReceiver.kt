package com.paseolly.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.paseolly.app.config.PaseollySettingsStore

class PaseoBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val settings = PaseollySettingsStore(context).load()
        when (action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                if (settings.daemonEnabled && settings.startOnBoot) {
                    PaseoDaemonService.ensureStarted(context, PaseoDaemonService.ACTION_ENSURE_SERVICE)
                }
            }
            Intent.ACTION_MY_PACKAGE_REPLACED,
            PaseoDaemonService.ACTION_ENSURE_SERVICE,
            PaseoDaemonService.ACTION_RESTORE_NOTIFICATION -> {
                if (settings.daemonEnabled) {
                    PaseoDaemonService.ensureStarted(context, PaseoDaemonService.ACTION_ENSURE_SERVICE)
                }
            }
            PaseoDaemonService.ACTION_TOGGLE_DAEMON -> {
                PaseoDaemonService.ensureStarted(context, PaseoDaemonService.ACTION_TOGGLE_DAEMON)
            }
        }
        PaseoDaemonTileService.requestTileUpdate(context)
    }
}
