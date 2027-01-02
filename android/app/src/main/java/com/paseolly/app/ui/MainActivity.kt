package com.paseolly.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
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
import android.graphics.drawable.ColorDrawable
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
import android.view.Window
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
import com.paseolly.app.accessibility.ComputerlyAccessibilityService
import com.paseolly.app.config.PaseollySettingsStore
import com.paseolly.app.daemon.AccessSnapshot
import com.paseolly.app.daemon.CreatedInviteResult
import com.paseolly.app.daemon.LocalDaemonState
import com.paseolly.app.daemon.LocalPaseoDaemonManager
import com.paseolly.app.service.PaseoDaemonService
import com.paseolly.app.service.PaseoDaemonTileService
import com.paseolly.app.service.PaseollyUiState
import com.paseolly.app.updater.PluginVersionInfo
import com.paseolly.app.updater.ProviderVersionInfo
import com.paseolly.app.updater.UpdateActionKind
import com.paseolly.app.updater.UpdateTier
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * Paseo-native dark charcoal Host & Devices UI for Paseolly (on-phone Paseo daemon).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvHostTitle: TextView
    private lateinit var tvStatusPill: TextView
    private lateinit var swDaemonMaster: PaseoToggleView

    private lateinit var tvBannerTitle: TextView
    private lateinit var tvBannerSub: TextView

    private lateinit var tvHostPasswordState: TextView
    private lateinit var swAccessControl: PaseoToggleView

    private lateinit var tvOwnerName: TextView
    private lateinit var tvOwnerCount: TextView
    private lateinit var ownerDevicesContainer: LinearLayout
    private lateinit var otherAccountsContainer: LinearLayout

    private lateinit var tvLocalActivePill: TextView
    private lateinit var tvRelaySubtitle: TextView
    private lateinit var swRelay: PaseoToggleView

    private lateinit var tvAppearanceNameVal: TextView
    private lateinit var tvDaemonRowSub: TextView

    private lateinit var btnBattery: Button
    private lateinit var btnAutostart: Button
    private lateinit var btnNotifs: Button
    private lateinit var swStartOnBoot: PaseoToggleView

    private lateinit var tvLocalVoicePill: TextView
    private lateinit var tvLocalVoiceSub: TextView
    private lateinit var btnLocalVoiceAction: TextView

    private lateinit var tvComputerlyPill: TextView
    private lateinit var tvComputerlySub: TextView
    private lateinit var btnComputerlyAction: TextView

    private lateinit var tvUpdaterSummary: TextView
    private lateinit var btnCheckUpdates: Button
    private lateinit var btnApplyUpdate: Button
    private lateinit var providersContainer: LinearLayout

    private lateinit var tvPluginsSummary: TextView
    private lateinit var btnCheckPluginUpdates: Button
    private lateinit var btnApplyPluginUpdates: Button
    private lateinit var pluginsContainer: LinearLayout

    private var syncingControls = false
    private var latestState = PaseollyUiState()

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        render(latestState)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = COLOR_BG
        window.navigationBarColor = COLOR_BG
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
        isForeground = true
        if (PaseoDaemonService.instance == null) {
            val settings = PaseollySettingsStore(this).load()
            if (settings.daemonEnabled) {
                PaseoDaemonService.ensureStarted(this, PaseoDaemonService.ACTION_ENSURE_SERVICE)
            } else {
                runCatching { startService(Intent(this, PaseoDaemonService::class.java)) }
            }
        } else {
            PaseoDaemonService.instance?.onUiVisibilityChanged(foreground = true)
        }
        PaseoDaemonService.instance?.refreshBatteryStatus()
        PaseoDaemonService.instance?.refreshAccessSnapshot()
        PaseoDaemonService.instance?.refreshInstalledPlugins()
        latestState = PaseoDaemonService.state.value
        render(latestState)
    }

    override fun onPause() {
        isForeground = false
        PaseoDaemonService.instance?.onUiVisibilityChanged(foreground = false)
        super.onPause()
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
            setPadding(dp(16), dp(14), dp(16), dp(32))
        }

        // ==================== Top Paseo Host Header ====================
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(14))
        }
        val logoIv = ImageView(this).apply {
            setImageResource(R.drawable.ic_paseolly_logo)
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = makeRoundedRect(COLOR_CARD, COLOR_BORDER, 10)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(11) }
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvHostTitle = TextView(this).apply {
            text = PaseollySettingsStore.DEFAULT_HOST_NAME
            textSize = 21f
            setTextColor(COLOR_WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvStatusPill = TextView(this).apply {
            text = "Active"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) }
        }
        titleLine.addView(tvHostTitle)
        titleLine.addView(tvStatusPill)
        titleCol.addView(titleLine)
        titleCol.addView(
            TextView(this).apply {
                text = "Paseolly host · v${BuildConfig.VERSION_NAME}"
                textSize = 12f
                setTextColor(COLOR_MUTED)
                setPadding(0, dp(1), 0, 0)
            },
        )

        val btnOpenPaseo = makeSmallPillButton("Open Paseo", primary = true) { openPaseoApp() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
        }
        swDaemonMaster = makePaseoSwitch { checked ->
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
        header.addView(logoIv)
        header.addView(titleCol)
        header.addView(btnOpenPaseo)
        header.addView(swDaemonMaster)
        col.addView(header)

        // ==================== Access Status Banner (Matches Paseo Devices top card) ====================
        val bannerCard = makeCard(paddingV = 14)
        val bannerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bannerRow.addView(
            LockGlyphView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) }
            },
        )
        val bannerTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvBannerTitle = TextView(this).apply {
            text = "Host password or invite required"
            textSize = 14.5f
            setTextColor(COLOR_WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        tvBannerSub = TextView(this).apply {
            text = "Anyone with either can connect"
            textSize = 12.5f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(2), 0, 0)
        }
        bannerTextCol.addView(tvBannerTitle)
        bannerTextCol.addView(tvBannerSub)
        bannerRow.addView(bannerTextCol)
        bannerCard.addView(bannerRow)
        col.addView(bannerCard)

        // ==================== Section: Access ====================
        col.addView(makeSectionTitle("Access", topDp = 18))
        val accessCard = makeGroupedCard()

        // Row 1: Host password | On >
        val pwRow = makeInteractiveRow { showHostPasswordDialog() }
        pwRow.addView(
            TextView(this).apply {
                text = "Host password"
                textSize = 14.5f
                setTextColor(COLOR_WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        tvHostPasswordState = TextView(this).apply {
            text = "Off"
            textSize = 14f
            setTextColor(COLOR_MUTED)
            setPadding(0, 0, dp(6), 0)
        }
        pwRow.addView(tvHostPasswordState)
        pwRow.addView(makeChevron())
        accessCard.addView(pwRow)
        accessCard.addView(makeDivider())

        // Row 2: Access control | Toggle
        val acRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(13), dp(14), dp(13))
        }
        val acTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        }
        acTextCol.addView(
            TextView(this).apply {
                text = "Access control"
                textSize = 14.5f
                setTextColor(COLOR_WHITE)
            },
        )
        acTextCol.addView(
            TextView(this).apply {
                text = "Invite accounts to this host"
                textSize = 12.5f
                setTextColor(COLOR_MUTED)
                setPadding(0, dp(2), 0, 0)
            },
        )
        swAccessControl = makePaseoSwitch { checked ->
            if (!syncingControls) {
                PaseoDaemonService.instance?.setAccessControlEnabled(checked) { ok, err ->
                    if (!ok && !err.isNullOrBlank()) toast(err)
                }
            }
        }
        acRow.addView(acTextCol)
        acRow.addView(swAccessControl)
        accessCard.addView(acRow)
        col.addView(accessCard)

        // ==================== Section: Your account ====================
        col.addView(makeSectionTitle("Your account", topDp = 18))
        val accountCard = makeGroupedCard()

        val ownerHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(13), dp(16), dp(13))
        }
        ownerHead.addView(
            TextView(this).apply {
                text = "O"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(COLOR_WHITE)
                gravity = Gravity.CENTER
                background = makeRoundedRect(COLOR_SURFACE_HOVER, COLOR_BORDER_STRONG, 99)
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(10) }
            },
        )
        tvOwnerName = TextView(this).apply {
            text = "Owner"
            textSize = 14.5f
            setTextColor(COLOR_WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val ownerRoleBadge = TextView(this).apply {
            text = "Owner"
            textSize = 11.5f
            setTextColor(COLOR_MUTED)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = makeRoundedRect(COLOR_SURFACE, COLOR_BORDER, 99)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) }
        }
        tvOwnerCount = TextView(this).apply {
            text = "0 devices"
            textSize = 13f
            setTextColor(COLOR_MUTED)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        ownerHead.addView(tvOwnerName)
        ownerHead.addView(ownerRoleBadge)
        ownerHead.addView(tvOwnerCount)
        accountCard.addView(ownerHead)

        ownerDevicesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        accountCard.addView(ownerDevicesContainer)

        accountCard.addView(makeDivider())
        val connectDevRow = makeInteractiveRow { onConnectAnotherDeviceClicked() }
        connectDevRow.addView(
            TextView(this).apply {
                text = "+"
                textSize = 18f
                setTextColor(COLOR_MUTED)
                setPadding(dp(2), 0, dp(12), 0)
            },
        )
        connectDevRow.addView(
            TextView(this).apply {
                text = "Connect another device"
                textSize = 14.5f
                setTextColor(COLOR_MUTED)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        accountCard.addView(connectDevRow)
        col.addView(accountCard)

        // ==================== Section: Accounts ====================
        col.addView(makeSectionTitle("Accounts", topDp = 18))
        val accountsCard = makeGroupedCard()
        otherAccountsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        accountsCard.addView(otherAccountsContainer)
        val inviteAccRow = makeInteractiveRow { showInviteAccountDialog() }
        inviteAccRow.addView(
            TextView(this).apply {
                text = "+"
                textSize = 18f
                setTextColor(COLOR_MUTED)
                setPadding(dp(2), 0, dp(12), 0)
            },
        )
        inviteAccRow.addView(
            TextView(this).apply {
                text = "Invite account"
                textSize = 14.5f
                setTextColor(COLOR_MUTED)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        accountsCard.addView(inviteAccRow)
        col.addView(accountsCard)

        // ==================== Section: Ways to connect ====================
        col.addView(makeSectionTitle("Ways to connect", topDp = 18))
        val waysCard = makeGroupedCard()

        // Row 1: Local (Direct)
        val localRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(13), dp(14), dp(13))
        }
        val localCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        val localHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        localHead.addView(
            TextView(this).apply {
                text = "Local (Direct)"
                textSize = 14.5f
                setTextColor(COLOR_WHITE)
            },
        )
        tvLocalActivePill = TextView(this).apply {
            text = "Active"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) }
        }
        localHead.addView(tvLocalActivePill)
        localCol.addView(localHead)
        localCol.addView(
            TextView(this).apply {
                text = LocalPaseoDaemonManager.LISTEN_ADDR
                textSize = 12.5f
                typeface = Typeface.MONOSPACE
                setTextColor(COLOR_MUTED)
                setPadding(0, dp(2), 0, 0)
            },
        )
        localRow.addView(localCol)
        localRow.addView(
            makeSmallPillButton("Copy") {
                copyText("Paseo Address", LocalPaseoDaemonManager.LISTEN_ADDR)
                toast("Copied ${LocalPaseoDaemonManager.LISTEN_ADDR}")
            },
        )
        waysCard.addView(localRow)
        waysCard.addView(makeDivider())

        // Row 2: Relay
        val relayRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(13), dp(14), dp(13))
        }
        val relayCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        relayCol.addView(
            TextView(this).apply {
                text = "Relay"
                textSize = 14.5f
                setTextColor(COLOR_WHITE)
            },
        )
        tvRelaySubtitle = TextView(this).apply {
            text = "Off"
            textSize = 12.5f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(2), 0, 0)
        }
        relayCol.addView(tvRelaySubtitle)
        val btnCopyHostOffer = makeSmallPillButton("Pairing Link") {
            val enabling = !latestState.settings.relayEnabled
            toast(if (enabling) "Enabling Relay & generating link…" else "Generating host pairing link…")
            PaseoDaemonService.instance?.fetchPairingLink { url, err ->
                if (url.isNotBlank()) {
                    copyText("Paseo Pairing Link", url)
                    toast("Copied host pairing link (use Connect another device for an invite)")
                } else {
                    toast(err ?: "Could not generate pairing link")
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
        }
        swRelay = makePaseoSwitch { checked ->
            if (!syncingControls) {
                PaseoDaemonService.instance?.setRelayEnabled(checked)
            }
        }
        relayRow.addView(relayCol)
        relayRow.addView(btnCopyHostOffer)
        relayRow.addView(swRelay)
        waysCard.addView(relayRow)
        col.addView(waysCard)

        // ==================== Section: Appearance & Daemon ====================
        col.addView(makeSectionTitle("Appearance", topDp = 18))
        val appearanceCard = makeGroupedCard()

        // Row 1: Name | POCO F7 ✎
        val nameRow = makeInteractiveRow { showRenameHostDialog() }
        nameRow.addView(
            TextView(this).apply {
                text = "Name"
                textSize = 14.5f
                setTextColor(COLOR_WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        tvAppearanceNameVal = TextView(this).apply {
            text = PaseollySettingsStore.DEFAULT_HOST_NAME
            textSize = 14f
            setTextColor(COLOR_MUTED)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, dp(6), 0)
        }
        nameRow.addView(tvAppearanceNameVal)
        nameRow.addView(
            TextView(this).apply {
                text = "✎"
                textSize = 14f
                setTextColor(COLOR_MUTED)
            },
        )
        appearanceCard.addView(nameRow)
        appearanceCard.addView(makeDivider())

        // Row 2: Daemon | Restart + Logs
        val daemonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(14), dp(12))
        }
        val daemonCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        daemonCol.addView(
            TextView(this).apply {
                text = "Daemon"
                textSize = 14.5f
                setTextColor(COLOR_WHITE)
            },
        )
        tvDaemonRowSub = TextView(this).apply {
            text = "Starting…"
            textSize = 12.5f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(2), 0, 0)
        }
        daemonCol.addView(tvDaemonRowSub)
        daemonRow.addView(daemonCol)
        daemonRow.addView(
            makeSmallPillButton("Restart") {
                PaseoDaemonService.instance?.restartDaemon()
                toast("Restarting Paseo daemon…")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
            },
        )
        daemonRow.addView(makeSmallPillButton("Logs") { showLogsDialog() })
        appearanceCard.addView(daemonRow)
        appearanceCard.addView(makeDivider())

        // Row 3: Control Center | Add Tile
        val qsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(14), dp(12))
        }
        val qsCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        qsCol.addView(
            TextView(this).apply {
                text = "Control Center"
                textSize = 14.5f
                setTextColor(COLOR_WHITE)
            },
        )
        qsCol.addView(
            TextView(this).apply {
                text = "Quick Settings toggle tile"
                textSize = 12.5f
                setTextColor(COLOR_MUTED)
                setPadding(0, dp(2), 0, 0)
            },
        )
        qsRow.addView(qsCol)
        qsRow.addView(makeSmallPillButton("Add Tile") { requestAddControlCenterTile() })
        appearanceCard.addView(qsRow)
        col.addView(appearanceCard)

        // ==================== Section: Keep-Alive ====================
        col.addView(makeSectionTitle("Keep-Alive", topDp = 18))
        val keepCard = makeGroupedCard()

        val permWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        btnBattery = makeKeepAliveChip("Battery") { requestIgnoreBatteryOptimizations() }
        btnAutostart = makeKeepAliveChip("Autostart") { openAutostartSettings() }
        btnNotifs = makeKeepAliveChip("Notifs") { openNotificationSettings() }
        permWrap.addView(btnBattery, weightLp(1f, right = 6))
        permWrap.addView(btnAutostart, weightLp(1f, right = 6))
        permWrap.addView(btnNotifs, weightLp(1f))
        keepCard.addView(permWrap)
        keepCard.addView(makeDivider())

        val bootRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(14), dp(12))
        }
        val bootCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        bootCol.addView(
            TextView(this).apply {
                text = "Start on boot"
                textSize = 14.5f
                setTextColor(COLOR_WHITE)
            },
        )
        bootCol.addView(
            TextView(this).apply {
                text = "Launch daemon automatically after reboot"
                textSize = 12.5f
                setTextColor(COLOR_MUTED)
                setPadding(0, dp(2), 0, 0)
            },
        )
        swStartOnBoot = makePaseoSwitch { checked ->
            if (!syncingControls) {
                PaseoDaemonService.instance?.setStartOnBoot(checked)
            }
        }
        bootRow.addView(bootCol)
        bootRow.addView(swStartOnBoot)
        keepCard.addView(bootRow)
        col.addView(keepCard)

        // ==================== Section: Local Voice (On-Demand) ====================
        col.addView(makeSectionTitle("Local Voice", topDp = 18))
        val voiceCard = makeGroupedCard()
        val voiceRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(13), dp(14), dp(13))
        }
        val voiceCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        val voiceHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        voiceHead.addView(
            TextView(this).apply {
                text = "Whisper Turbo & Kokoro"
                textSize = 14.5f
                setTextColor(COLOR_WHITE)
            },
        )
        tvLocalVoicePill = TextView(this).apply {
            text = "Optional"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) }
        }
        voiceHead.addView(tvLocalVoicePill)
        voiceCol.addView(voiceHead)
        tvLocalVoiceSub = TextView(this).apply {
            text = "On-demand sherpa-onnx (~24 MB) · Keeps APK lean"
            textSize = 12.5f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(2), 0, 0)
        }
        voiceCol.addView(tvLocalVoiceSub)
        btnLocalVoiceAction = makeSmallPillButton("Install", primary = true) { onLocalVoiceButtonClicked() }
        voiceRow.addView(voiceCol)
        voiceRow.addView(btnLocalVoiceAction)
        voiceCard.addView(voiceRow)
        col.addView(voiceCard)

        // ==================== Section: Phone Control (Embedded Computerly) ====================
        col.addView(makeSectionTitle("Phone Control (Computerly)", topDp = 18))
        val compCard = makeGroupedCard()
        val compRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(13), dp(14), dp(13))
        }
        val compCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        val compHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        compHead.addView(
            TextView(this).apply {
                text = "Accessibility Bridge"
                textSize = 14.5f
                setTextColor(COLOR_WHITE)
            },
        )
        tvComputerlyPill = TextView(this).apply {
            text = "Off"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) }
        }
        compHead.addView(tvComputerlyPill)
        compCol.addView(compHead)
        tvComputerlySub = TextView(this).apply {
            text = "Enable Paseolly Computerly in Accessibility · 127.0.0.1:17421"
            textSize = 12.5f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(2), 0, 0)
        }
        compCol.addView(tvComputerlySub)
        btnComputerlyAction = makeSmallPillButton("Enable", primary = true) {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .onFailure { toast("Could not open Accessibility Settings") }
        }
        compRow.addView(compCol)
        compRow.addView(btnComputerlyAction)
        compCard.addView(compRow)
        col.addView(compCard)

        // ==================== Section: Providers & Updates ====================
        col.addView(makeSectionTitle("Providers & Updates", topDp = 18))
        val updCard = makeGroupedCard()

        val updHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        tvUpdaterSummary = TextView(this).apply {
            text = "All 6 AI providers ready on-phone · Tap Check Updates anytime"
            textSize = 12.5f
            setTextColor(COLOR_MUTED)
        }
        val updBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 10)
        }
        btnCheckUpdates = makeFullButton("Check Updates", primary = false) {
            PaseoDaemonService.instance?.checkForUpdates { res -> toast(res.summary) }
        }
        btnApplyUpdate = makeFullButton("Update Now", primary = true) {
            onApplyUpdateClicked()
        }.apply { visibility = View.GONE }
        updBtns.addView(btnCheckUpdates, weightLp(1f))
        updBtns.addView(btnApplyUpdate, weightLp(1.1f, left = 8))
        updHeader.addView(tvUpdaterSummary)
        updHeader.addView(updBtns)
        updCard.addView(updHeader)

        providersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        updCard.addView(providersContainer)
        col.addView(updCard)

        // ==================== Section: Plugins & Updates ====================
        col.addView(makeSectionTitle("Plugins & Updates", topDp = 18))
        val pluginsCard = makeGroupedCard()

        val pluginsHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        tvPluginsSummary = TextView(this).apply {
            text = "Antigravitly pre-installed · Tap Check Updates anytime"
            textSize = 12.5f
            setTextColor(COLOR_MUTED)
        }
        val pluginBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 10)
        }
        btnCheckPluginUpdates = makeFullButton("Check Updates", primary = false) {
            PaseoDaemonService.instance?.checkForPluginUpdates { res -> toast(res.summary) }
        }
        btnApplyPluginUpdates = makeFullButton("Update Plugins", primary = true) {
            onApplyPluginUpdatesClicked()
        }.apply { visibility = View.GONE }
        pluginBtns.addView(btnCheckPluginUpdates, weightLp(1f))
        pluginBtns.addView(btnApplyPluginUpdates, weightLp(1.1f, left = 8))
        pluginsHeader.addView(tvPluginsSummary)
        pluginsHeader.addView(pluginBtns)
        pluginsCard.addView(pluginsHeader)

        pluginsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pluginsCard.addView(pluginsContainer)
        col.addView(pluginsCard)

        col.addView(
            TextView(this).apply {
                text = "Paseo app → Add host → Direct 127.0.0.1:6767 or Connect another device · MIT (iolmoapp/paseolly)"
                textSize = 11.5f
                setTextColor(COLOR_DIM)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(16), dp(8), 0)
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
            val hasPw = st.settings.password.isNotBlank()
            val access = st.accessSnapshot

            // Header
            tvHostTitle.text = st.settings.hostName
            tvStatusPill.text = when {
                online -> "Active"
                active && d.state == LocalDaemonState.EXTRACTING -> "Unpacking"
                active -> "Starting"
                else -> "Stopped"
            }
            if (online) {
                tvStatusPill.setTextColor(COLOR_GREEN)
                tvStatusPill.background = makeRoundedRect(COLOR_GREEN_BG, COLOR_GREEN_BORDER, 99)
            } else {
                tvStatusPill.setTextColor(if (active) COLOR_AMBER else COLOR_MUTED)
                tvStatusPill.background = makeRoundedRect(COLOR_SURFACE, COLOR_BORDER, 99)
            }
            swDaemonMaster.isChecked = active

            // Access Banner (1-to-1 with Paseo Devices screen)
            val acOn = access.accessControlOn
            val (bannerTitle, bannerSub) = when {
                hasPw && acOn -> "Host password or invite required" to "Anyone with either can connect"
                !hasPw && acOn -> "Invite required" to "Devices must sign in with a single-use invite"
                hasPw && !acOn -> "Host password required" to "Anyone with the host password can connect"
                access.relayRequiresAuth -> "No local sign-in required" to "Direct localhost is open · relay requires an invite"
                else -> "No sign-in required" to "Anyone who can reach this host can connect"
            }
            tvBannerTitle.text = bannerTitle
            tvBannerSub.text = bannerSub

            // Access Card
            tvHostPasswordState.text = if (hasPw) "On" else "Off"
            swAccessControl.isChecked = acOn

            // Your account & Accounts
            renderAccessAccounts(access, online)

            // Ways to connect
            tvLocalActivePill.text = if (online) "Active" else "Off"
            if (online) {
                tvLocalActivePill.setTextColor(COLOR_GREEN)
                tvLocalActivePill.background = makeRoundedRect(COLOR_GREEN_BG, COLOR_GREEN_BORDER, 99)
            } else {
                tvLocalActivePill.setTextColor(COLOR_MUTED)
                tvLocalActivePill.background = makeRoundedRect(COLOR_SURFACE, COLOR_BORDER, 99)
            }
            tvRelaySubtitle.text = when {
                st.settings.relayEnabled && online -> "Connected"
                st.settings.relayEnabled -> "Enabled (waiting for daemon)"
                else -> "Off"
            }
            tvRelaySubtitle.setTextColor(if (st.settings.relayEnabled && online) COLOR_GREEN else COLOR_MUTED)
            swRelay.isChecked = st.settings.relayEnabled

            // Appearance & Daemon
            tvAppearanceNameVal.text = st.settings.hostName
            tvDaemonRowSub.text = when (d.state) {
                LocalDaemonState.RUNNING -> "Running · ${d.listenAddress}"
                LocalDaemonState.EXTRACTING -> d.detail
                LocalDaemonState.STARTING -> d.detail
                LocalDaemonState.ERROR -> d.detail
                LocalDaemonState.STOPPED -> if (active) "Starting…" else "Stopped"
            }

            // Keep-Alive
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val batteryOk = runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(st.batteryUnrestricted)
            val autostartOk = st.settings.autostartConfigured
            val notifOk = NotificationManagerCompat.from(this).areNotificationsEnabled()
            styleKeepAliveChip(btnBattery, "Battery", batteryOk)
            styleKeepAliveChip(btnAutostart, "Autostart", autostartOk)
            styleKeepAliveChip(btnNotifs, "Notifs", notifOk)
            swStartOnBoot.isChecked = st.settings.startOnBoot

            // Local Voice (On-Demand sherpa-onnx)
            val lv = st.localVoiceState
            when {
                lv.busy -> {
                    tvLocalVoicePill.text = if (lv.progressPercent >= 0) "${lv.progressPercent}%" else "Working"
                    tvLocalVoicePill.setTextColor(COLOR_GREEN)
                    tvLocalVoicePill.background = makeRoundedRect(COLOR_GREEN_BG, COLOR_GREEN_BORDER, 99)
                    tvLocalVoiceSub.text = lv.detail.ifBlank { "Installing sherpa-onnx runtime…" }
                    tvLocalVoiceSub.setTextColor(COLOR_GREEN)
                    btnLocalVoiceAction.text = "Installing…"
                    btnLocalVoiceAction.isEnabled = false
                }
                lv.installed -> {
                    tvLocalVoicePill.text = "v${lv.version.ifBlank { "1.13.8" }}"
                    tvLocalVoicePill.setTextColor(COLOR_GREEN)
                    tvLocalVoicePill.background = makeRoundedRect(COLOR_GREEN_BG, COLOR_GREEN_BORDER, 99)
                    tvLocalVoiceSub.text = if (lv.error.isNotBlank()) {
                        lv.error
                    } else {
                        "Ready · Download Whisper Turbo & Kokoro in Paseo → Settings → Voice"
                    }
                    tvLocalVoiceSub.setTextColor(if (lv.error.isNotBlank()) COLOR_RED else COLOR_MUTED)
                    btnLocalVoiceAction.text = "Remove"
                    btnLocalVoiceAction.isEnabled = true
                    btnLocalVoiceAction.setTextColor(COLOR_WHITE)
                    btnLocalVoiceAction.background = makeRippleSurface(COLOR_SURFACE, COLOR_BORDER_STRONG, 99, COLOR_RIPPLE)
                }
                else -> {
                    tvLocalVoicePill.text = "Optional"
                    tvLocalVoicePill.setTextColor(COLOR_MUTED)
                    tvLocalVoicePill.background = makeRoundedRect(COLOR_SURFACE, COLOR_BORDER, 99)
                    tvLocalVoiceSub.text = if (lv.error.isNotBlank()) {
                        lv.error
                    } else {
                        "On-demand sherpa-onnx (~24 MB) · Local STT & TTS"
                    }
                    tvLocalVoiceSub.setTextColor(if (lv.error.isNotBlank()) COLOR_RED else COLOR_MUTED)
                    btnLocalVoiceAction.text = "Install"
                    btnLocalVoiceAction.isEnabled = true
                    btnLocalVoiceAction.setTextColor(COLOR_BG)
                    btnLocalVoiceAction.background = makeRippleSurface(COLOR_WHITE, COLOR_WHITE, 99, COLOR_RIPPLE)
                }
            }

            // Phone Control (Embedded Computerly AccessibilityService)
            val compActive = ComputerlyAccessibilityService.isRunning()
            if (compActive) {
                tvComputerlyPill.text = "Active"
                tvComputerlyPill.setTextColor(COLOR_GREEN)
                tvComputerlyPill.background = makeRoundedRect(COLOR_GREEN_BG, COLOR_GREEN_BORDER, 99)
                tvComputerlySub.text = "TalkBack prefetch bridge · 127.0.0.1:${ComputerlyAccessibilityService.DEFAULT_PORT} · MCP auto-registered"
                btnComputerlyAction.text = "Settings"
                btnComputerlyAction.setTextColor(COLOR_WHITE)
                btnComputerlyAction.background = makeRippleSurface(COLOR_SURFACE, COLOR_BORDER_STRONG, 99, COLOR_RIPPLE)
            } else {
                tvComputerlyPill.text = "Off"
                tvComputerlyPill.setTextColor(COLOR_MUTED)
                tvComputerlyPill.background = makeRoundedRect(COLOR_SURFACE, COLOR_BORDER, 99)
                tvComputerlySub.text = "Enable \"Paseolly Computerly\" in Accessibility · Auto-registered for all 6 providers"
                btnComputerlyAction.text = "Enable"
                btnComputerlyAction.setTextColor(COLOR_BG)
                btnComputerlyAction.background = makeRippleSurface(COLOR_WHITE, COLOR_WHITE, 99, COLOR_RIPPLE)
            }

            // Providers & Updates
            val u = st.updateState
            tvUpdaterSummary.text = u.summary
            tvUpdaterSummary.setTextColor(if (u.error.isNotBlank()) COLOR_RED else COLOR_MUTED)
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
                else -> btnApplyUpdate.visibility = View.GONE
            }
            rebuildProviderRows(u.providers)

            // Plugins & Updates
            val ps = st.pluginState
            tvPluginsSummary.text = ps.summary
            tvPluginsSummary.setTextColor(if (ps.error.isNotBlank()) COLOR_RED else COLOR_MUTED)
            btnCheckPluginUpdates.text = if (ps.checking) "Checking…" else "Check Updates"
            btnCheckPluginUpdates.isEnabled = !ps.checking && !ps.updating

            when {
                ps.updating -> {
                    btnApplyPluginUpdates.visibility = View.VISIBLE
                    btnApplyPluginUpdates.isEnabled = false
                    btnApplyPluginUpdates.text = if (ps.progressPercent >= 0) "Updating ${ps.progressPercent}%" else "Updating…"
                }
                ps.outdatedIds.isNotEmpty() -> {
                    btnApplyPluginUpdates.visibility = View.VISIBLE
                    btnApplyPluginUpdates.isEnabled = true
                    btnApplyPluginUpdates.text = "Update (${ps.outdatedIds.size})"
                }
                else -> btnApplyPluginUpdates.visibility = View.GONE
            }
            rebuildPluginRows(ps.plugins, ps.updating)
        } finally {
            syncingControls = false
        }
    }

    private fun renderAccessAccounts(access: AccessSnapshot, daemonOnline: Boolean) {
        val owner = access.ownerAccount
        val ownerDevs = owner?.devices.orEmpty()
        val ownerInvites = access.invitations.filter { it.kind == "existing_account" && it.target == (owner?.id ?: "owner") }
        tvOwnerName.text = owner?.label?.ifBlank { access.ownerLabel } ?: access.ownerLabel
        val countWord = if (ownerDevs.size == 1) "1 device" else "${ownerDevs.size} devices"
        tvOwnerCount.text = if (ownerDevs.isNotEmpty() && daemonOnline) "$countWord · Online" else countWord

        ownerDevicesContainer.removeAllViews()
        for (dev in ownerDevs) {
            ownerDevicesContainer.addView(makeDivider())
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(COLOR_SUBROW)
                setPadding(dp(16), dp(11), dp(14), dp(11))
            }
            row.addView(makeStatusDot(if (daemonOnline) COLOR_GREEN else COLOR_MUTED))
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                    marginEnd = dp(8)
                }
            }
            infoCol.addView(
                TextView(this).apply {
                    text = dev.label
                    textSize = 14f
                    setTextColor(COLOR_WHITE)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            val meta = buildString {
                append(dev.clientType)
                if (dev.lastUsedAt.isNotBlank()) append(" · ").append(formatRelativeAgo(dev.lastUsedAt))
            }
            infoCol.addView(
                TextView(this).apply {
                    text = meta
                    textSize = 11.5f
                    setTextColor(COLOR_MUTED)
                    maxLines = 1
                },
            )
            row.addView(infoCol)
            row.addView(
                makeSmallPillButton("Sign out") {
                    showConfirmDialog(
                        title = "Sign out ${dev.label}?",
                        message = "This device will lose access to ${latestState.settings.hostName} until invited again.",
                        confirmLabel = "Sign out",
                        destructive = true,
                    ) {
                        PaseoDaemonService.instance?.revokeAccessTarget(dev.id) { ok, err ->
                            toast(if (ok) "Signed out ${dev.label}" else (err ?: "Sign out failed"))
                        }
                    }
                },
            )
            ownerDevicesContainer.addView(row)
        }

        for (inv in ownerInvites) {
            ownerDevicesContainer.addView(makeDivider())
            ownerDevicesContainer.addView(buildPendingInviteRow("Device invite", inv.id, inv.expiresAt))
        }

        // Collaborator accounts + pending new-account invites
        otherAccountsContainer.removeAllViews()
        val otherInvites = access.invitations.filter { it.kind == "new_account" }
        for (acc in access.otherAccounts) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(14), dp(12))
            }
            row.addView(makeStatusDot(COLOR_GREEN))
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                    marginEnd = dp(8)
                }
            }
            infoCol.addView(
                TextView(this).apply {
                    text = acc.label
                    textSize = 14f
                    setTextColor(COLOR_WHITE)
                },
            )
            infoCol.addView(
                TextView(this).apply {
                    text = "${acc.role} · ${acc.devices.size} device(s)"
                    textSize = 12f
                    setTextColor(COLOR_MUTED)
                },
            )
            row.addView(infoCol)
            row.addView(
                makeSmallPillButton("Remove") {
                    showConfirmDialog(
                        title = "Remove ${acc.label}?",
                        message = "Revokes access for this account and all of its signed-in devices.",
                        confirmLabel = "Remove",
                        destructive = true,
                    ) {
                        PaseoDaemonService.instance?.revokeAccessTarget(acc.id) { ok, err ->
                            toast(if (ok) "Removed ${acc.label}" else (err ?: "Remove failed"))
                        }
                    }
                },
            )
            otherAccountsContainer.addView(row)
            otherAccountsContainer.addView(makeDivider())
        }
        for (inv in otherInvites) {
            otherAccountsContainer.addView(buildPendingInviteRow("Invite · ${inv.target}", inv.id, inv.expiresAt))
            otherAccountsContainer.addView(makeDivider())
        }
    }

    private fun buildPendingInviteRow(title: String, inviteId: String, expiresAt: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COLOR_SUBROW)
            setPadding(dp(16), dp(11), dp(14), dp(11))
        }
        row.addView(makeStatusDot(COLOR_AMBER))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(8)
            }
        }
        col.addView(
            TextView(this).apply {
                text = title
                textSize = 13.5f
                setTextColor(COLOR_WHITE)
            },
        )
        col.addView(
            TextView(this).apply {
                text = formatExpiryLabel(expiresAt)
                textSize = 11.5f
                setTextColor(COLOR_MUTED)
            },
        )
        row.addView(col)
        row.addView(
            makeSmallPillButton("Revoke") {
                PaseoDaemonService.instance?.revokeAccessTarget(inviteId) { ok, err ->
                    toast(if (ok) "Revoked invite" else (err ?: "Revoke failed"))
                }
            },
        )
        return row
    }

    private fun rebuildProviderRows(providers: List<ProviderVersionInfo>) {
        providersContainer.removeAllViews()
        for (p in providers) {
            providersContainer.addView(makeDivider())
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(14), dp(10))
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
                    textSize = 13.5f
                    setTextColor(COLOR_WHITE)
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
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    setTextColor(if (p.hasUpdate || p.installing) COLOR_GREEN else COLOR_MUTED)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            val highlight = p.hasUpdate || p.installing
            val badgeLabel = when {
                p.installing -> "Installing"
                !p.installed -> "Pending"
                p.hasUpdate -> "Update"
                p.tier == UpdateTier.CORE_APK -> "Core · APK"
                else -> "On-phone"
            }
            val badge = TextView(this).apply {
                text = badgeLabel
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(if (highlight) COLOR_GREEN else COLOR_MUTED)
                setPadding(dp(9), dp(3), dp(9), dp(3))
                background = makeRoundedRect(
                    fillColor = if (highlight) COLOR_GREEN_BG else COLOR_SURFACE,
                    strokeColor = if (highlight) COLOR_GREEN_BORDER else COLOR_BORDER,
                    radiusDp = 99,
                )
            }
            row.addView(leftCol)
            row.addView(badge)
            providersContainer.addView(row)
        }
    }

    private fun rebuildPluginRows(plugins: List<PluginVersionInfo>, anyUpdating: Boolean) {
        pluginsContainer.removeAllViews()
        for (p in plugins) {
            pluginsContainer.addView(makeDivider())
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(14), dp(10))
            }
            val leftCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            leftCol.addView(
                TextView(this).apply {
                    text = p.name
                    textSize = 13.5f
                    setTextColor(if (p.enabled) COLOR_WHITE else COLOR_MUTED)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            val verText = when {
                p.updating && p.detail.isNotBlank() -> p.detail
                p.updating -> "Updating…"
                p.error.isNotBlank() -> "${p.installedVersion} · ${p.error}"
                else -> buildString {
                    append(p.installedVersion)
                    if (p.updateAvailable && !p.latestVersion.isNullOrBlank()) {
                        append(" → ${p.latestVersion}")
                    }
                    if (!p.enabled) append(" · Disabled")
                }
            }
            leftCol.addView(
                TextView(this).apply {
                    text = verText
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    setTextColor(
                        when {
                            p.error.isNotBlank() -> COLOR_RED
                            p.updateAvailable || p.updating -> COLOR_GREEN
                            else -> COLOR_MUTED
                        },
                    )
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )

            val highlight = p.updateAvailable || p.updating
            val badgeLabel = when {
                p.updating -> "Updating"
                p.updateAvailable -> "Update"
                p.preinstalled -> "Pre-installed"
                !p.enabled -> "Disabled"
                p.sourceKind == "directory" -> "Local"
                else -> "Installed"
            }
            val badge = TextView(this).apply {
                text = badgeLabel
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(if (highlight) COLOR_GREEN else COLOR_MUTED)
                setPadding(dp(9), dp(3), dp(9), dp(3))
                background = if (p.updateAvailable && !anyUpdating) {
                    makeRippleSurface(COLOR_GREEN_BG, COLOR_GREEN_BORDER, 99, COLOR_RIPPLE)
                } else {
                    makeRoundedRect(
                        fillColor = if (highlight) COLOR_GREEN_BG else COLOR_SURFACE,
                        strokeColor = if (highlight) COLOR_GREEN_BORDER else COLOR_BORDER,
                        radiusDp = 99,
                    )
                }
                if (p.updateAvailable && !anyUpdating) {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        toast("Updating ${p.name}…")
                        PaseoDaemonService.instance?.updateInstalledPlugins(listOf(p.id)) { _, msg ->
                            toast(msg)
                        }
                    }
                    attachPressScale(this)
                }
            }
            row.addView(leftCol)
            row.addView(badge)
            pluginsContainer.addView(row)
        }
    }

    // ==================== Paseo-Styled Modals (Zero AlertDialog / Zero Purple) ====================

    private fun onConnectAnotherDeviceClicked() {
        toast("Creating 24h single-use device invite…")
        PaseoDaemonService.instance?.createDeviceInvite(accountName = null, expires = "24h") { invite, err ->
            if (invite == null || invite.appUrl.isBlank()) {
                toast(err ?: "Could not create invite — check daemon logs")
                return@createDeviceInvite
            }
            copyText("Paseo Invite Link", invite.appUrl)
            showCreatedInviteDialog("Connect another device", invite)
        }
    }

    private fun showCreatedInviteDialog(title: String, invite: CreatedInviteResult) {
        val (dialog, root) = makePaseoModal(title, "Single-use · Valid for 24h · Copied to clipboard")
        root.addView(
            TextView(this).apply {
                text = "Paste this link in Paseo on your Mac or another device (Add host → Paste invite link)."
                textSize = 13f
                setTextColor(COLOR_MUTED)
                setPadding(0, 0, 0, dp(10))
            },
        )
        root.addView(
            TextView(this).apply {
                text = invite.appUrl
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(COLOR_WHITE)
                setTextIsSelectable(true)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = makeRoundedRect(COLOR_INPUT, COLOR_BORDER_STRONG, 10)
                maxLines = 4
                ellipsize = TextUtils.TruncateAt.MIDDLE
            },
        )
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 14)
        }
        btnRow.addView(
            makeFullButton("Copy Link", primary = true) {
                copyText("Paseo Invite Link", invite.appUrl)
                toast("Copied 24h invite link")
            },
            weightLp(1.1f, right = 8),
        )
        btnRow.addView(
            makeFullButton("Share", primary = false) {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, invite.appUrl)
                }
                startActivity(Intent.createChooser(send, "Share Paseo invite"))
            },
            weightLp(0.9f, right = 8),
        )
        btnRow.addView(
            makeFullButton("Done", primary = false) { dialog.dismiss() },
            weightLp(0.8f),
        )
        root.addView(btnRow)
        dialog.show()
    }

    private fun showInviteAccountDialog() {
        val (dialog, root) = makePaseoModal("Invite account", "Create a 24h single-use invite for another person")
        val etName = makeEditText("Account name (e.g. Alex)", password = false)
        root.addView(etName, marginLp(top = 4))

        var role = "collaborator"
        val roleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 10)
        }
        lateinit var btnCollab: Button
        lateinit var btnOwner: Button
        fun styleRoles() {
            btnCollab.setTextColor(if (role == "collaborator") COLOR_BG else COLOR_WHITE)
            btnCollab.background = makeRippleSurface(
                if (role == "collaborator") COLOR_WHITE else COLOR_SURFACE,
                if (role == "collaborator") COLOR_WHITE else COLOR_BORDER_STRONG,
                10,
                COLOR_RIPPLE,
            )
            btnOwner.setTextColor(if (role == "owner") COLOR_BG else COLOR_WHITE)
            btnOwner.background = makeRippleSurface(
                if (role == "owner") COLOR_WHITE else COLOR_SURFACE,
                if (role == "owner") COLOR_WHITE else COLOR_BORDER_STRONG,
                10,
                COLOR_RIPPLE,
            )
        }
        btnCollab = makeFullButton("Collaborator", primary = true) {
            role = "collaborator"
            styleRoles()
        }
        btnOwner = makeFullButton("Owner", primary = false) {
            role = "owner"
            styleRoles()
        }
        styleRoles()
        roleRow.addView(btnCollab, weightLp(1f, right = 8))
        roleRow.addView(btnOwner, weightLp(1f))
        root.addView(roleRow)

        val actRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 14)
        }
        actRow.addView(makeFullButton("Cancel", primary = false) { dialog.dismiss() }, weightLp(1f, right = 8))
        actRow.addView(
            makeFullButton("Create Invite", primary = true) {
                val name = etName.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    toast("Enter an account name")
                    return@makeFullButton
                }
                dialog.dismiss()
                toast("Creating 24h invite for $name…")
                PaseoDaemonService.instance?.createDeviceInvite(accountName = name, role = role, expires = "24h") { inv, err ->
                    if (inv == null || inv.appUrl.isBlank()) {
                        toast(err ?: "Could not create account invite")
                    } else {
                        copyText("Paseo Account Invite", inv.appUrl)
                        showCreatedInviteDialog("Invite · $name", inv)
                    }
                }
            },
            weightLp(1.2f),
        )
        root.addView(actRow)
        dialog.show()
    }

    private fun showHostPasswordDialog() {
        val (dialog, root) = makePaseoModal("Host password", "Leave blank to disable host password")
        val pwBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = makeRoundedRect(COLOR_INPUT, COLOR_BORDER_STRONG, 10)
            setPadding(dp(12), dp(2), dp(4), dp(2))
            layoutParams = marginLp(top = 4)
        }
        val etPw = EditText(this).apply {
            setText(latestState.settings.password)
            hint = "Leave blank for no password"
            setTextColor(COLOR_WHITE)
            setHintTextColor(COLOR_DIM)
            textSize = 14f
            isSingleLine = true
            background = null
            setPadding(0, dp(10), dp(6), dp(10))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val copyBtn = CopySymbolView(this).apply {
            contentDescription = "Copy password"
            background = makeRippleSurface(Color.TRANSPARENT, Color.TRANSPARENT, 8, COLOR_RIPPLE)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener {
                val cur = etPw.text?.toString().orEmpty()
                if (cur.isEmpty()) toast("Password is empty") else {
                    copyText("Paseolly Password", cur)
                    toast("Copied password")
                }
            }
        }
        pwBox.addView(etPw)
        pwBox.addView(copyBtn)
        root.addView(pwBox)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 14)
        }
        btnRow.addView(makeFullButton("Cancel", primary = false) { dialog.dismiss() }, weightLp(1f, right = 8))
        if (latestState.settings.password.isNotBlank()) {
            btnRow.addView(
                makeFullButton("Turn Off", primary = false) {
                    dialog.dismiss()
                    PaseoDaemonService.instance?.setPassword("")
                    toast("Host password cleared — restarting daemon…")
                },
                weightLp(1f, right = 8),
            )
        }
        btnRow.addView(
            makeFullButton("Save", primary = true) {
                val pw = etPw.text?.toString()?.trim().orEmpty()
                dialog.dismiss()
                PaseoDaemonService.instance?.setPassword(pw)
                toast(if (pw.isEmpty()) "Host password cleared" else "Host password updated — restarting daemon…")
            },
            weightLp(1f),
        )
        root.addView(btnRow)
        dialog.show()
    }

    private fun showRenameHostDialog() {
        val (dialog, root) = makePaseoModal("Host name", "Shown in Paseo on this phone and other devices")
        val etName = makeEditText("POCO F7", password = false).apply {
            setText(latestState.settings.hostName)
            setSelection(text.length)
        }
        root.addView(etName, marginLp(top = 4))
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 14)
        }
        btnRow.addView(makeFullButton("Cancel", primary = false) { dialog.dismiss() }, weightLp(1f, right = 8))
        btnRow.addView(
            makeFullButton("Save", primary = true) {
                val name = etName.text?.toString()?.trim().orEmpty().ifBlank { PaseollySettingsStore.DEFAULT_HOST_NAME }
                dialog.dismiss()
                PaseoDaemonService.instance?.setHostName(name)
                toast("Renamed host to $name")
            },
            weightLp(1f),
        )
        root.addView(btnRow)
        dialog.show()
    }

    private fun showConfirmDialog(
        title: String,
        message: String,
        confirmLabel: String,
        destructive: Boolean = false,
        onConfirm: () -> Unit,
    ) {
        val (dialog, root) = makePaseoModal(title, message)
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 12)
        }
        btnRow.addView(makeFullButton("Cancel", primary = false) { dialog.dismiss() }, weightLp(1f, right = 8))
        val confirmBtn = if (destructive) {
            Button(this).apply {
                text = confirmLabel
                isAllCaps = false
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(COLOR_RED)
                minHeight = dp(42)
                minimumHeight = dp(42)
                stateListAnimator = null
                background = makeRippleSurface(COLOR_RED_BG, COLOR_RED_BORDER, 10, COLOR_RIPPLE)
                setOnClickListener {
                    dialog.dismiss()
                    onConfirm()
                }
                attachPressScale(this)
            }
        } else {
            makeFullButton(confirmLabel, primary = true) {
                dialog.dismiss()
                onConfirm()
            }
        }
        btnRow.addView(confirmBtn, weightLp(1f))
        root.addView(btnRow)
        dialog.show()
    }

    private fun showLogsDialog() {
        val logs = latestState.daemonStatus.recentLogs
        val text = if (logs.isEmpty()) "No daemon logs yet." else logs.joinToString("\n")
        val (dialog, root) = makePaseoModal("Daemon logs", "${logs.size} recent lines")
        val tv = TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(COLOR_WHITE)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setTextIsSelectable(true)
        }
        val logScroll = ScrollView(this).apply {
            background = makeRoundedRect(COLOR_INPUT, COLOR_BORDER, 10)
            addView(tv)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.45f).toInt(),
            ).apply { topMargin = dp(4) }
        }
        root.addView(logScroll)
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 12)
        }
        btnRow.addView(
            makeFullButton("Copy", primary = false) {
                copyText("Paseolly Logs", text)
                toast("Copied daemon logs")
            },
            weightLp(1f, right = 8),
        )
        btnRow.addView(makeFullButton("Close", primary = true) { dialog.dismiss() }, weightLp(1f))
        root.addView(btnRow)
        dialog.show()
    }

    private fun makePaseoModal(title: String, subtitle: String): Pair<Dialog, LinearLayout> {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = makeRoundedRect(COLOR_CARD, COLOR_BORDER_STRONG, 16)
        }
        root.addView(
            TextView(this).apply {
                text = title
                textSize = 17.5f
                setTextColor(COLOR_WHITE)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
        )
        if (subtitle.isNotBlank()) {
            root.addView(
                TextView(this).apply {
                    text = subtitle
                    textSize = 12.5f
                    setTextColor(COLOR_MUTED)
                    setPadding(0, dp(4), 0, dp(10))
                },
            )
        }
        dialog.setContentView(root)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        return dialog to root
    }

    // ==================== Actions & Intents ====================

    private fun onLocalVoiceButtonClicked() {
        val lv = latestState.localVoiceState
        if (lv.busy) return
        if (lv.installed) {
            showConfirmDialog(
                title = "Remove Local Voice runtime?",
                message = "Removes sherpa-onnx native libraries & ffmpeg (~43 MB) and restarts the daemon. Downloaded voice models in Paseo stay cached.",
                confirmLabel = "Remove",
                destructive = true,
            ) {
                PaseoDaemonService.instance?.removeLocalVoice { _, msg -> toast(msg) }
            }
        } else {
            toast("Downloading Local Voice runtime (~43 MB)…")
            PaseoDaemonService.instance?.installLocalVoice { _, msg -> toast(msg) }
        }
    }

    private fun onApplyPluginUpdatesClicked() {
        val ps = latestState.pluginState
        if (ps.updating || ps.outdatedIds.isEmpty()) return
        toast("Updating ${ps.outdatedIds.size} plugin(s)…")
        PaseoDaemonService.instance?.updateInstalledPlugins(ps.outdatedIds) { _, msg -> toast(msg) }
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

    @SuppressLint("BatteryLife")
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

    // ==================== Paseo Component Builders ====================

    private fun makeSectionTitle(title: String, topDp: Int = 16): TextView = TextView(this).apply {
        text = title
        textSize = 13f
        setTextColor(COLOR_MUTED)
        setPadding(dp(4), dp(topDp), dp(4), dp(7))
    }

    private fun makeCard(paddingV: Int = 14): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(paddingV), dp(16), dp(paddingV))
        background = makeRoundedRect(COLOR_CARD, COLOR_BORDER, 14)
    }

    private fun makeGroupedCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = makeRoundedRect(COLOR_CARD, COLOR_BORDER, 14)
        clipToOutline = true
    }

    private fun makeInteractiveRow(onClick: () -> Unit): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = makeRippleSurface(Color.TRANSPARENT, Color.TRANSPARENT, 0, COLOR_RIPPLE)
        isClickable = true
        isFocusable = true
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onClick()
        }
    }

    private fun makeDivider(): View = View(this).apply {
        setBackgroundColor(COLOR_DIVIDER)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun makeChevron(): TextView = TextView(this).apply {
        text = "›"
        textSize = 19f
        setTextColor(COLOR_DIM)
    }

    private fun makeStatusDot(color: Int): View = View(this).apply {
        background = makeRoundedRect(color, Color.TRANSPARENT, 99)
        layoutParams = LinearLayout.LayoutParams(dp(8), dp(8))
    }

    private fun makeSmallPillButton(label: String, primary: Boolean = false, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(if (primary) COLOR_BG else COLOR_WHITE)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = makeRippleSurface(
            if (primary) COLOR_WHITE else COLOR_SURFACE,
            if (primary) COLOR_WHITE else COLOR_BORDER_STRONG,
            99,
            if (primary) COLOR_RIPPLE_DARK else COLOR_RIPPLE,
        )
        isClickable = true
        isFocusable = true
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onClick()
        }
        attachPressScale(this)
    }

    private fun makeFullButton(label: String, primary: Boolean, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13.5f
        setTextColor(if (primary) COLOR_BG else COLOR_WHITE)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        minHeight = dp(42)
        minimumHeight = dp(42)
        stateListAnimator = null
        setPadding(dp(12), dp(9), dp(12), dp(9))
        background = makeRippleSurface(
            if (primary) COLOR_WHITE else COLOR_SURFACE,
            if (primary) COLOR_WHITE else COLOR_BORDER_STRONG,
            10,
            if (primary) COLOR_RIPPLE_DARK else COLOR_RIPPLE,
        )
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onClick()
        }
        attachPressScale(this)
    }

    private fun makeKeepAliveChip(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 12.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        minHeight = dp(38)
        minimumHeight = dp(38)
        stateListAnimator = null
        setPadding(dp(8), dp(8), dp(8), dp(8))
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onClick()
        }
        attachPressScale(this)
    }

    private fun styleKeepAliveChip(btn: Button, label: String, active: Boolean) {
        btn.text = if (active) "● $label" else label
        btn.setTextColor(if (active) COLOR_GREEN else COLOR_MUTED)
        btn.background = if (active) {
            makeRippleSurface(COLOR_GREEN_BG, COLOR_GREEN_BORDER, 10, COLOR_RIPPLE)
        } else {
            makeRippleSurface(COLOR_SURFACE, COLOR_BORDER_STRONG, 10, COLOR_RIPPLE)
        }
    }

    private fun makeEditText(hint: String, password: Boolean): EditText = EditText(this).apply {
        this.hint = hint
        setTextColor(COLOR_WHITE)
        setHintTextColor(COLOR_DIM)
        textSize = 14f
        isSingleLine = true
        setPadding(dp(12), dp(11), dp(12), dp(11))
        background = makeRoundedRect(COLOR_INPUT, COLOR_BORDER_STRONG, 10)
        inputType = if (password) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT
        }
    }

    private fun makePaseoSwitch(onToggle: (Boolean) -> Unit): PaseoToggleView = PaseoToggleView(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(46), dp(26))
        setOnCheckedChangeListener { checked ->
            if (!syncingControls) {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onToggle(checked)
            }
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

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPressScale(view: View) {
        view.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(70).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
            }
            false
        }
    }

    private fun formatExpiryLabel(iso: String): String {
        val ms = runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull() ?: return "Single-use invite"
        val remMin = ((ms - System.currentTimeMillis()) / 60_000L).coerceAtLeast(0L)
        return when {
            remMin == 0L -> "Expired"
            remMin < 60L -> "Single-use · Expires in ${remMin}m"
            else -> "Single-use · Expires in ${(remMin + 30L) / 60L}h"
        }
    }

    private fun formatRelativeAgo(iso: String): String {
        val ms = runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull() ?: return ""
        val min = ((System.currentTimeMillis() - ms) / 60_000L).coerceAtLeast(0L)
        return when {
            min < 2L -> "just now"
            min < 60L -> "${min}m ago"
            min < 1440L -> "${min / 60L}h ago"
            else -> "${min / 1440L}d ago"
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

    /** Crisp Paseo pill toggle (white track + dark thumb when ON, dark track + muted thumb when OFF). */
    private class PaseoToggleView(context: Context) : View(context) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val rect = RectF()
        private var listener: ((Boolean) -> Unit)? = null

        var isChecked: Boolean = false
            set(value) {
                if (field != value) {
                    field = value
                    invalidate()
                }
            }

        init {
            isClickable = true
            isFocusable = true
            setOnClickListener {
                isChecked = !isChecked
                listener?.invoke(isChecked)
            }
        }

        fun setOnCheckedChangeListener(onChange: (Boolean) -> Unit) {
            listener = onChange
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val r = h / 2f
            rect.set(0f, 0f, w, h)
            trackPaint.color = if (isChecked) COLOR_WHITE else COLOR_BORDER_STRONG
            canvas.drawRoundRect(rect, r, r, trackPaint)

            val pad = 3f * resources.displayMetrics.density
            val thumbR = (h - pad * 2f) / 2f
            val cx = if (isChecked) w - pad - thumbR else pad + thumbR
            thumbPaint.color = if (isChecked) COLOR_BG else COLOR_MUTED
            canvas.drawCircle(cx, h / 2f, thumbR, thumbPaint)
        }
    }

    /** Crisp vector lock icon matching Paseo's Devices banner. */
    private class LockGlyphView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = COLOR_WHITE
        }
        private val bodyRect = RectF()
        private val arcRect = RectF()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            paint.strokeWidth = 1.7f * d
            val cx = width / 2f
            val cy = height / 2f
            val bw = 13f * d
            val bh = 10f * d
            bodyRect.set(cx - bw / 2f, cy - 1f * d, cx + bw / 2f, cy - 1f * d + bh)
            canvas.drawRoundRect(bodyRect, 2.5f * d, 2.5f * d, paint)

            val sw = 7.5f * d
            arcRect.set(cx - sw / 2f, cy - 8f * d, cx + sw / 2f, cy + 1f * d)
            canvas.drawArc(arcRect, 180f, 180f, false, paint)
            canvas.drawLine(cx - sw / 2f, cy - 3.5f * d, cx - sw / 2f, cy - 1f * d, paint)
            canvas.drawLine(cx + sw / 2f, cy - 3.5f * d, cx + sw / 2f, cy - 1f * d, paint)
        }
    }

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
        @Volatile var isForeground = false

        // Paseo Native Dark Charcoal Palette (Matches Paseo Hosts & Devices settings)
        private val COLOR_BG = Color.parseColor("#111113")
        private val COLOR_CARD = Color.parseColor("#18181B")
        private val COLOR_SUBROW = Color.parseColor("#141417")
        private val COLOR_SURFACE = Color.parseColor("#222227")
        private val COLOR_SURFACE_HOVER = Color.parseColor("#2B2B32")
        private val COLOR_INPUT = Color.parseColor("#111113")
        private val COLOR_DIVIDER = Color.parseColor("#242429")
        private val COLOR_BORDER = Color.parseColor("#26262C")
        private val COLOR_BORDER_STRONG = Color.parseColor("#35353E")
        private val COLOR_WHITE = Color.parseColor("#F4F4F5")
        private val COLOR_MUTED = Color.parseColor("#94949C")
        private val COLOR_DIM = Color.parseColor("#6B6B73")
        private val COLOR_GREEN = Color.parseColor("#4ADE80")
        private val COLOR_GREEN_BG = Color.parseColor("#152A20")
        private val COLOR_GREEN_BORDER = Color.parseColor("#234C36")
        private val COLOR_AMBER = Color.parseColor("#FBBF24")
        private val COLOR_RED = Color.parseColor("#F87171")
        private val COLOR_RED_BG = Color.parseColor("#2A1618")
        private val COLOR_RED_BORDER = Color.parseColor("#4C2327")
        private val COLOR_RIPPLE = Color.parseColor("#28FFFFFF")
        private val COLOR_RIPPLE_DARK = Color.parseColor("#33000000")
    }
}
