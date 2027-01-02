package com.paseolly.app.ui

import android.app.Activity
import android.os.Build
import android.os.Bundle
import com.paseolly.app.service.PaseoDaemonService

/** Zero-UI translucent bridge for starting PaseoDaemonService from Quick Settings on Android 14–16. */
class PaseoTileTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        }
        val action = intent?.getStringExtra(EXTRA_SERVICE_ACTION) ?: PaseoDaemonService.ACTION_START_DAEMON
        runCatching { PaseoDaemonService.ensureStarted(applicationContext, action) }
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        const val EXTRA_SERVICE_ACTION = "service_action"
    }
}
