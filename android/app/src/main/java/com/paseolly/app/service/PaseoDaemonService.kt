package com.paseolly.app.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.paseolly.app.R
import com.paseolly.app.config.PaseollySettings
import com.paseolly.app.config.PaseollySettingsStore
import com.paseolly.app.daemon.AccessSnapshot
import com.paseolly.app.daemon.CreatedInviteResult
import com.paseolly.app.daemon.LocalDaemonState
import com.paseolly.app.daemon.LocalDaemonStatus
import com.paseolly.app.daemon.LocalPaseoDaemonManager
import com.paseolly.app.ui.MainActivity
import com.paseolly.app.updater.HybridUpdater
import com.paseolly.app.updater.LocalVoiceState
import com.paseolly.app.updater.PluginUpdatesState
import com.paseolly.app.updater.UpdateActionKind
import com.paseolly.app.updater.UpdateCheckResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class PaseollyUiState(
    val settings: PaseollySettings = PaseollySettings(),
    val daemonStatus: LocalDaemonStatus = LocalDaemonStatus(),
    val accessSnapshot: AccessSnapshot = AccessSnapshot(),
    val batteryUnrestricted: Boolean = false,
    val localVoiceState: LocalVoiceState = LocalVoiceState(),
    val updateState: UpdateCheckResult = UpdateCheckResult(),
    val pluginState: PluginUpdatesState = PluginUpdatesState(),
)

/**
 * Persistent foreground service running the local ARM64 Paseo daemon on `127.0.0.1:6767`.
 *
 * Kept alive independently of any Bluetooth or peripheral state whenever the daemon is switched ON
 * (via app UI or Android Control Center Quick Settings tile), with automatic notification recovery
 * if dismissed and automatic restart on task swipe or device reboot.
 */
