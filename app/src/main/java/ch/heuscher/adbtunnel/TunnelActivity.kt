package ch.heuscher.adbtunnel

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Launcher screen ("adb tunnel") and headless automation entry point.
 *
 * When launched normally from the launcher icon, shows the app icon, a start/stop toggle for the
 * persistent tunnel (once started it stays on across reboots and updates until Stop), and
 * refresh/update actions. The assistant status, next-steps and profile cards are built but kept
 * hidden ([SHOW_ASSISTANT_CARDS]). Built from plain framework views, capped at
 * [MAX_CONTENT_WIDTH_DP] and centered so it reads well on phones and wide e-ink tablets alike.
 *
 * Any other launch — a plain `am start -n` (installer, device-watch rescue), automation extras
 * (`remotePort`, `pairCode`) or USB attachment — keeps the headless behavior: saves `remotePort`,
 * starts [TunnelService] persistently, and finishes immediately without showing UI:
 * `adb shell am start -n ch.heuscher.adbtunnel/.TunnelActivity --ei remotePort 5556`
 * `am start -n ch.heuscher.adbtunnel/.TunnelActivity --es pairCode 123456 --ei pairPort 37123`
 */
class TunnelActivity : Activity() {

    private var headless = false
    private var dashboardBuilt = false
    private var resumed = false
    private var setupInProgress = false
    private var lastSnapshot: AssistantStatus.Snapshot? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private var statusExecutor: ScheduledExecutorService? = null
    private var pollFuture: ScheduledFuture<*>? = null
    private var updateExecutor: ExecutorService? = null
    private var apiExecutor: ExecutorService? = null
    private var settingsDialog: AlertDialog? = null

    private lateinit var greetingView: TextView
    private lateinit var heroSubtitle: TextView

    private lateinit var statusBadge: TextView
    private lateinit var setupProgressRow: LinearLayout
    private lateinit var statusHint: TextView
    private lateinit var servicesContainer: LinearLayout
    private lateinit var heartbeatView: TextView
    // Rebuilding identical rows every poll makes e-ink panels flash, so only redraw on change.
    private var shownServices: List<Pair<String, Boolean>>? = null

    private lateinit var nextStepsCard: LinearLayout
    private lateinit var agyAuthSection: LinearLayout
    private lateinit var telegramBtn: Button
    private lateinit var profileSetupBtn: Button
    private var currentTelegramUrl: String? = null
    private var currentTelegramBot: String? = null
    private var currentCanClaimTelegram = false
    private var claimInFlight = false
    private var shownNextSteps: NextStepsState? = null

    private lateinit var profileCard: LinearLayout

    private lateinit var tunnelCard: LinearLayout
    private lateinit var tunnelIcon: TextView
    private lateinit var tunnelTitle: TextView
    private lateinit var tunnelInactiveView: TextView
    private lateinit var tunnelStatusView: TextView
    private lateinit var tunnelTimerView: TextView
    private lateinit var stopTunnelBtn: Button
    private lateinit var startTunnelBtn: Button
    private var shownTunnelRunning: Boolean? = null

    private lateinit var refreshBtn: Button
    private lateinit var updateBtn: Button
    private lateinit var actionStatusView: TextView

    private val tunnelRefreshRunnable = object : Runnable {
        override fun run() {
            if (!resumed) return
            renderTunnelCard()
            uiHandler.postDelayed(this, TUNNEL_REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        headless = isHeadlessLaunch(intent)
        setupInProgress = savedInstanceState?.getBoolean(EXTRA_SETUP_IN_PROGRESS)
            ?: (intent?.getBooleanExtra(EXTRA_SETUP_IN_PROGRESS, false) == true)
        if (!headless) {
            setTheme(android.R.style.Theme_Material_NoActionBar)
        }
        super.onCreate(savedInstanceState)

        applyLocalApiTokenExtra(intent)
        applyRemotePortExtra(intent)
        // Public, so logging it is harmless — and it is how the key reaches the server's list.
        runCatching { Keys.publicKey(this) }
            .onSuccess { Log.i(TAG, "public key: $it") }
            .onFailure { Log.w(TAG, "public key unavailable", it) }

        checkUsbRescue()

        if (headless) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                // Without it the Stop button and the status line are invisible. Start either way.
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY_HEADLESS)
                return
            }
            startTunnel()
            return
        }

