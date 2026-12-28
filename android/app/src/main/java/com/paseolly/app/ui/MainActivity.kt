package com.paseolly.app.ui

import android.Manifest
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.paseolly.app.BuildConfig
import com.paseolly.app.R
import com.paseolly.app.config.PaseollySettingsStore
import com.paseolly.app.daemon.LocalDaemonState
import com.paseolly.app.daemon.LocalPaseoDaemonManager
import com.paseolly.app.service.PaseoDaemonService
import com.paseolly.app.service.PaseoDaemonTileService
import com.paseolly.app.service.PaseollyUiState
import com.paseolly.app.updater.ProviderVersionInfo
import com.paseolly.app.updater.UpdateActionKind
import com.paseolly.app.updater.UpdateTier
import kotlinx.coroutines.launch

/**
 * High-contrast Swiss Monochrome (Black & White) UI for Paseolly — standalone on-phone Paseo daemon.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvStatusPill: TextView
    private lateinit var swDaemonMaster: Switch
    private lateinit var tvDaemonDetail: TextView
    private lateinit var tvDaemonMeta: TextView
    private lateinit var etHostName: EditText
    private lateinit var etPassword: EditText
    private lateinit var swRelay: Switch
    private lateinit var btnPairingLink: Button
    private lateinit var btnBattery: Button
    private lateinit var btnAutostart: Button
    private lateinit var btnNotifs: Button
    private lateinit var swStartOnBoot: Switch
    private lateinit var tvUpdaterSummary: TextView
    private lateinit var btnCheckUpdates: Button
    private lateinit var btnApplyUpdate: Button
    private lateinit var providersContainer: LinearLayout

    private var syncingControls = false
    private var latestState = PaseollyUiState()

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        render(latestState)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildRootLayout())

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val settings = PaseollySettingsStore(this).load()
        if (settings.daemonEnabled) {
            PaseoDaemonService.ensureStarted(this, PaseoDaemonService.ACTION_ENSURE_SERVICE)
        } else {
            runCatching { startService(Intent(this, PaseoDaemonService::class.java)) }
        }

        lifecycleScope.launch {
            PaseoDaemonService.state.collect { st ->
                latestState = st
                render(st)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        PaseoDaemonService.instance?.refreshBatteryStatus()
        latestState = PaseoDaemonService.state.value
        render(latestState)
    }

    private fun buildRootLayout(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(COLOR_BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            fitsSystemWindows = true
            isFillViewport = true
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(30))
        }

        // Top B&W Brand Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(14))
        }
        val logoIv = ImageView(this).apply {
            setImageResource(R.drawable.ic_qs_paseolly)
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = makeRoundedRect(COLOR_CARD, COLOR_BORDER_STRONG, 12)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) }
        }
        val brandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        brandCol.addView(
            TextView(this).apply {
                text = "Paseolly"
                textSize = 22f
                setTextColor(COLOR_WHITE)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
        )
        brandCol.addView(
            TextView(this).apply {
                text = "On-Phone Paseo Daemon · v${BuildConfig.VERSION_NAME}"
                textSize = 11.5f
                setTextColor(COLOR_MUTED)
            },
        )
        tvStatusPill = TextView(this).apply {
            text = "OFF"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setPadding(dp(11), dp(5), dp(11), dp(5))
        }
        header.addView(logoIv)
        header.addView(brandCol)
        header.addView(tvStatusPill)
        col.addView(header)

        // 1. Daemon Control Card
        val daemonCard = makeCard()
        val masterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val masterTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        masterTextCol.addView(makeSectionLabel("LOCAL PASEO DAEMON"))
        tvDaemonDetail = TextView(this).apply {
            text = "Starting on 127.0.0.1:6767…"
            textSize = 15f
            setTextColor(COLOR_WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, dp(4), 0, 0)
        }
        tvDaemonMeta = TextView(this).apply {
            text = "127.0.0.1:6767 · No password required"
            textSize = 12f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(2), 0, 0)
        }
        masterTextCol.addView(tvDaemonDetail)
        masterTextCol.addView(tvDaemonMeta)

        swDaemonMaster = makeMonochromeSwitch { checked ->
            if (!syncingControls) {
                val svc = PaseoDaemonService.instance
                if (svc != null) {
                    svc.setDaemonEnabled(checked)
                } else {
                    PaseollySettingsStore(this).setDaemonEnabled(checked)
                    if (checked) {
                        PaseoDaemonService.ensureStarted(this, PaseoDaemonService.ACTION_START_DAEMON)
                    }
                }
            }
        }
        masterRow.addView(masterTextCol)
        masterRow.addView(swDaemonMaster)
        daemonCard.addView(masterRow)

        val primaryBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 14)
        }
        primaryBtns.addView(
            makePrimaryWhiteButton("Open Paseo") { openPaseoApp() },
            weightLp(1.1f, right = 8),
        )
        primaryBtns.addView(
            makeSecondaryButton("Copy 127.0.0.1:6767") {
                copyText("Paseo Address", LocalPaseoDaemonManager.LISTEN_ADDR)
                toast("Copied ${LocalPaseoDaemonManager.LISTEN_ADDR}")
            },
            weightLp(1f),
        )
        daemonCard.addView(primaryBtns)

        // Host Name row (renames Paseo daemon itself!)
        daemonCard.addView(makeFieldLabel("HOST NAME (SYNCED TO PASEO APP)"), marginLp(top = 14))
        val hostRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = marginLp(top = 5)
        }
        etHostName = makeEditText("Local", password = false).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    applyHostName()
                    true
                } else {
                    false
                }
            }
        }
        hostRow.addView(etHostName)
        hostRow.addView(
            makeSecondaryButton("Rename") { applyHostName() }.apply {
                minWidth = dp(82)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            },
        )
        daemonCard.addView(hostRow)

        // Optional Password Box (empty by default = no password) with trailing Copy Symbol
        daemonCard.addView(makeFieldLabel("OPTIONAL PASSWORD (EMPTY = NO PASSWORD)"), marginLp(top = 12))
        val pwRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = marginLp(top = 5)
        }
        val pwBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = makeRoundedRect(COLOR_INPUT, COLOR_BORDER, 12)
            setPadding(dp(12), dp(2), dp(4), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        etPassword = EditText(this).apply {
            hint = "Leave blank for no password"
            setTextColor(COLOR_WHITE)
            setHintTextColor(COLOR_DIM)
            textSize = 13.5f
            isSingleLine = true
            background = null
            setPadding(0, dp(9), dp(6), dp(9))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    applyPassword()
                    true
                } else {
                    false
                }
            }
        }
        val copyIcon = CopySymbolView(this).apply {
            contentDescription = "Copy password"
            background = makeRippleSurface(Color.TRANSPARENT, Color.TRANSPARENT, 8, COLOR_RIPPLE)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                val pw = etPassword.text?.toString().orEmpty()
                if (pw.isEmpty()) {
                    toast("Password box is empty (no password required)")
                } else {
                    copyText("Paseolly Password", pw)
                    toast("Copied password")
                }
            }
            attachPressScale(this)
        }
        pwBox.addView(etPassword)
        pwBox.addView(copyIcon)
        pwRow.addView(pwBox)
        pwRow.addView(
            makeSecondaryButton("Save") { applyPassword() }.apply {
                minWidth = dp(72)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            },
        )
        daemonCard.addView(pwRow)

        val (relayRow, relaySw) = makeSwitchRow("Enable Paseo Relay (remote pairing link)") { checked ->
            if (!syncingControls) {
                PaseoDaemonService.instance?.setRelayEnabled(checked)
            }
        }
        swRelay = relaySw
        daemonCard.addView(relayRow, marginLp(top = 10))

        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 8)
        }
        btnPairingLink = makeSecondaryButton("Pairing Link") {
            if (!latestState.settings.relayEnabled) {
                toast("Turn on Enable Paseo Relay first")
            } else {
                toast("Generating Paseo Relay link…")
                PaseoDaemonService.instance?.fetchPairingLink { url, err ->
                    if (url.isNotBlank()) {
                        copyText("Paseo Pairing Link", url)
                        toast("Copied Paseo pairing link")
                    } else {
                        toast(err ?: "Daemon still starting — retry in a moment")
                    }
                }
            }
        }
        utilRow.addView(btnPairingLink, weightLp(1.25f, right = 6))
        utilRow.addView(
            makeSecondaryButton("Restart") {
                PaseoDaemonService.instance?.restartDaemon()
                toast("Restarting Paseo daemon…")
            },
            weightLp(0.95f, right = 6),
        )
        utilRow.addView(
            makeSecondaryButton("Logs") { showLogsDialog() },
            weightLp(0.8f),
        )
        daemonCard.addView(utilRow)
        col.addView(daemonCard)

        // 2. Control Center Quick Settings Tile Card (RedEye-style)
        val qsCard = makeCard(topMarginDp = 12)
        val qsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val qsTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        qsTextCol.addView(makeSectionLabel("CONTROL CENTER SWITCH"))
        qsTextCol.addView(
            TextView(this).apply {
                text = "Add the Paseolly Quick Settings tile to toggle the daemon ON / OFF straight from your shade."
                textSize = 12f
                setTextColor(COLOR_MUTED)
                setPadding(0, dp(4), 0, 0)
            },
        )
        val btnAddTile = makePrimaryWhiteButton("Add Tile") {
            requestAddControlCenterTile()
        }.apply {
            minWidth = dp(92)
            setPadding(dp(14), dp(9), dp(14), dp(9))
        }
        qsRow.addView(qsTextCol)
        qsRow.addView(btnAddTile)
        qsCard.addView(qsRow)
        col.addView(qsCard)

        // 3. Background Keep-Alive & Permissions Card
        val keepCard = makeCard(topMarginDp = 12)
        keepCard.addView(makeSectionLabel("BACKGROUND KEEP-ALIVE"))
        keepCard.addView(
            TextView(this).apply {
                text = "Keeps your persistent notification and local daemon alive across lock screen & OEM standby."
                textSize = 12f
                setTextColor(COLOR_MUTED)
                setPadding(0, dp(4), 0, dp(10))
            },
        )
        val permRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        btnBattery = makeSecondaryButton("Battery") { requestIgnoreBatteryOptimizations() }
        btnAutostart = makeSecondaryButton("Autostart") { openAutostartSettings() }
        btnNotifs = makeSecondaryButton("Notifs") { openNotificationSettings() }
        permRow.addView(btnBattery, weightLp(1f, right = 6))
        permRow.addView(btnAutostart, weightLp(1f, right = 6))
        permRow.addView(btnNotifs, weightLp(1f))
        keepCard.addView(permRow)

        val (bootRow, bootSw) = makeSwitchRow("Start daemon automatically on boot") { checked ->
            if (!syncingControls) {
                PaseoDaemonService.instance?.setStartOnBoot(checked)
            }
        }
        swStartOnBoot = bootSw
        keepCard.addView(bootRow, marginLp(top = 8))
        col.addView(keepCard)

        // 4. Providers (Auto-Installed on Open) & 2-Tier Hybrid Auto-Updater Card
        val updCard = makeCard(topMarginDp = 12)
        updCard.addView(makeSectionLabel("PROVIDERS & 2-TIER AUTO-UPDATER"))
        tvUpdaterSummary = TextView(this).apply {
            text = "Core daemon pre-installed; all 6 AI providers auto-install & update on-phone."
            textSize = 12f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(5), 0, dp(10))
        }
        updCard.addView(tvUpdaterSummary)

        providersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        updCard.addView(providersContainer)

        val updBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 12)
        }
        btnCheckUpdates = makeSecondaryButton("Check Updates") {
            PaseoDaemonService.instance?.checkForUpdates { res ->
                toast(res.summary)
            }
        }
        btnApplyUpdate = makePrimaryWhiteButton("Update Now") {
            onApplyUpdateClicked()
        }.apply {
            visibility = View.GONE
        }
        updBtns.addView(btnCheckUpdates, weightLp(1f))
        updBtns.addView(btnApplyUpdate, weightLp(1.2f, left = 8))
        updCard.addView(updBtns)
        col.addView(updCard)

        col.addView(
            TextView(this).apply {
                text = "In Paseo app → Add Host → Direct → 127.0.0.1:6767 · MIT Open Source (iolmoapp/paseolly)"
                textSize = 11f
                setTextColor(COLOR_DIM)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(14), dp(8), 0)
            },
        )

        scroll.addView(col)
        return scroll
    }

    private fun render(st: PaseollyUiState) {
        syncingControls = true
        try {
            val d = st.daemonStatus
            val online = d.state == LocalDaemonState.RUNNING
            val active = st.settings.daemonEnabled

            tvStatusPill.text = when {
                online -> "ONLINE"
                active && d.state == LocalDaemonState.EXTRACTING -> "UNPACK"
                active -> "STARTING"
                else -> "OFF"
            }
            tvStatusPill.setTextColor(if (online) COLOR_BG else COLOR_MUTED)
            tvStatusPill.background = makeRoundedRect(
                fillColor = if (online) COLOR_WHITE else COLOR_SURFACE,
                strokeColor = if (online) COLOR_WHITE else COLOR_BORDER_STRONG,
                radiusDp = 99,
            )

            swDaemonMaster.isChecked = active
            tvDaemonDetail.text = when (d.state) {
                LocalDaemonState.RUNNING -> "Running · ${d.hostName}"
                LocalDaemonState.EXTRACTING -> d.detail
                LocalDaemonState.STARTING -> d.detail
                LocalDaemonState.ERROR -> d.detail
                LocalDaemonState.STOPPED -> if (active) "Starting…" else "Stopped"
            }
            tvDaemonMeta.text = buildString {
                append(d.listenAddress)
                append(if (st.settings.password.isBlank()) " · No password required" else " · Password protected")
                if (st.settings.relayEnabled) append(" · Relay ON")
            }

            if (!etHostName.hasFocus() && etHostName.text.toString() != st.settings.hostName) {
                etHostName.setText(st.settings.hostName)
            }
            if (!etPassword.hasFocus() && etPassword.text.toString() != st.settings.password) {
                etPassword.setText(st.settings.password)
            }

            swRelay.isChecked = st.settings.relayEnabled
            btnPairingLink.alpha = if (st.settings.relayEnabled) 1f else 0.45f
            swStartOnBoot.isChecked = st.settings.startOnBoot

            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val batteryOk = runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(st.batteryUnrestricted)
            val autostartOk = st.settings.autostartConfigured
            val notifOk = NotificationManagerCompat.from(this).areNotificationsEnabled()
            styleStatusButton(btnBattery, "Battery", active = batteryOk)
            styleStatusButton(btnAutostart, "Autostart", active = autostartOk)
            styleStatusButton(btnNotifs, "Notifs", active = notifOk)

            // 2-Tier Hybrid Updater & On-Phone Auto-Installer UI
            val u = st.updateState
            tvUpdaterSummary.text = u.summary
            tvUpdaterSummary.setTextColor(if (u.error.isNotBlank()) COLOR_WHITE else COLOR_MUTED)
            btnCheckUpdates.text = if (u.checking) "Checking…" else "Check Updates"
            btnCheckUpdates.isEnabled = !u.checking && !u.updating

            when {
                u.updating -> {
                    btnApplyUpdate.visibility = View.VISIBLE
                    btnApplyUpdate.isEnabled = false
                    btnApplyUpdate.text = if (u.progressPercent >= 0) "Installing ${u.progressPercent}%" else "Installing…"
                }
                u.actionKind == UpdateActionKind.APK_UPDATE_REQUIRED -> {
                    btnApplyUpdate.visibility = View.VISIBLE
                    btnApplyUpdate.isEnabled = true
                    btnApplyUpdate.text = "Install ${u.latestReleaseTag}"
                }
                u.actionKind == UpdateActionKind.INSTALL_MISSING_PROVIDERS -> {
                    btnApplyUpdate.visibility = View.VISIBLE
                    btnApplyUpdate.isEnabled = true
                    btnApplyUpdate.text = "Install (${u.missingProviderIds.size})"
                }
                u.actionKind == UpdateActionKind.ON_PHONE_UPDATE -> {
                    btnApplyUpdate.visibility = View.VISIBLE
                    btnApplyUpdate.isEnabled = true
                    btnApplyUpdate.text = "Update (${u.onPhoneOutdatedIds.size})"
                }
                else -> {
                    btnApplyUpdate.visibility = View.GONE
                }
            }

            rebuildProviderRows(u.providers)
        } finally {
            syncingControls = false
        }
    }

    private fun rebuildProviderRows(providers: List<ProviderVersionInfo>) {
        providersContainer.removeAllViews()
        for (p in providers) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), dp(8), dp(11), dp(8))
                background = makeRoundedRect(COLOR_INPUT, COLOR_BORDER, 10)
                layoutParams = marginLp(top = 6)
            }
            val leftCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            leftCol.addView(
                TextView(this).apply {
                    text = p.label
                    textSize = 13f
                    setTextColor(COLOR_WHITE)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            val verText = when {
                p.installing && p.detail.isNotBlank() -> p.detail
                p.installing -> "Installing…"
                !p.installed -> "Auto-installs on phone"
                else -> buildString {
                    append(p.installedVersion)
                    if (p.hasUpdate) append(" → ${p.latestVersion}")
                }
            }
            leftCol.addView(
                TextView(this).apply {
                    text = verText
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(if (p.hasUpdate || p.installing) COLOR_WHITE else COLOR_MUTED)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            val highlight = p.hasUpdate || p.installing
            val badgeLabel = when {
                p.installing -> "INSTALLING"
                !p.installed -> "PENDING"
                p.hasUpdate -> "UPDATE"
                p.tier == UpdateTier.CORE_APK -> "CORE · APK"
                else -> "ON-PHONE"
            }
            val tierBadge = TextView(this).apply {
                text = badgeLabel
                textSize = 9.5f
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.06f
                setTextColor(if (highlight) COLOR_BG else COLOR_MUTED)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = makeRoundedRect(
                    fillColor = if (highlight) COLOR_WHITE else COLOR_SURFACE,
                    strokeColor = if (highlight) COLOR_WHITE else COLOR_BORDER_STRONG,
                    radiusDp = 99,
                )
            }
            row.addView(leftCol)
            row.addView(tierBadge)
            providersContainer.addView(row)
        }
    }

    private fun onApplyUpdateClicked() {
        val u = latestState.updateState
        when (u.actionKind) {
            UpdateActionKind.INSTALL_MISSING_PROVIDERS -> {
                toast("Installing missing AI providers on-phone…")
                PaseoDaemonService.instance?.installMissingProviders { _, msg -> toast(msg) }
            }
            UpdateActionKind.ON_PHONE_UPDATE -> {
                toast("Updating providers on-phone (no APK needed)…")
                PaseoDaemonService.instance?.runOnPhoneProvidersUpdate { _, msg -> toast(msg) }
            }
            UpdateActionKind.APK_UPDATE_REQUIRED -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                    toast("Allow Install Unknown Apps for Paseolly, then tap Install again")
                    runCatching {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                                data = Uri.parse("package:$packageName")
                            },
                        )
                    }
                    return
                }
                PaseoDaemonService.instance?.downloadAndPrepareApkInstall { intent, err ->
                    if (intent != null) {
                        runCatching { startActivity(intent) }
                            .onFailure { toast("Could not open installer: ${it.message}") }
                    } else {
                        toast(err ?: "Download failed")
                    }
                }
            }
            else -> Unit
        }
    }

    private fun applyHostName() {
        val name = etHostName.text?.toString()?.trim().orEmpty().ifBlank { PaseollySettingsStore.DEFAULT_HOST_NAME }
        etHostName.clearFocus()
        PaseoDaemonService.instance?.setHostName(name)
        toast("Renamed host to $name — restarting daemon…")
    }

    private fun applyPassword() {
        val pw = etPassword.text?.toString()?.trim().orEmpty()
        etPassword.clearFocus()
        PaseoDaemonService.instance?.setPassword(pw)
        toast(if (pw.isEmpty()) "Password cleared — no password required" else "Password saved — restarting daemon…")
    }

    private fun openPaseoApp() {
        for (pkg in listOf("sh.paseo", "sh.paseo.app")) {
            val launch = packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
                return
            }
        }
        val openedByScheme = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("paseo://")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
        if (!openedByScheme) {
            copyText("Paseo Address", LocalPaseoDaemonManager.LISTEN_ADDR)
            toast("Paseo app not installed — copied ${LocalPaseoDaemonManager.LISTEN_ADDR}")
        }
    }

    private fun requestAddControlCenterTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sbm = getSystemService(StatusBarManager::class.java)
            if (sbm != null) {
                runCatching {
                    sbm.requestAddTileService(
                        ComponentName(this, PaseoDaemonTileService::class.java),
                        getString(R.string.qs_tile_label),
                        Icon.createWithResource(this, R.drawable.ic_qs_paseolly),
                        mainExecutor,
                    ) { resultCode ->
                        val msg = when (resultCode) {
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "Added Paseolly tile to Control Center"
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "Paseolly tile is already in Control Center"
                            else -> "Pull down Control Center → Edit → drag Paseolly tile"
                        }
                        toast(msg)
                    }
                    return
                }
            }
        }
        toast("Pull down Control Center → Edit tiles → add Paseolly")
    }

    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    },
                )
            }.onFailure { openAppDetails() }
        } else {
            toast("Battery optimization already unrestricted")
        }
    }

    private fun openAutostartSettings() {
        val candidates = listOf(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName("com.miui.securitycenter", "com.miui.powercenter.PowerSettings"),
        )
        for (comp in candidates) {
            val ok = runCatching {
                startActivity(Intent().setComponent(comp))
                true
            }.getOrDefault(false)
            if (ok) {
                PaseoDaemonService.instance?.markAutostartConfigured(true)
                toast("Enable Background Autostart for Paseolly")
                return
            }
        }
        openAppDetails()
        PaseoDaemonService.instance?.markAutostartConfigured(true)
    }

    private fun openNotificationSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                },
            )
        }.onFailure { openAppDetails() }
    }

    private fun openAppDetails() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                },
            )
        }
    }

    private fun showLogsDialog() {
        val logs = latestState.daemonStatus.recentLogs
        val text = if (logs.isEmpty()) "No daemon logs yet." else logs.joinToString("\n")
        val tv = TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(COLOR_WHITE)
            typeface = Typeface.MONOSPACE
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Paseolly Daemon Logs")
            .setView(scroll)
            .setNeutralButton("Copy") { _, _ ->
                copyText("Paseolly Logs", text)
                toast("Copied daemon logs")
            }
            .setPositiveButton("Close", null)
            .show()
    }

    // --- B&W Swiss Monochrome Component Builders ---

    private fun makeCard(topMarginDp: Int = 0): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(15), dp(16), dp(16))
        background = makeRoundedRect(COLOR_CARD, COLOR_BORDER, 18)
        layoutParams = marginLp(top = topMarginDp)
    }

    private fun makeSectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 10.5f
        setTextColor(COLOR_MUTED)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        letterSpacing = 0.11f
    }

    private fun makeFieldLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 10f
        setTextColor(COLOR_DIM)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.08f
    }

    private fun makeEditText(hint: String, password: Boolean): EditText = EditText(this).apply {
        this.hint = hint
        setTextColor(COLOR_WHITE)
        setHintTextColor(COLOR_DIM)
        textSize = 13.5f
        isSingleLine = true
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = makeRoundedRect(COLOR_INPUT, COLOR_BORDER, 12)
        inputType = if (password) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT
        }
    }

    private fun makePrimaryWhiteButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13.5f
        setTextColor(COLOR_BG)
        typeface = Typeface.DEFAULT_BOLD
        minHeight = dp(42)
        minimumHeight = dp(42)
        stateListAnimator = null
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = makeRippleSurface(COLOR_WHITE, COLOR_WHITE, 12, COLOR_RIPPLE_DARK)
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onClick()
        }
        attachPressScale(this)
    }

    private fun makeSecondaryButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        setTextColor(COLOR_WHITE)
        typeface = Typeface.DEFAULT_BOLD
        minHeight = dp(42)
        minimumHeight = dp(42)
        stateListAnimator = null
        setPadding(dp(10), dp(10), dp(10), dp(10))
        background = makeRippleSurface(COLOR_SURFACE, COLOR_BORDER_STRONG, 12, COLOR_RIPPLE)
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onClick()
        }
        attachPressScale(this)
    }

    private fun styleStatusButton(btn: Button, label: String, active: Boolean) {
        btn.text = if (active) "✓ $label" else label
        btn.setTextColor(if (active) COLOR_BG else COLOR_WHITE)
        btn.background = if (active) {
            makeRippleSurface(COLOR_WHITE, COLOR_WHITE, 12, COLOR_RIPPLE_DARK)
        } else {
            makeRippleSurface(COLOR_SURFACE, COLOR_BORDER_STRONG, 12, COLOR_RIPPLE)
        }
    }

    private fun makeSwitchRow(label: String, onToggle: (Boolean) -> Unit): Pair<LinearLayout, Switch> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(2))
        }
        row.addView(
            TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(COLOR_TEXT_SOFT)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            },
        )
        val sw = makeMonochromeSwitch(onToggle)
        row.addView(sw)
        return row to sw
    }

    private fun makeMonochromeSwitch(onToggle: (Boolean) -> Unit): Switch = Switch(this).apply {
        thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(COLOR_BG, COLOR_MUTED),
        )
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(COLOR_WHITE, COLOR_BORDER_STRONG),
        )
        setOnCheckedChangeListener { _, checked ->
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onToggle(checked)
        }
    }

    private fun makeRoundedRect(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != Color.TRANSPARENT) setStroke(dp(1), strokeColor)
        }

    private fun makeRippleSurface(fillColor: Int, strokeColor: Int, radiusDp: Int, rippleColor: Int): RippleDrawable {
        val content = makeRoundedRect(fillColor, strokeColor, radiusDp)
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(radiusDp).toFloat()
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    private fun attachPressScale(view: View) {
        view.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(75).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
            }
            false
        }
    }

    private fun marginLp(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }

    private fun weightLp(weight: Float, left: Int = 0, right: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
            marginStart = dp(left)
            marginEnd = dp(right)
        }

    private fun copyText(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** Crisp monochrome 2-sheet copy icon inside password box. */
    private class CopySymbolView(context: Context) : View(context) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = COLOR_INPUT
        }
        private val backRect = RectF()
        private val frontRect = RectF()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            strokePaint.strokeWidth = 1.6f * d
            val cx = width / 2f
            val cy = height / 2f
            val w = 9.5f * d
            val h = 11.5f * d
            val s = 3.2f * d
            val r = 2f * d
            backRect.set(cx - w / 2f - s / 2f, cy - h / 2f - s / 2f, cx + w / 2f - s / 2f, cy + h / 2f - s / 2f)
            frontRect.set(cx - w / 2f + s / 2f, cy - h / 2f + s / 2f, cx + w / 2f + s / 2f, cy + h / 2f + s / 2f)
            strokePaint.color = COLOR_MUTED
            canvas.drawRoundRect(backRect, r, r, strokePaint)
            canvas.drawRoundRect(frontRect, r, r, fillPaint)
            strokePaint.color = COLOR_WHITE
            canvas.drawRoundRect(frontRect, r, r, strokePaint)
        }
    }

    companion object {
        private val COLOR_BG = Color.parseColor("#000000")
        private val COLOR_CARD = Color.parseColor("#0D0D0D")
        private val COLOR_SURFACE = Color.parseColor("#171717")
        private val COLOR_INPUT = Color.parseColor("#070707")
        private val COLOR_BORDER = Color.parseColor("#242424")
        private val COLOR_BORDER_STRONG = Color.parseColor("#383838")
        private val COLOR_WHITE = Color.parseColor("#FFFFFF")
        private val COLOR_TEXT_SOFT = Color.parseColor("#E5E5E5")
        private val COLOR_MUTED = Color.parseColor("#9E9E9E")
        private val COLOR_DIM = Color.parseColor("#6E6E6E")
        private val COLOR_RIPPLE = Color.parseColor("#33FFFFFF")
        private val COLOR_RIPPLE_DARK = Color.parseColor("#33000000")
    }
}