class PaseoDaemonService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var store: PaseollySettingsStore
    private lateinit var daemon: LocalPaseoDaemonManager
    private lateinit var updater: HybridUpdater
    private lateinit var powerManager: PowerManager
    private lateinit var alarmManager: AlarmManager
    private var isForegroundActive = false
    @Volatile private var autoInstallAttempted = false
    @Volatile private var providerOpRunning = false
    @Volatile private var pluginOpRunning = false
    @Volatile private var localVoiceOpRunning = false

    private val notificationWatchdogRunnable = object : Runnable {
        override fun run() {
            val s = currentState().settings
            if (!s.daemonEnabled) return
            if (!isPersistentNotificationShowing()) {
                startForegroundCompat(forceNotify = true)
            }
            if (!daemon.isWantRunning()) {
                daemon.start(s.relayEnabled, s.hostName)
            }
            mainHandler.postDelayed(this, NOTIFICATION_WATCHDOG_MS)
        }
    }

    private val notifDismissReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_NOTIFICATION_DISMISSED) return
            if (currentState().settings.daemonEnabled) {
                startForegroundCompat(forceNotify = true)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = PaseollySettingsStore(this)
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager

        val loaded = store.load()
        daemon = LocalPaseoDaemonManager(this, store) { dStatus ->
            updateState { copy(daemonStatus = dStatus) }
            if (currentState().settings.daemonEnabled) {
                refreshNotification()
            }
            if (dStatus.state == LocalDaemonState.RUNNING) {
                refreshAccessSnapshot()
                refreshInstalledPlugins()
                if (!autoInstallAttempted) {
                    autoInstallAttempted = true
                    autoInstallMissingProvidersIfNeeded()
                }
            }
            PaseoDaemonTileService.requestTileUpdate(this)
        }
        updater = HybridUpdater(this, daemon)

        val initialMissing = updater.missingProviderIds()
        val initialPlugins = updater.loadInstalledPlugins(queryRunningDaemon = false)
        updateState {
            copy(
                settings = loaded,
                daemonStatus = LocalDaemonStatus(
                    state = if (loaded.daemonEnabled) LocalDaemonState.STARTING else LocalDaemonState.STOPPED,
                    detail = if (loaded.daemonEnabled) "Starting…" else "Stopped",
                    hostName = loaded.hostName,
                    password = loaded.password,
                    relayEnabled = loaded.relayEnabled,
                ),
                batteryUnrestricted = queryBatteryUnrestricted(),
                localVoiceState = updater.loadLocalVoiceState(),
                updateState = UpdateCheckResult(
                    actionKind = if (initialMissing.isNotEmpty()) {
                        UpdateActionKind.INSTALL_MISSING_PROVIDERS
                    } else {
                        UpdateActionKind.UP_TO_DATE
                    },
                    summary = if (initialMissing.isNotEmpty()) {
                        "Auto-installing ${initialMissing.size} AI providers on-phone once daemon boots…"
                    } else {
                        "All 6 AI providers ready on-phone · Tap Check Updates anytime"
                    },
                    providers = updater.loadInstalledProviders(),
                    missingProviderIds = initialMissing,
                ),
                pluginState = PluginUpdatesState(
                    summary = formatPluginsSummary(initialPlugins.size),
                    plugins = initialPlugins,
                ),
            )
        }

        runCatching {
            val f = IntentFilter(ACTION_NOTIFICATION_DISMISSED)
            ContextCompat.registerReceiver(this, notifDismissReceiver, f, ContextCompat.RECEIVER_NOT_EXPORTED)
        }

        ensureNotificationChannel()
        if (loaded.daemonEnabled) {
            startForegroundCompat(forceNotify = true)
            mainHandler.removeCallbacks(notificationWatchdogRunnable)
            mainHandler.postDelayed(notificationWatchdogRunnable, NOTIFICATION_WATCHDOG_MS)
            daemon.start(loaded.relayEnabled, loaded.hostName)
        }
        PaseoDaemonTileService.requestTileUpdate(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startedAsFgs = intent?.getBooleanExtra(EXTRA_STARTED_AS_FGS, false) == true
        when (intent?.action) {
            ACTION_START_DAEMON -> setDaemonEnabled(true)
            ACTION_STOP_DAEMON -> {
                if (startedAsFgs && !isForegroundActive) {
                    startForegroundCompat(forceNotify = false)
                }
                setDaemonEnabled(false)
            }
            ACTION_TOGGLE_DAEMON -> {
                if (startedAsFgs && !isForegroundActive) {
                    startForegroundCompat(forceNotify = false)
                }
                toggleDaemon()
            }
            ACTION_RESTORE_NOTIFICATION, ACTION_ENSURE_SERVICE -> {
                if (currentState().settings.daemonEnabled) {
                    startForegroundCompat(forceNotify = true)
                    if (!daemon.isWantRunning()) {
                        val s = currentState().settings
                        daemon.start(s.relayEnabled, s.hostName)
                    }
                    mainHandler.removeCallbacks(notificationWatchdogRunnable)
                    mainHandler.postDelayed(notificationWatchdogRunnable, NOTIFICATION_WATCHDOG_MS)
                } else {
                    if (startedAsFgs) {
                        startForegroundCompat(forceNotify = false)
                    }
                    stopForegroundNotification()
                    cancelServiceRecoveryAlarm()
                    maybeStopSelfWhenIdle()
                }
            }
            else -> {
                if (currentState().settings.daemonEnabled) {
                    startForegroundCompat(forceNotify = false)
                } else if (startedAsFgs) {
                    startForegroundCompat(forceNotify = false)
                    stopForegroundNotification()
                    maybeStopSelfWhenIdle()
                }
            }
        }
        refreshBatteryStatus()
        PaseoDaemonTileService.requestTileUpdate(this)
        return if (currentState().settings.daemonEnabled) START_STICKY else START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!currentState().settings.daemonEnabled) {
            maybeStopSelfWhenIdle()
            return
        }
        startForegroundCompat(forceNotify = true)
        runCatching {
            sendBroadcast(Intent(this, PaseoBootReceiver::class.java).setAction(ACTION_ENSURE_SERVICE))
        }
        scheduleServiceRecoveryAlarm(1_200L)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        val shouldRecover = currentState().settings.daemonEnabled
        instance = null
        runCatching { unregisterReceiver(notifDismissReceiver) }
        mainHandler.removeCallbacksAndMessages(null)
        scope.cancel()
        daemon.release()
        PaseoDaemonTileService.requestTileUpdate(this)
        if (shouldRecover) {
            scheduleServiceRecoveryAlarm(1_800L)
        } else {
            cancelServiceRecoveryAlarm()
        }
        super.onDestroy()
    }

    // --- Public API ---

    private fun hasActiveUiOp(): Boolean = providerOpRunning || pluginOpRunning || localVoiceOpRunning

    private fun maybeStopSelfWhenIdle() {
        if (!currentState().settings.daemonEnabled && !MainActivity.isForeground && !hasActiveUiOp()) {
            stopForegroundNotification()
            stopSelf()
        }
    }

    fun onUiVisibilityChanged(foreground: Boolean) {
        if (!foreground) {
            mainHandler.postDelayed({ maybeStopSelfWhenIdle() }, 1_000L)
        }
    }

    fun setDaemonEnabled(enabled: Boolean) {
        store.setDaemonEnabled(enabled)
        val cur = currentState().settings.copy(daemonEnabled = enabled)
        updateState { copy(settings = cur) }
        if (enabled) {
            startForegroundCompat(forceNotify = true)
            mainHandler.removeCallbacks(notificationWatchdogRunnable)
            mainHandler.postDelayed(notificationWatchdogRunnable, NOTIFICATION_WATCHDOG_MS)
            daemon.start(cur.relayEnabled, cur.hostName)
        } else {
            cancelServiceRecoveryAlarm()
            mainHandler.removeCallbacks(notificationWatchdogRunnable)
            stopForegroundNotification()
            daemon.stop {
                mainHandler.post { maybeStopSelfWhenIdle() }
            }
        }
        PaseoDaemonTileService.requestTileUpdate(this)
    }

    fun toggleDaemon(): Boolean {
        val next = !currentState().settings.daemonEnabled
        setDaemonEnabled(next)
        return next
    }

    fun setHostName(name: String) {
        val clean = name.trim().ifBlank { PaseollySettingsStore.DEFAULT_HOST_NAME }
        store.setHostName(clean)
        updateState { copy(settings = settings.copy(hostName = clean)) }
        daemon.setHostName(clean)
        refreshNotification()
        PaseoDaemonTileService.requestTileUpdate(this)
    }

    fun setPassword(password: String) {
        val clean = password.trim()
        store.setPassword(clean)
        updateState { copy(settings = settings.copy(password = clean)) }
        daemon.setPassword(clean)
    }

    fun setRelayEnabled(enabled: Boolean) {
        store.setRelayEnabled(enabled)
        updateState { copy(settings = settings.copy(relayEnabled = enabled)) }
        daemon.setRelayEnabled(enabled)
    }

    fun setStartOnBoot(enabled: Boolean) {
        store.setStartOnBoot(enabled)
        updateState { copy(settings = settings.copy(startOnBoot = enabled)) }
    }

    fun markAutostartConfigured(configured: Boolean) {
        store.setAutostartConfigured(configured)
        updateState { copy(settings = settings.copy(autostartConfigured = configured)) }
    }

    fun refreshBatteryStatus() {
        updateState {
            copy(
                batteryUnrestricted = queryBatteryUnrestricted(),
                localVoiceState = if (localVoiceOpRunning) localVoiceState else updater.loadLocalVoiceState(),
            )
        }
    }

    fun restartDaemon() {
        val s = currentState().settings
        if (!s.daemonEnabled) {
            setDaemonEnabled(true)
        } else {
            daemon.restart(s.relayEnabled, s.hostName)
        }
    }

    fun fetchPairingLink(onResult: (String, String?) -> Unit) {
        val cur = currentState().settings
        val needEnableRelay = !cur.relayEnabled
        if (needEnableRelay) {
            store.setRelayEnabled(true)
            updateState { copy(settings = settings.copy(relayEnabled = true)) }
        }
        daemon.fetchPairingLink { url, err ->
            if (needEnableRelay && cur.daemonEnabled && url.isNotBlank()) {
                daemon.restart(relayEnabled = true, hostName = cur.hostName)
            }
            mainHandler.post { onResult(url, err) }
        }
    }

    fun refreshAccessSnapshot(onDone: (AccessSnapshot) -> Unit = {}) {
        daemon.fetchAccessSnapshot { snap ->
            updateState { copy(accessSnapshot = snap) }
            mainHandler.post { onDone(snap) }
        }
    }

    fun setAccessControlEnabled(enabled: Boolean, onDone: (Boolean, String?) -> Unit = { _, _ -> }) {
        daemon.setAccessControlEnabled(enabled) { ok, err ->
            refreshAccessSnapshot()
            mainHandler.post { onDone(ok, err) }
        }
    }

    fun createDeviceInvite(
        accountName: String? = null,
        role: String = "collaborator",
        expires: String = "24h",
        onDone: (CreatedInviteResult?, String?) -> Unit,
    ) {
        val cur = currentState().settings
        if (!cur.relayEnabled) {
            store.setRelayEnabled(true)
            updateState { copy(settings = settings.copy(relayEnabled = true)) }
        }
        daemon.createDeviceInvite(accountName = accountName, role = role, expires = expires) { invite, err ->
            refreshAccessSnapshot()
            mainHandler.post { onDone(invite, err) }
        }
    }

    fun revokeAccessTarget(targetId: String, onDone: (Boolean, String?) -> Unit = { _, _ -> }) {
        daemon.revokeAccessTarget(targetId) { ok, err ->
            refreshAccessSnapshot()
            mainHandler.post { onDone(ok, err) }
        }
    }

    // --- On-Phone Auto-Installer & 2-Tier Hybrid Updater API ---

    private fun autoInstallMissingProvidersIfNeeded() {
        val missing = updater.missingProviderIds()
        if (missing.isEmpty() || providerOpRunning) return
        runOnPhoneProviderInstall(missing, label = "Auto-installing ${missing.size} AI providers…") { _, _ -> }
    }

    fun installMissingProviders(onDone: (Boolean, String) -> Unit = { _, _ -> }) {
        val missing = updater.missingProviderIds()
        if (missing.isEmpty()) {
            val refreshed = updater.loadInstalledProviders()
            updateState {
                copy(
                    updateState = updateState.copy(
                        actionKind = UpdateActionKind.UP_TO_DATE,
                        missingProviderIds = emptyList(),
                        providers = refreshed,
                        summary = "All 6 AI providers are installed on-phone",
                    ),
                )
            }
            onDone(true, "All 6 providers already installed")
            return
        }
        runOnPhoneProviderInstall(missing, label = "Installing ${missing.size} missing providers…", onDone = onDone)
    }

    fun checkForUpdates(onDone: (UpdateCheckResult) -> Unit = {}) {
        if (providerOpRunning) {
            onDone(currentState().updateState)
            return
        }
        updateState {
            copy(
                updateState = updateState.copy(
                    checking = true,
                    error = "",
                    summary = "Checking all 6 on-phone providers & Core APK…",
                ),
            )
        }
        scope.launch {
            val res = runCatching { updater.checkForUpdates() }.getOrElse { err ->
                currentState().updateState.copy(
                    checking = false,
                    error = err.message ?: "Update check failed",
                    summary = "Check failed: ${err.message?.take(90) ?: "network error"}",
                )
            }
            updateState { copy(updateState = res) }
            mainHandler.post { onDone(res) }
        }
    }

    fun runOnPhoneProvidersUpdate(onDone: (Boolean, String) -> Unit) {
        val cur = currentState().updateState
        val ids = (cur.missingProviderIds + cur.onPhoneOutdatedIds)
            .distinct()
            .ifEmpty { HybridUpdater.ON_PHONE_PROVIDER_IDS }
        runOnPhoneProviderInstall(ids, label = "Updating ${ids.size} provider(s) on-phone…", onDone = onDone)
    }

    // --- Host Plugins Discovery & Updates ---

    fun refreshInstalledPlugins() {
        if (pluginOpRunning) return
        scope.launch {
            runCatching {
                val cur = currentState().pluginState
                val prevById = cur.plugins.associateBy { it.id }
                val rows = updater.loadInstalledPlugins(previousById = prevById, queryRunningDaemon = true)
                val outdated = rows.filter { it.updateAvailable }.map { it.id }
                updateState {
                    val ps = pluginState
                    if (ps.checking || ps.updating) this
                    else copy(
                        pluginState = ps.copy(
                            plugins = rows,
                            outdatedIds = outdated,
                            summary = if (outdated.isNotEmpty()) {
                                ps.summary
                            } else if (ps.summary.startsWith("All ") || ps.summary.startsWith("Antigravitly")) {
                                formatPluginsSummary(rows.size)
                            } else {
                                ps.summary
                            },
                        ),
                    )
                }
            }
        }
    }

    fun checkForPluginUpdates(onDone: (PluginUpdatesState) -> Unit = {}) {
        if (pluginOpRunning) {
            onDone(currentState().pluginState)
            return
        }
        pluginOpRunning = true
        updateState {
            copy(
                pluginState = pluginState.copy(
                    checking = true,
                    error = "",
                    summary = "Checking installed plugins on host…",
                ),
            )
        }
        scope.launch {
            val res = runCatching { updater.checkForPluginUpdates() }.getOrElse { err ->
                currentState().pluginState.copy(
                    checking = false,
                    error = err.message ?: "Plugin update check failed",
                    summary = "Check failed: ${err.message?.take(90) ?: "network error"}",
                )
            }
            pluginOpRunning = false
            updateState { copy(pluginState = res) }
            mainHandler.post { onDone(res) }
        }
    }

    fun updateInstalledPlugins(
        targetIds: List<String>? = null,
        onDone: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        if (pluginOpRunning) {
            onDone(false, "Plugin update already in progress")
            return
        }
        val cur = currentState().pluginState
        val ids = (targetIds ?: cur.outdatedIds).distinct()
        if (ids.isEmpty()) {
            onDone(true, "All installed plugins are up to date")
            return
        }
        pluginOpRunning = true
        updateState {
            copy(
                pluginState = pluginState.copy(
                    updating = true,
                    progressPercent = 0,
                    error = "",
                    summary = if (ids.size == 1) "Updating ${ids.first()}…" else "Updating ${ids.size} plugin(s)…",
                ),
            )
        }
        scope.launch {
            val wl = runCatching {
                powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Paseolly:PluginUpdate").apply {
                    setReferenceCounted(false)
                    acquire(10 * 60_000L)
                }
            }.getOrNull()
            val res = try {
                runCatching {
                    val outcome = updater.updatePlugins(ids, cur.plugins) { activeId, step, pct ->
                        val prevById = currentState().pluginState.plugins.associateBy { it.id }
                        val rows = updater.loadInstalledPlugins(
                            activeId = activeId,
                            activeStep = step,
                            previousById = prevById,
                            queryRunningDaemon = false,
                        )
                        updateState {
                            copy(
                                pluginState = pluginState.copy(
                                    updating = true,
                                    progressPercent = pct,
                                    summary = step,
                                    plugins = rows,
                                ),
                            )
                        }
                    }
                    if (outcome.needsDaemonRestart && currentState().settings.daemonEnabled) {
                        daemon.restart()
                    }
                    val prevById = currentState().pluginState.plugins.associateBy { it.id }
                        .filterKeys { it !in ids }
                    val refreshed = updater.loadInstalledPlugins(
                        previousById = prevById,
                        queryRunningDaemon = !outcome.needsDaemonRestart,
                    )
                    val remainingOutdated = refreshed.filter { it.updateAvailable }.map { it.id }
                    val msg = when {
                        outcome.failedSummary.isNotEmpty() && outcome.updatedSummary.isNotEmpty() ->
                            "Updated ${outcome.updatedCount}; failed: ${outcome.failedSummary.joinToString(", ")}"
                        outcome.failedSummary.isNotEmpty() ->
                            "Failed: ${outcome.failedSummary.joinToString(", ")}"
                        outcome.updatedSummary.isNotEmpty() ->
                            "Updated: ${outcome.updatedSummary.joinToString(", ")}"
                        else -> "All installed plugins are up to date"
                    }
                    updateState {
                        copy(
                            pluginState = pluginState.copy(
                                updating = false,
                                progressPercent = -1,
                                plugins = refreshed,
                                outdatedIds = remainingOutdated,
                                summary = msg,
                                error = if (outcome.failedSummary.isNotEmpty()) msg else "",
                            ),
                        )
                    }
                    (outcome.failedSummary.isEmpty()) to msg
                }.getOrElse { err ->
                    val msg = err.message ?: "Plugin update failed"
                    val refreshed = updater.loadInstalledPlugins(queryRunningDaemon = false)
                    updateState {
                        copy(
                            pluginState = pluginState.copy(
                                updating = false,
                                progressPercent = -1,
                                plugins = refreshed,
                                error = msg,
                                summary = "Plugin update failed: ${msg.take(90)}",
                            ),
                        )
                    }
                    false to msg
                }
            } finally {
                runCatching { if (wl?.isHeld == true) wl.release() }
            }
            pluginOpRunning = false
            mainHandler.post { onDone(res.first, res.second) }
        }
    }

    private fun formatPluginsSummary(count: Int): String = when {
        count <= 1 -> "Antigravitly pre-installed · Tap Check Updates anytime"
        else -> "Antigravitly pre-installed · $count plugins on host"
    }

    private fun runOnPhoneProviderInstall(
        ids: List<String>,
        label: String,
        onDone: (Boolean, String) -> Unit,
    ) {
        if (providerOpRunning) {
            onDone(false, "Provider install already in progress")
            return
        }
        providerOpRunning = true
        updateState {
            copy(
                updateState = updateState.copy(
                    updating = true,
                    progressPercent = 0,
                    error = "",
                    summary = label,
                ),
            )
        }
        scope.launch {
            val wl = runCatching {
                powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Paseolly:ProviderInstall").apply {
                    setReferenceCounted(false)
                    acquire(15 * 60_000L)
                }
            }.getOrNull()
            val res = try {
                runCatching {
                    val outcome = updater.installOrUpdateProviders(ids) { activeId, step, pct ->
                        val rows = updater.loadInstalledProviders(activeId = activeId, activeStep = step)
                        updateState {
                            copy(
                                updateState = updateState.copy(
                                    updating = true,
                                    progressPercent = pct,
                                    summary = step,
                                    providers = rows,
                                ),
                            )
                        }
                    }
                    if (outcome.installedCount > 0 && currentState().settings.daemonEnabled) {
                        daemon.restart()
                    }
                    val remainingMissing = updater.missingProviderIds()
                    val refreshed = updater.loadInstalledProviders()
                    val msg = when {
                        outcome.failedSummary.isNotEmpty() && outcome.installedSummary.isNotEmpty() ->
                            "Installed ${outcome.installedCount}; failed: ${outcome.failedSummary.joinToString(", ")}"
                        outcome.failedSummary.isNotEmpty() ->
                            "Failed: ${outcome.failedSummary.joinToString(", ")}"
                        outcome.installedSummary.isNotEmpty() ->
                            "Ready on-phone: ${outcome.installedSummary.joinToString(", ")}"
                        else -> "All 6 AI providers are up to date"
                    }
                    val nextKind = if (remainingMissing.isNotEmpty()) {
                        UpdateActionKind.INSTALL_MISSING_PROVIDERS
                    } else {
                        UpdateActionKind.UP_TO_DATE
                    }
                    updateState {
                        copy(
                            updateState = updateState.copy(
                                actionKind = nextKind,
                                updating = false,
                                progressPercent = -1,
                                missingProviderIds = remainingMissing,
                                onPhoneOutdatedIds = emptyList(),
                                providers = refreshed,
                                summary = msg,
                                error = if (outcome.failedSummary.isNotEmpty()) msg else "",
                            ),
                        )
                    }
                    (outcome.failedSummary.isEmpty()) to msg
                }.getOrElse { err ->
                    val msg = err.message ?: "Provider install failed"
                    val remainingMissing = updater.missingProviderIds()
                    updateState {
                        copy(
                            updateState = updateState.copy(
                                actionKind = if (remainingMissing.isNotEmpty()) {
                                    UpdateActionKind.INSTALL_MISSING_PROVIDERS
                                } else {
                                    updateState.actionKind
                                },
                                updating = false,
                                progressPercent = -1,
                                missingProviderIds = remainingMissing,
                                providers = updater.loadInstalledProviders(),
                                error = msg,
                                summary = "Provider setup failed: ${msg.take(90)}",
                            ),
                        )
                    }
                    false to msg
                }
            } finally {
                runCatching { if (wl?.isHeld == true) wl.release() }
            }
            providerOpRunning = false
            mainHandler.post { onDone(res.first, res.second) }
        }
    }

    fun installLocalVoice(onDone: (Boolean, String) -> Unit = { _, _ -> }) {
        if (localVoiceOpRunning) {
            onDone(false, "Local Voice installation already in progress")
            return
        }
        localVoiceOpRunning = true
        updateState {
            copy(
                localVoiceState = updater.loadLocalVoiceState(
                    busy = true,
                    progressPercent = 0,
                    detail = "Downloading sherpa-onnx (~24 MB)…",
                ),
            )
        }
        scope.launch {
            val wl = runCatching {
                powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Paseolly:LocalVoiceInstall").apply {
                    setReferenceCounted(false)
                    acquire(10 * 60_000L)
                }
            }.getOrNull()
            val res = try {
                runCatching {
                    val ver = updater.installLocalVoice { step, pct ->
                        updateState {
                            copy(
                                localVoiceState = localVoiceState.copy(
                                    busy = true,
                                    progressPercent = pct,
                                    detail = step,
                                    error = "",
                                ),
                            )
                        }
                    }
                    if (currentState().settings.daemonEnabled) {
                        daemon.restart()
                    }
                    val msg = "Local Voice v$ver installed — download Whisper Turbo & Kokoro in Paseo Settings → Voice"
                    updateState {
                        copy(localVoiceState = updater.loadLocalVoiceState(detail = "Ready · v$ver"))
                    }
                    true to msg
                }.getOrElse { err ->
                    val msg = err.message ?: "Local Voice installation failed"
                    daemon.appendLog("Local Voice install failed: $msg")
                    updateState {
                        copy(localVoiceState = updater.loadLocalVoiceState(error = msg))
                    }
                    false to msg
                }
            } finally {
                runCatching { if (wl?.isHeld == true) wl.release() }
            }
            localVoiceOpRunning = false
            mainHandler.post { onDone(res.first, res.second) }
        }
    }

    fun removeLocalVoice(onDone: (Boolean, String) -> Unit = { _, _ -> }) {
        if (localVoiceOpRunning) {
            onDone(false, "Local Voice operation in progress")
            return
        }
        localVoiceOpRunning = true
        updateState {
            copy(localVoiceState = localVoiceState.copy(busy = true, detail = "Removing Local Voice runtime…", error = ""))
        }
        scope.launch {
            val res = runCatching {
                updater.removeLocalVoice()
                if (currentState().settings.daemonEnabled) {
                    daemon.restart()
                }
                updateState { copy(localVoiceState = updater.loadLocalVoiceState()) }
                true to "Removed Local Voice runtime"
            }.getOrElse { err ->
                val msg = err.message ?: "Failed removing Local Voice runtime"
                updateState { copy(localVoiceState = updater.loadLocalVoiceState(error = msg)) }
                false to msg
            }
            localVoiceOpRunning = false
            mainHandler.post { onDone(res.first, res.second) }
        }
    }

    fun downloadAndPrepareApkInstall(onReady: (Intent?, String?) -> Unit) {
        val url = currentState().updateState.apkDownloadUrl
        if (url.isBlank()) {
            onReady(null, "No APK download URL available — tap Check Updates first")
            return
        }
        updateState {
            copy(
                updateState = updateState.copy(
                    updating = true,
                    progressPercent = 0,
                    error = "",
                    summary = "Downloading Paseolly APK update (0%)…",
                ),
            )
        }
        scope.launch {
            val res = runCatching {
                updater.downloadApkForInstall(url) { pct ->
                    updateState {
                        copy(
                            updateState = updateState.copy(
                                progressPercent = pct,
                                summary = "Downloading Paseolly APK ($pct%)…",
                            ),
                        )
                    }
                }
            }
            res.onSuccess { intent ->
                updateState {
                    copy(
                        updateState = updateState.copy(
                            updating = false,
                            progressPercent = 100,
                            summary = "APK ready — confirm install in Android prompt",
                        ),
                    )
                }
                mainHandler.post { onReady(intent, null) }
            }.onFailure { err ->
                val msg = err.message ?: "APK download failed"
                updateState {
                    copy(
                        updateState = updateState.copy(
                            updating = false,
                            progressPercent = -1,
                            error = msg,
                            summary = "Download failed: ${msg.take(90)}",
                        ),
                    )
                }
                mainHandler.post { onReady(null, msg) }
            }
        }
    }

    // --- Persistent Foreground Notification ---

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Paseolly Daemon",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps the local Paseo daemon running reliably in the background"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val st = currentState()
        val d = st.daemonStatus
        val title = when (d.state) {
            LocalDaemonState.RUNNING -> "Paseolly · ${d.hostName} Online"
            LocalDaemonState.EXTRACTING -> "Paseolly · Unpacking Runtime"
            LocalDaemonState.STARTING -> "Paseolly · Starting ${d.hostName}"
            LocalDaemonState.ERROR -> "Paseolly · Restarting Daemon"
            LocalDaemonState.STOPPED -> "Paseolly · Stopped"
        }
        val content = when (d.state) {
            LocalDaemonState.RUNNING ->
                "${d.listenAddress} · ${if (d.password.isBlank()) "No password" else "Password protected"}${if (d.relayEnabled) " · Relay ON" else ""}"
            else -> d.detail
        }

        val openPi = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPi = PendingIntent.getService(
            this,
            2,
            Intent(this, PaseoDaemonService::class.java).setAction(ACTION_STOP_DAEMON),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dismissPi = PendingIntent.getBroadcast(
            this,
            3,
            Intent(ACTION_NOTIFICATION_DISMISSED).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_paseolly)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(openPi)
            .setDeleteIntent(dismissPi)
            .setOngoing(true)
            .setAutoCancel(false)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    private fun startForegroundCompat(forceNotify: Boolean = false) {
        val notif = buildNotification()
        if (!isForegroundActive) {
            val started = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
                true
            }.recoverCatching {
                startForeground(NOTIF_ID, notif)
                true
            }.getOrDefault(false)
            if (started) isForegroundActive = true
        } else if (forceNotify) {
            runCatching {
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIF_ID, notif)
            }
        }
    }

    private fun refreshNotification() {
        if (!currentState().settings.daemonEnabled) return
        startForegroundCompat(forceNotify = true)
    }

    private fun stopForegroundNotification() {
        if (isForegroundActive) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            isForegroundActive = false
        }
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.cancel(NOTIF_ID)
        }
    }

    private fun isPersistentNotificationShowing(): Boolean = runCatching {
        val nm = getSystemService(NotificationManager::class.java)
        nm.activeNotifications.any { it.id == NOTIF_ID }
    }.getOrDefault(false)

    private fun recoveryAlarmPendingIntent(flags: Int = PendingIntent.FLAG_UPDATE_CURRENT): PendingIntent? =
        PendingIntent.getBroadcast(
            this,
            RECOVERY_ALARM_REQUEST_CODE,
            Intent(this, PaseoBootReceiver::class.java).setAction(ACTION_ENSURE_SERVICE),
            flags or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun scheduleServiceRecoveryAlarm(delayMs: Long) {
        val pi = recoveryAlarmPendingIntent() ?: return
        runCatching {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + delayMs,
                pi,
            )
        }
    }

    private fun cancelServiceRecoveryAlarm() {
        val pi = recoveryAlarmPendingIntent(PendingIntent.FLAG_NO_CREATE) ?: return
        runCatching { alarmManager.cancel(pi) }
        runCatching { pi.cancel() }
    }

    private fun queryBatteryUnrestricted(): Boolean = runCatching {
        powerManager.isIgnoringBatteryOptimizations(packageName)
    }.getOrDefault(false)

    private fun currentState(): PaseollyUiState = _state.value

    private fun updateState(transform: PaseollyUiState.() -> PaseollyUiState) {
        _state.value = _state.value.transform()
    }

    companion object {
        @Volatile var instance: PaseoDaemonService? = null
        private val _state = MutableStateFlow(PaseollyUiState())
        val state: StateFlow<PaseollyUiState> = _state

        const val CHANNEL_ID = "paseolly_daemon_channel"
        const val NOTIF_ID = 6767
        private const val RECOVERY_ALARM_REQUEST_CODE = 44
        private const val NOTIFICATION_WATCHDOG_MS = 30_000L

        const val EXTRA_STARTED_AS_FGS = "started_as_fgs"
        const val ACTION_START_DAEMON = "com.paseolly.action.START_DAEMON"
        const val ACTION_STOP_DAEMON = "com.paseolly.action.STOP_DAEMON"
        const val ACTION_TOGGLE_DAEMON = "com.paseolly.action.TOGGLE_DAEMON"
        const val ACTION_ENSURE_SERVICE = "com.paseolly.action.ENSURE_SERVICE"
        const val ACTION_RESTORE_NOTIFICATION = "com.paseolly.action.RESTORE_NOTIFICATION"
        const val ACTION_NOTIFICATION_DISMISSED = "com.paseolly.action.NOTIFICATION_DISMISSED"

        fun startServiceIntent(context: Context, action: String? = null): Intent =
            Intent(context, PaseoDaemonService::class.java).apply {
                if (action != null) this.action = action
                putExtra(EXTRA_STARTED_AS_FGS, true)
            }

        fun ensureStartedStrict(context: Context, action: String? = null) {
            val intent = startServiceIntent(context, action)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun ensureStarted(context: Context, action: String? = null) {
            runCatching { ensureStartedStrict(context, action) }
        }
    }
}