        window.setBackgroundDrawable(ColorDrawable(Color.parseColor(COLOR_BG)))
        buildDashboardUi()
        dashboardBuilt = true
        if (SHOW_ASSISTANT_CARDS && setupInProgress) {
            renderAssistantStatus(AssistantStatus.unreachable())
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(EXTRA_SETUP_IN_PROGRESS, setupInProgress)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val nextHeadless = isHeadlessLaunch(intent)
        val hadTokenExtra = applyLocalApiTokenExtra(intent)
        setIntent(intent)
        applyRemotePortExtra(intent)
        checkUsbRescue()
        if (nextHeadless) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                headless = true
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY_HEADLESS)
            } else {
                startTunnel()
            }
            return
        }
        val hasSetupExtra = intent.hasExtra(EXTRA_SETUP_IN_PROGRESS)
        if (hasSetupExtra) {
            setupInProgress = intent.getBooleanExtra(EXTRA_SETUP_IN_PROGRESS, false)
        }
        if (headless || !dashboardBuilt) {
            recreate()
            return
        }
        if (SHOW_ASSISTANT_CARDS && (hasSetupExtra || hadTokenExtra)) {
            // Avoid flashing stale "Nicht aktiv" right before onResume()'s immediate /status poll completes.
            if (setupInProgress || lastSnapshot?.reachable == true) {
                renderAssistantStatus(lastSnapshot ?: AssistantStatus.unreachable())
            }
            if (resumed) triggerImmediateStatusFetch()
        }
    }

    private fun applyLocalApiTokenExtra(launchIntent: Intent?): Boolean {
        if (launchIntent?.hasExtra(EXTRA_LOCAL_API_TOKEN) != true) return false
        val token = launchIntent.getStringExtra(EXTRA_LOCAL_API_TOKEN)
        LocalApiAuth.saveToken(this, token)
        launchIntent.removeExtra(EXTRA_LOCAL_API_TOKEN)
        return true
    }

    private fun applyRemotePortExtra(launchIntent: Intent?) {
        // 0 asks the server for a dynamic port, so a missing extra must not read as 0.
        val requestedPort = if (launchIntent?.hasExtra(Config.EXTRA_REMOTE_PORT) == true) {
            launchIntent.getIntExtra(Config.EXTRA_REMOTE_PORT, -1)
        } else {
            -1
        }
        if (Config.isValidRemotePort(requestedPort)) {
            Storage.of(this).getSharedPreferences(Config.PREFS, MODE_PRIVATE).edit()
                .putInt(Config.KEY_REMOTE_PORT, requestedPort).apply()
        }
    }

    override fun onResume() {
        super.onResume()
        if (headless || !dashboardBuilt) return
        resumed = true
        if (SHOW_ASSISTANT_CARDS) greetingView.setTextIfChanged(greetingForNow())
        renderTunnelCard()
        uiHandler.removeCallbacks(tunnelRefreshRunnable)
        uiHandler.postDelayed(tunnelRefreshRunnable, TUNNEL_REFRESH_MS)
        if (SHOW_ASSISTANT_CARDS) startStatusPolling()
    }

    override fun onPause() {
        resumed = false
        uiHandler.removeCallbacks(tunnelRefreshRunnable)
        stopStatusPolling()
        super.onPause()
    }

    override fun onDestroy() {
        resumed = false
        uiHandler.removeCallbacksAndMessages(null)
        stopStatusPolling()
        settingsDialog?.takeIf { it.isShowing }?.dismiss()
        settingsDialog = null
        updateExecutor?.shutdownNow()
        updateExecutor = null
        apiExecutor?.shutdownNow()
        apiExecutor = null
        super.onDestroy()
    }

    // Only the launcher icon (MAIN + LAUNCHER) or an explicit setupInProgress dashboard launch opens
    // the dashboard. A plain `am start -n …/.TunnelActivity` (installer, device-watch rescue)
    // carries neither and must still start the persistent tunnel, as it always did.
    private fun isHeadlessLaunch(launchIntent: Intent?): Boolean =
        shouldRunHeadless(
            hasIntent = launchIntent != null,
            action = launchIntent?.action,
            hasLauncherCategory = launchIntent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true,
            hasRemotePortExtra = launchIntent?.hasExtra(Config.EXTRA_REMOTE_PORT) == true,
            hasPairCodeExtra = launchIntent?.hasExtra(Config.EXTRA_PAIR_CODE) == true,
            hasSetupInProgressExtra = launchIntent?.hasExtra(EXTRA_SETUP_IN_PROGRESS) == true,
            hasLocalApiTokenExtra = launchIntent?.hasExtra(EXTRA_LOCAL_API_TOKEN) == true,
        )

    private fun checkUsbRescue() {
        val adbDev = UsbRescue.findAttachedAdbDevice(this)
        if (adbDev != null) {
            if (UsbRescue.isRecentlyRescued(adbDev.device)) return
            if (UsbRescue.hasUsbPermission(this, adbDev.device)) {
                Toast.makeText(applicationContext, "Rescuing attached USB device...", Toast.LENGTH_SHORT).show()
                UsbRescue.rescueAttachedAsync(this) { success, msg ->
                    if (success) {
                        runOnUiThread {
                            Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
                        }
                    } else if (!msg.contains("duplicate") && !msg.contains("cooldown")) {
                        runOnUiThread {
                            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } else {
                UsbRescue.requestUsbPermission(this, adbDev.device)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_NOTIFY_HEADLESS -> startTunnel()
            REQ_NOTIFY_SUPPORT -> startSupportTunnel()
        }
    }

    private fun startTunnel() {
        val message = if (TunnelService.running) "adb tunnel: ${TunnelService.status}" else "adb tunnel starting"
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        // From now on it comes back after restarts and updates, until Stop.
        TunnelService.setWanted(this, true)
        startForegroundService(Intent(this, TunnelService::class.java).putExtras(intent))
        finish()
    }

    private fun startSupportTunnel() {
        // Persistent always-on tunnel: auto-restarts on boot and app updates until Stop is pressed.
        TunnelService.setWanted(this, true)
        startForegroundService(Intent(this, TunnelService::class.java))
        renderTunnelCard()
        uiHandler.postDelayed({ if (resumed) renderTunnelCard() }, QUICK_REFRESH_DELAY_MS)
    }

    private fun stopTunnel() {
        startService(Intent(this, TunnelService::class.java).setAction(TunnelService.ACTION_STOP))
        uiHandler.postDelayed({ if (resumed) renderTunnelCard() }, QUICK_REFRESH_DELAY_MS)
    }

    private fun startStatusPolling() {
        stopStatusPolling()
        val exec = Executors.newSingleThreadScheduledExecutor()
        statusExecutor = exec
        pollFuture = exec.scheduleWithFixedDelay(
            { pollStatusOnce() },
            0L,
            STATUS_POLL_INTERVAL_S,
            TimeUnit.SECONDS,
        )
    }

    private fun stopStatusPolling() {
        pollFuture?.cancel(true)
        pollFuture = null
        statusExecutor?.shutdownNow()
        statusExecutor = null
    }

    private fun triggerImmediateStatusFetch() {
        if (!resumed) return
        renderTunnelCard()
        if (!SHOW_ASSISTANT_CARDS) return
        refreshBtn.setActionEnabled(false)
        refreshBtn.text = "Aktualisiere…"
        val exec = statusExecutor
        if (exec == null || exec.isShutdown) {
            startStatusPolling()
            return
        }
        exec.execute { pollStatusOnce() }
    }

    private fun pollStatusOnce() {
        val snapshot = AssistantStatus.fetch()
        runOnUiThread {
            if (!resumed || isFinishing || isDestroyed) return@runOnUiThread
            renderAssistantStatus(snapshot)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Layout
    // ---------------------------------------------------------------------------------------------

    private fun buildDashboardUi() {
        val content = MaxWidthLinearLayout(this, px(MAX_CONTENT_WIDTH_DP)).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(20), px(16), px(28))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            )
        }

        content.addView(buildHeroCard())
        // Strip "Dein Assistent" cards from the main screen while keeping lateinit views initialized.
        content.addView(buildStatusCard().apply { if (!SHOW_ASSISTANT_CARDS) visibility = View.GONE })
        content.addView(buildNextStepsCard().apply { visibility = View.GONE })
        content.addView(buildProfileCard().apply { visibility = View.GONE })
        content.addView(buildTunnelCard())
        content.addView(buildActionRow())

        actionStatusView = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER_HORIZONTAL
            setTextColor(Color.parseColor(COLOR_ACCENT_INFO))
            visibility = View.GONE
            layoutParams = marginParams(topDp = 10)
        }
        content.addView(actionStatusView)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            fitsSystemWindows = true
            isVerticalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor(COLOR_BG))
            addView(content)
        }
        setContentView(scroll)
    }

    /** Companion illustration in a glowing ring, a time-of-day greeting and the live mood line. */
    private fun buildHeroCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor(COLOR_HERO_TOP), Color.parseColor(COLOR_CARD)),
            ).apply {
                cornerRadius = px(CARD_RADIUS_DP + 4).toFloat()
                setStroke(px(1), Color.parseColor(COLOR_CARD_BORDER))
            }
            setPadding(px(20), px(24), px(20), px(24))
            layoutParams = marginParams(bottomDp = CARD_GAP_DP)
        }

        val ringSize = px(HERO_IMAGE_DP + 16)
        val ring = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(COLOR_GLOW_FILL))
                setStroke(px(2), Color.parseColor(COLOR_GLOW_RING))
            }
            elevation = px(10).toFloat()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                outlineAmbientShadowColor = Color.parseColor(COLOR_TEAL)
                outlineSpotShadowColor = Color.parseColor(COLOR_TEAL)
            }
            layoutParams = LinearLayout.LayoutParams(ringSize, ringSize).apply {
                bottomMargin = px(16)
            }
        }
        val hero = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "adb tunnel"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(COLOR_BG))
            }
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(px(HERO_IMAGE_DP), px(HERO_IMAGE_DP), Gravity.CENTER)
        }
        ring.addView(hero)
        card.addView(ring)

        greetingView = TextView(this).apply {
            text = greetingForNow()
            visibility = View.GONE
        }
        card.addView(greetingView)

        card.addView(TextView(this).apply {
            text = "adb tunnel"
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = marginParams(topDp = 2)
        })

        heroSubtitle = TextView(this).apply {
            text = "Support & ADB tunnel"
            visibility = View.GONE
        }
        card.addView(heroSubtitle)
        return card
    }

    private fun buildStatusCard(): LinearLayout {
        val card = createCard()

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = marginParams(bottomDp = 14)
        }
        header.addView(createCardTitle("Assistent-Status").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        statusBadge = createPill("Prüfe…", COLOR_NEUTRAL, COLOR_ON_NEUTRAL).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = px(12) }
        }
        header.addView(statusBadge)
        card.addView(header)

        setupProgressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBackground(COLOR_ROW, radiusDp = 14)
            setPadding(px(14), px(14), px(14), px(14))
            visibility = View.GONE
            layoutParams = marginParams(bottomDp = 10)
        }
        setupProgressRow.addView(ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor(COLOR_TEAL))
            layoutParams = LinearLayout.LayoutParams(px(32), px(32)).apply { marginEnd = px(14) }
        })
        val progressTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        progressTexts.addView(TextView(this).apply {
            text = "Einrichtung läuft…"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
        })
        progressTexts.addView(TextView(this).apply {
            text = "Dein Assistent wird gerade im Hintergrund eingerichtet. " +
                "Das dauert etwa 2–3 Minuten — du kannst dieses Fenster einfach offen lassen."
            textSize = 14f
            setLineSpacing(0f, 1.15f)
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            layoutParams = marginParams(topDp = 4)
        })
        setupProgressRow.addView(progressTexts)
        card.addView(setupProgressRow)

        statusHint = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor(COLOR_TEXT_MUTED))
            setLineSpacing(0f, 1.15f)
            visibility = View.GONE
            layoutParams = marginParams(bottomDp = 10)
        }
        card.addView(statusHint)

        servicesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = marginParams()
        }
        card.addView(servicesContainer)

        heartbeatView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor(COLOR_TEXT_MUTED))
            visibility = View.GONE
            layoutParams = marginParams(topDp = 6)
        }
        card.addView(heartbeatView)
        return card
    }

    private fun buildNextStepsCard(): LinearLayout {
        nextStepsCard = createCard().apply {
            visibility = View.GONE
        }
        nextStepsCard.addView(createCardTitle("Nächste Schritte").apply {
            layoutParams = marginParams(bottomDp = 14)
        })

        agyAuthSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBackground(COLOR_ACTIVE_TINT, radiusDp = 14, strokeHex = COLOR_AMBER, strokeDp = 1)
            setPadding(px(14), px(14), px(14), px(14))
            visibility = View.GONE
            layoutParams = marginParams(bottomDp = 12)
        }
        agyAuthSection.addView(TextView(this).apply {
            text = "Google-Konto für KI-Assistent anmelden"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(COLOR_AMBER_LIGHT))
        })
        agyAuthSection.addView(TextView(this).apply {
            text = "Melde dich einmalig in Termux an, damit dein KI-Assistent antworten kann."
            textSize = 13f
            setLineSpacing(0f, 1.15f)
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            layoutParams = marginParams(topDp = 4, bottomDp = 12)
        })
        agyAuthSection.addView(createButton("Anmeldung öffnen", COLOR_AMBER, COLOR_ON_AMBER).apply {
            setOnClickListener { openTermuxLogin() }
        })
        nextStepsCard.addView(agyAuthSection)

        telegramBtn = createButton("In Telegram öffnen", COLOR_BLUE, COLOR_ON_SOLID).apply {
            visibility = View.GONE
            setOnClickListener { handleTelegramButtonClick() }
        }
        nextStepsCard.addView(telegramBtn)

        profileSetupBtn = createButton("Persönliche Daten einrichten", COLOR_TEAL, COLOR_ON_GREEN).apply {
            visibility = View.GONE
            setOnClickListener { openProfileAndPreferencesDialog() }
        }
        nextStepsCard.addView(profileSetupBtn)

        return nextStepsCard
    }

    private fun buildProfileCard(): LinearLayout {
        profileCard = createCard().apply {
            visibility = View.GONE
        }
        profileCard.addView(createCardTitle("Persönliches & Einstellungen").apply {
            layoutParams = marginParams(bottomDp = 8)
        })
        profileCard.addView(TextView(this).apply {
            text = "Eigene Daten (Name, Anrede, Ort, E-Mail) sowie Sprache, Stil, Ruhezeiten und " +
                "Morgen-Briefing deines Assistenten anpassen."
            textSize = 14f
            setLineSpacing(0f, 1.15f)
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            layoutParams = marginParams(bottomDp = 16)
        })
        profileCard.addView(createButton("Persönliches & Einstellungen", COLOR_BLUE, COLOR_ON_SOLID).apply {
            setOnClickListener { openProfileAndPreferencesDialog() }
        })
        return profileCard
    }

    private fun buildTunnelCard(): LinearLayout {
        tunnelCard = createCard()
        tunnelCard.addView(createCardTitle("Fernwartung & Support").apply {
            layoutParams = marginParams(bottomDp = 14)
        })

        val stateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = marginParams(bottomDp = 16)
        }
        tunnelIcon = TextView(this).apply {
            textSize = 22f
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(px(52), px(52)).apply { marginEnd = px(14) }
        }
        stateRow.addView(tunnelIcon)

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tunnelTitle = TextView(this).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
        }
        texts.addView(tunnelTitle)
        tunnelInactiveView = TextView(this).apply {
            text = "Einmal gestartet, bleibt der Tunnel an — auch nach Neustarts und Updates — " +
                "bis du ihn hier stoppst."
            textSize = 14f
            setLineSpacing(0f, 1.15f)
            setTextColor(Color.parseColor(COLOR_TEXT_MUTED))
            layoutParams = marginParams(topDp = 4)
        }
        texts.addView(tunnelInactiveView)
        tunnelStatusView = TextView(this).apply {
            textSize = 13f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            visibility = View.GONE
            layoutParams = marginParams(topDp = 4)
        }
        texts.addView(tunnelStatusView)
        stateRow.addView(texts)
        tunnelCard.addView(stateRow)

        tunnelTimerView = createPill("", COLOR_AMBER, COLOR_ON_AMBER).apply {
            textSize = 15f
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = px(16) }
        }
        tunnelCard.addView(tunnelTimerView)

        stopTunnelBtn = createButton("Tunnel stoppen", COLOR_RED, COLOR_ON_SOLID).apply {
            visibility = View.GONE
            setOnClickListener { stopTunnel() }
        }
        tunnelCard.addView(stopTunnelBtn)

        startTunnelBtn = createButton("Tunnel starten", COLOR_BLUE, COLOR_ON_SOLID).apply {
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY_SUPPORT)
                    return@setOnClickListener
                }
                startSupportTunnel()
            }
        }
        tunnelCard.addView(startTunnelBtn)
        return tunnelCard
    }

    private fun buildActionRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginParams(topDp = 2)
        }
        refreshBtn = createSecondaryButton("Aktualisieren").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = px(6) }
            setOnClickListener { triggerImmediateStatusFetch() }
        }
        updateBtn = createSecondaryButton("Update prüfen").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = px(6) }
            setOnClickListener { checkForUpdates() }
        }
        row.addView(refreshBtn)
        row.addView(updateBtn)
        return row
    }

    // ---------------------------------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------------------------------

    private fun renderAssistantStatus(snapshot: AssistantStatus.Snapshot) {
        lastSnapshot = snapshot
        refreshBtn.setActionEnabled(true)
        refreshBtn.setTextIfChanged("Aktualisieren")

        if (snapshot.reachable && snapshot.ok) {
            setupInProgress = false
        }
        val showSetupProgress = setupInProgress && !snapshot.reachable
        val look = if (showSetupProgress) {
            StatusLook(
                badge = "Einrichtung",
                badgeBg = COLOR_TEAL,
                badgeFg = COLOR_ON_GREEN,
                subtitle = "Einrichtung läuft…",
                subtitleColor = COLOR_TEAL_LIGHT,
            )
        } else {
            statusLook(snapshot)
        }

        if (statusBadge.text.toString() != look.badge) {
            statusBadge.text = look.badge
            statusBadge.setTextColor(Color.parseColor(look.badgeFg))
            (statusBadge.background as? GradientDrawable)?.setColor(Color.parseColor(look.badgeBg))
        }
        if (heroSubtitle.text.toString() != look.subtitle) {
            heroSubtitle.text = look.subtitle
            heroSubtitle.setTextColor(Color.parseColor(look.subtitleColor))
        }

        setupProgressRow.setVisibleIfChanged(showSetupProgress)

        if (!showSetupProgress && look.hint != null) {
            statusHint.setTextIfChanged(look.hint)
            statusHint.setVisibleIfChanged(true)
        } else {
            statusHint.setVisibleIfChanged(false)
        }

        val services = if (snapshot.reachable) snapshot.services else emptyList()
        val serviceKey = services.map { it.name to it.running }
        if (serviceKey != shownServices) {
            shownServices = serviceKey
            servicesContainer.removeAllViews()
            for (svc in services) servicesContainer.addView(createServiceRow(svc))
            servicesContainer.setVisibleIfChanged(services.isNotEmpty())
        }

        val hb = snapshot.lastHeartbeatAt
        if (snapshot.reachable && !hb.isNullOrBlank()) {
            heartbeatView.setTextIfChanged("Letzter Kontakt: ${formatLastContact(hb)}")
            heartbeatView.setVisibleIfChanged(true)
        } else {
            heartbeatView.setVisibleIfChanged(false)
        }

        renderNextSteps(snapshot)
        val showProfileCard = SHOW_ASSISTANT_CARDS && snapshot.reachable &&
            snapshot.setup?.localApiEnabled == true &&
            LocalApiAuth.hasToken(this)
        profileCard.setVisibleIfChanged(showProfileCard)
    }

    private fun renderNextSteps(snapshot: AssistantStatus.Snapshot) {
        val setup = if (snapshot.reachable) snapshot.setup else null
        val hasLocalApi = setup?.localApiEnabled == true && LocalApiAuth.hasToken(this)
        val botUsername = if (setup?.telegramConfigured == true) {
            AssistantStatus.cleanTelegramUsername(setup.telegramBotUsername)
        } else {
            null
        }
        val telegramUrl = AssistantStatus.telegramBotUrl(botUsername)
        val canClaimTelegram = setup?.telegramConfigured == true && !setup.ownerBound && hasLocalApi
        val showTelegram = telegramUrl != null || canClaimTelegram
        val needsAgyAuth = setup != null && setup.agyInstalled && !setup.agyAuthenticated
        val needsProfileSetup = setup != null && !setup.profileConfigured && hasLocalApi
        val visible = SHOW_ASSISTANT_CARDS && (showTelegram || needsAgyAuth || needsProfileSetup)

        currentTelegramUrl = telegramUrl
        currentTelegramBot = botUsername
        currentCanClaimTelegram = canClaimTelegram
        val nextState = NextStepsState(
            visible = visible,
            telegramBot = botUsername,
            canClaimTelegram = canClaimTelegram,
            needsAgyAuth = needsAgyAuth,
            needsProfileSetup = needsProfileSetup,
        )
        if (nextState == shownNextSteps) return
        shownNextSteps = nextState

        nextStepsCard.setVisibleIfChanged(visible)
        if (!visible) return

        agyAuthSection.setVisibleIfChanged(needsAgyAuth)
        if (needsAgyAuth) {
            setBottomMarginIfChanged(agyAuthSection, if (showTelegram || needsProfileSetup) px(12) else 0)
        }

        if (showTelegram) {
            val label = when {
                canClaimTelegram && botUsername != null -> "Telegram verbinden (@$botUsername)"
                canClaimTelegram -> "Telegram verbinden"
                botUsername != null -> "In Telegram öffnen (@$botUsername)"
                else -> "In Telegram öffnen"
            }
            telegramBtn.setTextIfChanged(label)
            setBottomMarginIfChanged(telegramBtn, if (needsProfileSetup) px(12) else 0)
            telegramBtn.setVisibleIfChanged(true)
        } else {
            telegramBtn.setVisibleIfChanged(false)
        }

        profileSetupBtn.setVisibleIfChanged(needsProfileSetup)
    }

    private fun setBottomMarginIfChanged(view: View, bottomMarginPx: Int) {
        val lp = view.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.bottomMargin != bottomMarginPx) {
            lp.bottomMargin = bottomMarginPx
            view.layoutParams = lp
        }
    }

    private fun getOrCreateApiExecutor(): ExecutorService =
        apiExecutor?.takeUnless { it.isShutdown }
            ?: Executors.newSingleThreadExecutor().also { apiExecutor = it }

    private fun handleTelegramButtonClick() {
        val botUsername = currentTelegramBot
        if (currentCanClaimTelegram) {
            if (claimInFlight) return
            val fallbackPlainUrl = botUsername?.let { "https://t.me/$it" }
            val token = LocalApiAuth.getToken(this)
            if (token == null) {
                if (fallbackPlainUrl != null) {
                    openTelegramUrl(fallbackPlainUrl)
                } else {
                    Toast.makeText(this, "Lokaler Zugriffstoken fehlt.", Toast.LENGTH_LONG).show()
                }
                return
            }
            claimInFlight = true
            telegramBtn.setActionEnabled(false)
            getOrCreateApiExecutor().execute {
                val claim = AssistantProfileClient.requestTelegramClaim(token)
                val targetUrl = resolveTelegramClaimTargetUrl(claim, botUsername)
                runOnUiThread {
                    claimInFlight = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    telegramBtn.setActionEnabled(true)
                    if (targetUrl != null) {
                        openTelegramUrl(targetUrl)
                    } else {
                        val err = if (claim.ok && claim.error.isNullOrBlank()) {
                            "Bot-Link nicht verfügbar (Internetverbindung prüfen)"
                        } else {
                            friendlyApiError(claim.error)
                        }
                        Toast.makeText(this, "Telegram-Verknüpfung fehlgeschlagen: $err", Toast.LENGTH_LONG).show()
                    }
                }
            }
            return
        }
        currentTelegramUrl?.let(::openTelegramUrl)
    }

    private fun openProfileAndPreferencesDialog() {
        if (settingsDialog?.isShowing == true) return
        val initialToken = LocalApiAuth.getToken(this)
        if (initialToken == null) {
            Toast.makeText(this, "Lokaler Zugriffstoken fehlt.", Toast.LENGTH_LONG).show()
            return
        }

        val builder = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
        val dialogContext = builder.context

        val form = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(12), px(20), px(8))
        }

        val statusBanner = TextView(dialogContext).apply {
            text = "Lade aktuelle Einstellungen…"
            textSize = 13f
            setTextColor(Color.parseColor(COLOR_ACCENT_INFO))
            layoutParams = marginParams(bottomDp = 12)
        }
        form.addView(statusBanner)

        form.addView(createDialogSectionHeader(dialogContext, "Eigene Daten", topDp = 0))
        val ownerNameInput = addLabeledEditText(
            form,
            dialogContext,
            label = "Name",
            hint = "Vor- und Nachname",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS,
            maxLength = 80,
        )
        val preferredAddressInput = addLabeledEditText(
            form,
            dialogContext,
            label = "Anrede / Rufname",
            hint = "Wie soll dein Assistent dich nennen?",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS,
            maxLength = 60,
        )
        val cityInput = addLabeledEditText(
            form,
            dialogContext,
            label = "Ort",
            hint = "z. B. Bern",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS,
            maxLength = 80,
        )
        val emailInput = addLabeledEditText(
            form,
            dialogContext,
            label = "E-Mail",
            hint = "name@beispiel.ch",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            maxLength = 120,
        )

        form.addView(createDialogSectionHeader(dialogContext, "Vorlieben", topDp = 14))
        val assistantNameInput = addLabeledEditText(
            form,
            dialogContext,
            label = "Name des Assistenten",
            hint = AssistantProfileClient.DEFAULT_ASSISTANT_NAME,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS,
            maxLength = 60,
        )
        val languageSpinner = addLabeledSpinner(form, dialogContext, "Sprache", LANGUAGE_OPTIONS)
        val addressFormSpinner = addLabeledSpinner(form, dialogContext, "Anredeform", ADDRESS_FORM_OPTIONS)
        val verbositySpinner = addLabeledSpinner(form, dialogContext, "Stil", VERBOSITY_OPTIONS)

        val quietRow = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginParams(bottomDp = 10)
        }
        val quietStartCol = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = px(6) }
        }
        val quietEndCol = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = px(6) }
        }
        val quietStartInput = addLabeledEditText(
            quietStartCol,
            dialogContext,
            label = "Ruhezeit von",
            hint = "HH:MM (22:00)",
            inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME,
            maxLength = 5,
            bottomDp = 0,
        )
        val quietEndInput = addLabeledEditText(
            quietEndCol,
            dialogContext,
            label = "Ruhezeit bis",
            hint = "HH:MM (07:00)",
            inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME,
            maxLength = 5,
            bottomDp = 0,
        )
        quietRow.addView(quietStartCol)
        quietRow.addView(quietEndCol)
        form.addView(quietRow)

        val briefingInput = addLabeledEditText(
            form,
            dialogContext,
            label = "Morgen-Briefing",
            hint = "HH:MM (z. B. 07:30, leer = aus)",
            inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME,
            maxLength = 5,
        )
        val autonomySpinner = addLabeledSpinner(form, dialogContext, "Autonomie", AUTONOMY_OPTIONS)

        val editableControls = listOf<View>(
            ownerNameInput,
            preferredAddressInput,
            cityInput,
            emailInput,
            assistantNameInput,
            languageSpinner,
            addressFormSpinner,
            verbositySpinner,
            quietStartInput,
            quietEndInput,
            briefingInput,
            autonomySpinner,
        )
        fun setControlsEnabled(enabled: Boolean) {
            for (v in editableControls) v.isEnabled = enabled
        }
        setControlsEnabled(false)

        val scroll = ScrollView(dialogContext).apply {
            isFillViewport = false
            addView(form)
        }

        var loadedProfile: AssistantProfileClient.Profile? = null

        val dialog = builder
            .setTitle("Persönliches & Einstellungen")
            .setView(scroll)
            .setNegativeButton("Abbrechen", null)
            .setPositiveButton("Speichern", null)
            .create()
        dialog.setOnDismissListener {
            if (settingsDialog === dialog) settingsDialog = null
        }
        dialog.setOnShowListener {
            dialog.window?.apply {
                setBackgroundDrawable(roundedBackground(COLOR_CARD, CARD_RADIUS_DP, strokeHex = COLOR_CARD_BORDER))
                clearFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                )
                @Suppress("DEPRECATION")
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
                isAllCaps = false
                setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            }
            val saveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                isAllCaps = false
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(COLOR_TEAL_LIGHT))
            }
            saveBtn.setActionEnabled(false)

            getOrCreateApiExecutor().execute {
                val profileRes = AssistantProfileClient.fetchProfile(initialToken)
                val prefsRes = AssistantProfileClient.fetchPreferences(initialToken)
                runOnUiThread {
                    if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                    if (!profileRes.ok || !prefsRes.ok) {
                        val err = friendlyApiError(profileRes.error ?: prefsRes.error)
                        val msg = "Laden fehlgeschlagen: $err"
                        statusBanner.setTextColor(Color.parseColor(COLOR_RED_LIGHT))
                        statusBanner.text = msg
                        statusBanner.visibility = View.VISIBLE
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }

                    val p = profileRes.value ?: AssistantProfileClient.Profile()
                    val pr = prefsRes.value ?: AssistantProfileClient.Preferences()
                    loadedProfile = p

                    ownerNameInput.setText(p.ownerName)
                    preferredAddressInput.setText(p.preferredAddress)
                    cityInput.setText(p.city)
                    emailInput.setText(p.email)

                    assistantNameInput.setText(pr.assistantName)
                    selectSpinnerOption(languageSpinner, LANGUAGE_OPTIONS, pr.language)
                    selectSpinnerOption(addressFormSpinner, ADDRESS_FORM_OPTIONS, pr.addressForm)
                    selectSpinnerOption(verbositySpinner, VERBOSITY_OPTIONS, pr.verbosity)
                    quietStartInput.setText(pr.quietHoursStart)
                    quietEndInput.setText(pr.quietHoursEnd)
                    briefingInput.setText(pr.briefingTime)
                    selectSpinnerOption(autonomySpinner, AUTONOMY_OPTIONS, pr.autonomy)

                    statusBanner.visibility = View.GONE
                    setControlsEnabled(true)
                    saveBtn.setActionEnabled(true)
                }
            }

            saveBtn.setOnClickListener {
                val token = LocalApiAuth.getToken(this)
                if (token == null) {
                    Toast.makeText(this, "Lokaler Zugriffstoken fehlt.", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }

                val emailVal = emailInput.text.toString().trim()
                if (!isValidOptionalEmail(emailVal)) {
                    val msg = "Bitte eine gültige E-Mail-Adresse eingeben oder leer lassen."
                    statusBanner.setTextColor(Color.parseColor(COLOR_RED_LIGHT))
                    statusBanner.text = msg
                    statusBanner.visibility = View.VISIBLE
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }

                val quietStart = normalizeTimeInput(quietStartInput.text.toString())
                val quietEnd = normalizeTimeInput(quietEndInput.text.toString())
                val briefing = normalizeTimeInput(briefingInput.text.toString())
                for ((fieldLabel, timeVal) in listOf(
                    "Ruhezeit von" to quietStart,
                    "Ruhezeit bis" to quietEnd,
                    "Morgen-Briefing" to briefing,
                )) {
                    if (!isValidOptionalTime24h(timeVal)) {
                        val msg = "$fieldLabel bitte im Format HH:MM eingeben (z. B. 07:30)."
                        statusBanner.setTextColor(Color.parseColor(COLOR_RED_LIGHT))
                        statusBanner.text = msg
                        statusBanner.visibility = View.VISIBLE
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                }
                if (!hasCompleteQuietHoursRange(quietStart, quietEnd)) {
                    val msg = "Bitte Ruhezeit von und bis gemeinsam angeben oder beide leer lassen."
                    statusBanner.setTextColor(Color.parseColor(COLOR_RED_LIGHT))
                    statusBanner.text = msg
                    statusBanner.visibility = View.VISIBLE
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }

                val baseProfile = loadedProfile ?: AssistantProfileClient.Profile()
                val nextProfile = baseProfile.copy(
                    ownerName = ownerNameInput.text.toString().trim(),
                    preferredAddress = preferredAddressInput.text.toString().trim(),
                    city = cityInput.text.toString().trim(),
                    email = emailVal,
                )
                val nextPrefs = AssistantProfileClient.Preferences(
                    assistantName = assistantNameInput.text.toString().trim()
                        .ifEmpty { AssistantProfileClient.DEFAULT_ASSISTANT_NAME },
                    language = selectedSpinnerValue(languageSpinner, LANGUAGE_OPTIONS),
                    addressForm = selectedSpinnerValue(addressFormSpinner, ADDRESS_FORM_OPTIONS),
                    verbosity = selectedSpinnerValue(verbositySpinner, VERBOSITY_OPTIONS),
                    quietHoursStart = quietStart,
                    quietHoursEnd = quietEnd,
                    briefingTime = briefing,
                    autonomy = selectedSpinnerValue(autonomySpinner, AUTONOMY_OPTIONS),
                )

                saveBtn.setActionEnabled(false)
                setControlsEnabled(false)
                statusBanner.setTextColor(Color.parseColor(COLOR_ACCENT_INFO))
                statusBanner.text = "Speichere…"
                statusBanner.visibility = View.VISIBLE

                getOrCreateApiExecutor().execute {
                    val savedProfileRes = AssistantProfileClient.saveProfile(token, nextProfile)
                    val savedPrefsRes = if (savedProfileRes.ok) {
                        AssistantProfileClient.savePreferences(token, nextPrefs)
                    } else {
                        null
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (savedProfileRes.ok && savedPrefsRes?.ok == true) {
                            Toast.makeText(this, "Gespeichert", Toast.LENGTH_SHORT).show()
                            if (dialog.isShowing) dialog.dismiss()
                            triggerImmediateStatusFetch()
                        } else {
                            if (savedProfileRes.ok && savedProfileRes.value != null) {
                                loadedProfile = savedProfileRes.value
                            }
                            val err = friendlyApiError(savedProfileRes.error ?: savedPrefsRes?.error)
                            val msg = "Speichern fehlgeschlagen: $err"
                            if (dialog.isShowing) {
                                statusBanner.setTextColor(Color.parseColor(COLOR_RED_LIGHT))
                                statusBanner.text = msg
                                statusBanner.visibility = View.VISIBLE
                                setControlsEnabled(true)
                                saveBtn.setActionEnabled(true)
                            }
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
        settingsDialog = dialog
        dialog.show()
    }

    private fun createDialogSectionHeader(context: Context, title: String, topDp: Int): TextView =
        TextView(context).apply {
            text = title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(COLOR_TEAL_LIGHT))
            layoutParams = marginParams(topDp = topDp, bottomDp = 8)
        }

    private fun addLabeledEditText(
        container: LinearLayout,
        context: Context,
        label: String,
        hint: String,
        inputType: Int,
        maxLength: Int,
        bottomDp: Int = 10,
    ): EditText {
        container.addView(TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            layoutParams = marginParams(bottomDp = 4)
        })
        val input = EditText(context).apply {
            this.hint = hint
            this.inputType = inputType
            isSingleLine = true
            textSize = 15f
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setHintTextColor(Color.parseColor(COLOR_TEXT_MUTED))
            filters = arrayOf(InputFilter.LengthFilter(maxLength))
            background = roundedBackground(COLOR_ROW, radiusDp = 12, strokeHex = COLOR_CARD_BORDER)
            setPadding(px(12), px(10), px(12), px(10))
            layoutParams = marginParams(bottomDp = bottomDp)
        }
        container.addView(input)
        return input
    }

    private fun addLabeledSpinner(
        container: LinearLayout,
        context: Context,
        label: String,
        options: List<SelectOption>,
        bottomDp: Int = 10,
    ): Spinner {
        container.addView(TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            layoutParams = marginParams(bottomDp = 4)
        })
        val labels = options.map { it.label }
        val adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_item, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                ((convertView as? TextView) ?: TextView(context)).apply {
                    text = getItem(position).orEmpty()
                    textSize = 15f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
                    setPadding(px(12), px(10), px(28), px(10))
                }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                ((convertView as? TextView) ?: TextView(context)).apply {
                    text = getItem(position).orEmpty()
                    textSize = 15f
                    setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
                    setBackgroundColor(Color.parseColor(COLOR_CARD))
                    setPadding(px(16), px(13), px(16), px(13))
                }
        }
        val wrapper = FrameLayout(context).apply {
            background = roundedBackground(COLOR_ROW, radiusDp = 12, strokeHex = COLOR_CARD_BORDER)
            layoutParams = marginParams(bottomDp = bottomDp)
        }
        val spinner = Spinner(context).apply {
            this.adapter = adapter
            background = null
            setPopupBackgroundDrawable(roundedBackground(COLOR_CARD, radiusDp = 12, strokeHex = COLOR_CARD_BORDER))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        wrapper.addView(spinner)
        wrapper.addView(TextView(context).apply {
            text = "▾"
            textSize = 14f
            setTextColor(Color.parseColor(COLOR_TEAL_LIGHT))
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL,
            ).apply { marginEnd = px(12) }
        })
        container.addView(wrapper)
        return spinner
    }

    private fun selectSpinnerOption(spinner: Spinner, options: List<SelectOption>, value: String) {
        val idx = options.indexOfFirst { it.value == value }
        if (idx >= 0) spinner.setSelection(idx)
    }

    private fun selectedSpinnerValue(spinner: Spinner, options: List<SelectOption>): String {
        val idx = spinner.selectedItemPosition
        return options.getOrNull(idx)?.value ?: options.first().value
    }

    private fun openTelegramUrl(url: String) {
        val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!tryStartActivity(viewIntent)) {
            Toast.makeText(this, "Keine App zum Öffnen von Telegram gefunden.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openTermuxLogin() {
        val explicit = Intent().apply {
            setClassName(TERMUX_PACKAGE, TERMUX_ACTIVITY)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = tryStartActivity(explicit) ||
            packageManager.getLaunchIntentForPackage(TERMUX_PACKAGE)?.let(::tryStartActivity) == true
        if (!launched) {
            Toast.makeText(this, "Termux ist auf diesem Gerät nicht installiert.", Toast.LENGTH_LONG).show()
        }
    }

    private fun tryStartActivity(launchIntent: Intent): Boolean = try {
        startActivity(launchIntent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun statusLook(snapshot: AssistantStatus.Snapshot): StatusLook = when {
        !snapshot.reachable -> StatusLook(
            badge = "Nicht aktiv",
            badgeBg = COLOR_NEUTRAL,
            badgeFg = COLOR_ON_NEUTRAL,
            subtitle = "Gerade nicht aktiv",
            subtitleColor = COLOR_TEXT_SECONDARY,
            hint = "Der Assistent auf diesem Gerät antwortet noch nicht.",
        )
        snapshot.state == "running" && snapshot.ok ->
            StatusLook("Läuft", COLOR_GREEN, COLOR_ON_GREEN, "Alles bereit und für dich da", COLOR_TEAL_LIGHT)
        snapshot.state == "running" ->
            StatusLook("Eingeschränkt", COLOR_AMBER, COLOR_ON_AMBER, "Läuft, aber nicht ganz rund", COLOR_AMBER_LIGHT)
        snapshot.state == "starting" ->
            StatusLook("Startet…", COLOR_AMBER, COLOR_ON_AMBER, "Startet gerade…", COLOR_AMBER_LIGHT)
        snapshot.state == "offline" ->
            StatusLook("Offline", COLOR_AMBER, COLOR_ON_AMBER, "Wartet auf Verbindung", COLOR_AMBER_LIGHT)
        snapshot.state == "revoked" ->
            StatusLook("Gesperrt", COLOR_RED, COLOR_ON_SOLID, "Zugang ist gesperrt", COLOR_RED_LIGHT)
        snapshot.state == "stopping" ->
            StatusLook("Wird gestoppt…", COLOR_AMBER, COLOR_ON_AMBER, "Macht gerade Pause…", COLOR_AMBER_LIGHT)
        else -> StatusLook(
            badge = snapshot.state.ifEmpty { "Unbekannt" },
            badgeBg = COLOR_AMBER,
            badgeFg = COLOR_ON_AMBER,
            subtitle = "Ich schaue gerade nach dem Rechten…",
            subtitleColor = COLOR_AMBER_LIGHT,
        )
    }

    private fun renderTunnelCard() {
        val running = TunnelService.running
        if (running != shownTunnelRunning) {
            shownTunnelRunning = running
            if (running) {
                tunnelCard.background =
                    roundedBackground(COLOR_ACTIVE_TINT, CARD_RADIUS_DP, strokeHex = COLOR_AMBER, strokeDp = 2)
                tunnelIcon.text = "🎧"
                tunnelIcon.background = roundedBackground(COLOR_AMBER_DEEP, radiusDp = 999)
                tunnelTitle.text = "Fernwartung aktiv"
                tunnelTitle.setTextColor(Color.parseColor(COLOR_AMBER_LIGHT))
                tunnelInactiveView.visibility = View.GONE
                tunnelStatusView.visibility = View.VISIBLE
                stopTunnelBtn.visibility = View.VISIBLE
                startTunnelBtn.visibility = View.GONE
            } else {
                tunnelCard.background = cardBackground()
                tunnelIcon.text = "🔒"
                tunnelIcon.background = roundedBackground(COLOR_CALM_TILE, radiusDp = 999)
                tunnelTitle.text = "Fernwartung ist aus — dein Gerät bleibt privat."
                tunnelTitle.setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
                tunnelInactiveView.visibility = View.VISIBLE
                tunnelStatusView.visibility = View.GONE
                tunnelTimerView.visibility = View.GONE
                stopTunnelBtn.visibility = View.GONE
                startTunnelBtn.visibility = View.VISIBLE
            }
        }
        if (!running) return

        tunnelStatusView.setTextIfChanged(TunnelService.status)
        val stopAt = TunnelService.autoStopAtMs
        if (stopAt > 0L) {
            val remainingMs = (stopAt - System.currentTimeMillis()).coerceAtLeast(0L)
            tunnelTimerView.setTextIfChanged("Noch ${AssistantStatus.formatRemaining(remainingMs)}")
            tunnelTimerView.visibility = View.VISIBLE
        } else {
            tunnelTimerView.visibility = View.GONE
        }
    }

    private fun checkForUpdates() {
        updateBtn.setActionEnabled(false)
        actionStatusView.visibility = View.VISIBLE
        actionStatusView.text = "Prüfe auf neue Version…"
        val exec = updateExecutor ?: Executors.newSingleThreadExecutor().also { updateExecutor = it }
        exec.execute {
            val current = SelfUpdater.currentVersionCode(this)
            val latest = try {
                SelfUpdater.fetchLatestRelease()
            } catch (_: Exception) {
                null
            }
            if (latest == null) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    actionStatusView.text = "Update-Check fehlgeschlagen."
                    updateBtn.setActionEnabled(true)
                }
                return@execute
            }
            if (!SelfUpdater.isUpdateAvailable(current, latest.versionCode)) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    actionStatusView.text = "Alles aktuell (Version 1.0.$current)."
                    updateBtn.setActionEnabled(true)
                }
                return@execute
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    actionStatusView.text = "Lade Version ${latest.versionName}…"
                }
            }
            val err = SelfUpdater.downloadAndInstall(this, latest)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                actionStatusView.text =
                    if (err == null) "Update bereit – bitte bestätigen." else "Update-Fehler: $err"
                updateBtn.setActionEnabled(true)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // View factories
    // ---------------------------------------------------------------------------------------------

    private fun createCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = cardBackground()
        setPadding(px(20), px(20), px(20), px(20))
        layoutParams = marginParams(bottomDp = CARD_GAP_DP)
    }

    private fun cardBackground(): GradientDrawable =
        roundedBackground(COLOR_CARD, CARD_RADIUS_DP, strokeHex = COLOR_CARD_BORDER)

    private fun createCardTitle(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 17f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
        layoutParams = marginParams()
    }

    private fun createPill(label: String, bgHex: String, fgHex: String): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        setTextColor(Color.parseColor(fgHex))
        background = roundedBackground(bgHex, radiusDp = 999)
        setPadding(px(12), px(5), px(12), px(5))
    }

    /** One service in its own soft inner row: status dot, everyday name, and an Aktiv/Aus tag. */
    private fun createServiceRow(svc: AssistantStatus.ServiceState): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBackground(COLOR_ROW, radiusDp = 14)
            setPadding(px(14), px(11), px(12), px(11))
            layoutParams = marginParams(bottomDp = 8)
        }
        row.addView(View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(if (svc.running) COLOR_GREEN else COLOR_NEUTRAL))
            }
            layoutParams = LinearLayout.LayoutParams(px(10), px(10)).apply { marginEnd = px(12) }
        })
        row.addView(TextView(this).apply {
            text = AssistantStatus.friendlyServiceName(svc.name)
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor(if (svc.running) COLOR_TEXT_PRIMARY else COLOR_TEXT_MUTED))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val tag = if (svc.running) {
            createPill("Aktiv", COLOR_TAG_ON_BG, COLOR_TAG_ON_FG)
        } else {
            createPill("Aus", COLOR_TAG_OFF_BG, COLOR_TAG_OFF_FG)
        }
        tag.textSize = 12f
        tag.setPadding(px(10), px(3), px(10), px(3))
        row.addView(tag)
        return row
    }

    private fun createButton(label: String, bgHex: String, fgHex: String): Button =
        Button(this).apply {
            text = label
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(fgHex))
            isAllCaps = false
            stateListAnimator = null
            minHeight = px(54)
            minimumHeight = px(54)
            background = rippleBackground(bgHex, radiusDp = 16)
            setPadding(px(18), px(14), px(18), px(14))
            layoutParams = marginParams()
        }

    private fun createSecondaryButton(label: String): Button = Button(this).apply {
        text = label
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
        isAllCaps = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        stateListAnimator = null
        minHeight = px(48)
        minimumHeight = px(48)
        minWidth = 0
        minimumWidth = 0
        background = rippleBackground(COLOR_CARD, radiusDp = 999, strokeHex = COLOR_SECONDARY_BORDER)
        setPadding(px(12), px(12), px(12), px(12))
    }

    private fun rippleBackground(bgHex: String, radiusDp: Int, strokeHex: String? = null): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(Color.parseColor(COLOR_RIPPLE)),
            roundedBackground(bgHex, radiusDp, strokeHex),
            null,
        )

    private fun roundedBackground(
        colorHex: String,
        radiusDp: Int,
        strokeHex: String? = null,
        strokeDp: Int = 1,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = px(radiusDp).toFloat()
        setColor(Color.parseColor(colorHex))
        if (strokeHex != null) setStroke(px(strokeDp), Color.parseColor(strokeHex))
    }

    private fun marginParams(topDp: Int = 0, bottomDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = px(topDp)
            bottomMargin = px(bottomDp)
        }

    private fun Button.setActionEnabled(enabled: Boolean) {
        if (isEnabled == enabled) return
        isEnabled = enabled
        alpha = if (enabled) 1f else 0.55f
    }

    /** Skips no-op updates: each redraw costs a visible refresh on e-ink panels. */
    private fun TextView.setTextIfChanged(value: String) {
        if (text.toString() != value) text = value
    }

    private fun View.setVisibleIfChanged(visible: Boolean) {
        val target = if (visible) View.VISIBLE else View.GONE
        if (visibility != target) visibility = target
    }

    private fun px(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun greetingForNow(): String = when (LocalTime.now().hour) {
        in 5..10 -> "Guten Morgen"
        in 11..16 -> "Schön, dass du da bist"
        in 17..21 -> "Guten Abend"
        else -> "Hallo"
    }

    private fun formatLastContact(raw: String): String = try {
        val zone = ZoneId.systemDefault()
        val at = Instant.parse(raw).atZone(zone)
        val today = LocalDate.now(zone)
        val time = TIME_FORMATTER.format(at)
        when (at.toLocalDate()) {
            today -> "heute, $time Uhr"
            today.minusDays(1) -> "gestern, $time Uhr"
            else -> "${DATE_FORMATTER.format(at)}, $time Uhr"
        }
    } catch (_: Exception) {
        raw
    }

    private data class SelectOption(
        val value: String,
        val label: String,
    )

    private data class NextStepsState(
        val visible: Boolean,
        val telegramBot: String?,
        val canClaimTelegram: Boolean,
        val needsAgyAuth: Boolean,
        val needsProfileSetup: Boolean,
    )

    private data class StatusLook(
        val badge: String,
        val badgeBg: String,
        val badgeFg: String,
        val subtitle: String,
        val subtitleColor: String,
        val hint: String? = null,
    )

    /** Fills the width up to [maxWidthPx]; the ScrollView's gravity centers it beyond that. */
    private class MaxWidthLinearLayout(context: Context, private val maxWidthPx: Int) : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val available = View.MeasureSpec.getSize(widthMeasureSpec)
            val spec = if (available > maxWidthPx) {
                View.MeasureSpec.makeMeasureSpec(maxWidthPx, View.MeasureSpec.EXACTLY)
            } else {
                widthMeasureSpec
            }
            super.onMeasure(spec, heightMeasureSpec)
        }
    }

    companion object {
        const val EXTRA_SETUP_IN_PROGRESS = "setupInProgress"
        const val EXTRA_LOCAL_API_TOKEN = "localApiToken"

        @Suppress("UNUSED_PARAMETER")
        internal fun shouldRunHeadless(
            hasIntent: Boolean,
            action: String?,
            hasLauncherCategory: Boolean,
            hasRemotePortExtra: Boolean,
            hasPairCodeExtra: Boolean,
            hasSetupInProgressExtra: Boolean,
            hasLocalApiTokenExtra: Boolean = false,
        ): Boolean =
            !hasIntent ||
                hasRemotePortExtra ||
                hasPairCodeExtra ||
                action == UsbManager.ACTION_USB_DEVICE_ATTACHED ||
                (!hasSetupInProgressExtra &&
                    (action != Intent.ACTION_MAIN || !hasLauncherCategory))

        private val EMAIL_REGEX = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
        private val TIME_24H_REGEX = Regex("^([01]\\d|2[0-3]):[0-5]\\d$")
        private val SINGLE_DIGIT_HOUR_REGEX = Regex("^(\\d):([0-5]\\d)$")
        private val TELEGRAM_DEEP_LINK_REGEX =
            Regex("^https://t\\.me/[A-Za-z0-9_]{3,64}(?:\\?start=[A-Za-z0-9_-]{1,64})?$")

        internal fun isValidOptionalEmail(value: String): Boolean =
            value.isEmpty() || EMAIL_REGEX.matches(value)

        internal fun isValidOptionalTime24h(value: String): Boolean =
            value.isEmpty() || TIME_24H_REGEX.matches(value)

        internal fun hasCompleteQuietHoursRange(start: String, end: String): Boolean =
            start.isEmpty() == end.isEmpty()

        internal fun normalizeTimeInput(raw: String): String {
            val trimmed = raw.trim()
            val singleHour = SINGLE_DIGIT_HOUR_REGEX.matchEntire(trimmed)
            return if (singleHour != null) {
                "0${singleHour.groupValues[1]}:${singleHour.groupValues[2]}"
            } else {
                trimmed
            }
        }

        internal fun isValidTelegramDeepLink(url: String?): Boolean =
            url != null && TELEGRAM_DEEP_LINK_REGEX.matches(url)

        internal fun resolveTelegramClaimTargetUrl(
            claim: AssistantProfileClient.ClaimResult,
            fallbackBotUsername: String?,
        ): String? {
            val deepLink = claim.deepLink?.trim()
            if (claim.ok && isValidTelegramDeepLink(deepLink)) {
                return deepLink
            }
            return AssistantStatus.cleanTelegramUsername(fallbackBotUsername)?.let { "https://t.me/$it" }
        }

        internal fun friendlyApiError(raw: String?): String = when (val trimmed = raw?.trim().orEmpty()) {
            "" -> "Unbekannter Fehler"
            "unauthorized", "HTTP 401" -> "Zugriff nicht autorisiert"
            "local_api_disabled" -> "Lokale Schnittstelle nicht aktiv"
            "network_error", "empty_response" -> "Assistent lokal nicht erreichbar"
            "invalid_json" -> "Ungültige Antwort vom Assistenten"
            "request_failed" -> "Anfrage fehlgeschlagen"
            "telegram_not_configured" -> "Telegram ist noch nicht eingerichtet"
            else -> trimmed
        }

        private val LANGUAGE_OPTIONS = listOf(
            SelectOption("auto", "Automatisch"),
            SelectOption("de", "Deutsch"),
            SelectOption("en", "Englisch"),
            SelectOption("fr", "Französisch"),
            SelectOption("it", "Italienisch"),
        )
        private val ADDRESS_FORM_OPTIONS = listOf(
            SelectOption("du", "Per Du"),
            SelectOption("sie", "Per Sie"),
            SelectOption("auto", "Automatisch"),
        )
        private val VERBOSITY_OPTIONS = listOf(
            SelectOption("concise", "Kurz & prägnant"),
            SelectOption("balanced", "Ausgewogen"),
            SelectOption("detailed", "Ausführlich"),
        )
        private val AUTONOMY_OPTIONS = listOf(
            SelectOption("ask", "Nachfragen"),
            SelectOption("balanced", "Ausgewogen"),
            SelectOption("proactive", "Proaktiv"),
        )

        private const val TERMUX_PACKAGE = "com.termux"
        private const val TERMUX_ACTIVITY = "com.termux.app.TermuxActivity"

        private const val REQ_NOTIFY_HEADLESS = 1
        const val REQ_NOTIFY_SUPPORT = 2
        const val STATUS_POLL_INTERVAL_S = 4L
        const val TUNNEL_REFRESH_MS = 1_000L
        const val QUICK_REFRESH_DELAY_MS = 150L
        // The assistant status, next-steps and profile cards are stripped from the main screen.
        private const val SHOW_ASSISTANT_CARDS = false

        const val MAX_CONTENT_WIDTH_DP = 560
        const val HERO_IMAGE_DP = 112
        const val CARD_RADIUS_DP = 20
        const val CARD_GAP_DP = 16

        // Surfaces: midnight navy, matching the hero illustration's own background.
        const val COLOR_BG = "#0F172A"
        const val COLOR_CARD = "#162033"
        const val COLOR_HERO_TOP = "#1B3150"
        const val COLOR_CARD_BORDER = "#334155"
        const val COLOR_ROW = "#1E293B"
        const val COLOR_SECONDARY_BORDER = "#475569"
        const val COLOR_ACTIVE_TINT = "#2A2112"
        const val COLOR_CALM_TILE = "#1E3A5F"
        const val COLOR_RIPPLE = "#40FFFFFF"
        const val COLOR_GLOW_FILL = "#262DD4BF"
        const val COLOR_GLOW_RING = "#B35EEAD4"

        // Text.
        const val COLOR_TEXT_PRIMARY = "#F1F5F9"
        const val COLOR_TEXT_SECONDARY = "#CBD5E1"
        const val COLOR_TEXT_MUTED = "#94A3B8"
        const val COLOR_ACCENT_INFO = "#93C5FD"

        // Saturated status colors paired with high-contrast text, so they hold up on color e-ink.
        const val COLOR_TEAL = "#2DD4BF"
        const val COLOR_TEAL_LIGHT = "#5EEAD4"
        const val COLOR_GREEN = "#22C55E"
        const val COLOR_ON_GREEN = "#052E16"
        const val COLOR_AMBER = "#F59E0B"
        const val COLOR_AMBER_LIGHT = "#FCD34D"
        const val COLOR_AMBER_DEEP = "#78350F"
        const val COLOR_ON_AMBER = "#1F1300"
        const val COLOR_RED = "#DC2626"
        const val COLOR_RED_LIGHT = "#FCA5A5"
        const val COLOR_BLUE = "#2563EB"
        const val COLOR_NEUTRAL = "#64748B"
        const val COLOR_ON_NEUTRAL = "#FFFFFF"
        const val COLOR_ON_SOLID = "#FFFFFF"
        const val COLOR_TAG_ON_BG = "#14532D"
        const val COLOR_TAG_ON_FG = "#86EFAC"
        const val COLOR_TAG_OFF_BG = "#334155"
        const val COLOR_TAG_OFF_FG = "#CBD5E1"

        val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.GERMANY)
        val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.GERMANY)
    }
}
