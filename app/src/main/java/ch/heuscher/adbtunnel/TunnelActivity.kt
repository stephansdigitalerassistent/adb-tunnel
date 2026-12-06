package ch.heuscher.adbtunnel

import android.Manifest
import android.app.Activity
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
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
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
 * Launcher status dashboard ("Dein Assistent") and headless automation entry point.
 *
 * When launched normally from the launcher icon, shows a hero greeting, the local assistant status
 * from [AssistantStatus], an on-demand 30-minute remote-support tunnel toggle (off by default across
 * reboots), and refresh/update actions. Built from plain framework views, capped at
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
    private var currentTelegramUrl: String? = null
    private var shownNextSteps: NextStepsState? = null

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
        if (setupInProgress) {
            renderAssistantStatus(AssistantStatus.unreachable())
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(EXTRA_SETUP_IN_PROGRESS, setupInProgress)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyRemotePortExtra(intent)
        checkUsbRescue()
        if (isHeadlessLaunch(intent)) {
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
        if (hasSetupExtra) {
            // Avoid flashing stale "Nicht aktiv" right before onResume()'s immediate /status poll completes.
            if (setupInProgress || lastSnapshot?.reachable == true) {
                renderAssistantStatus(lastSnapshot ?: AssistantStatus.unreachable())
            }
            if (resumed) triggerImmediateStatusFetch()
        }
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
        greetingView.setTextIfChanged(greetingForNow())
        renderTunnelCard()
        uiHandler.removeCallbacks(tunnelRefreshRunnable)
        uiHandler.postDelayed(tunnelRefreshRunnable, TUNNEL_REFRESH_MS)
        startStatusPolling()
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
        updateExecutor?.shutdownNow()
        updateExecutor = null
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
        TunnelService.startTimed(this, SUPPORT_DURATION_MS)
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
        content.addView(buildStatusCard())
        content.addView(buildNextStepsCard())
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
            outlineAmbientShadowColor = Color.parseColor(COLOR_TEAL)
            outlineSpotShadowColor = Color.parseColor(COLOR_TEAL)
            layoutParams = LinearLayout.LayoutParams(ringSize, ringSize).apply {
                bottomMargin = px(16)
            }
        }
        val hero = ImageView(this).apply {
            setImageResource(R.drawable.assistant_hero)
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Dein Assistent"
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
            textSize = 14f
            letterSpacing = 0.04f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.parseColor(COLOR_TEAL_LIGHT))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        card.addView(greetingView)

        card.addView(TextView(this).apply {
            text = "Dein Assistent"
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = marginParams(topDp = 2)
        })

        heroSubtitle = TextView(this).apply {
            text = "Einen Moment, ich schaue kurz nach…"
            textSize = 16f
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = marginParams(topDp = 6)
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
            setOnClickListener { currentTelegramUrl?.let(::openTelegramUrl) }
        }
        nextStepsCard.addView(telegramBtn)

        return nextStepsCard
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
            text = "Nur wenn du sie hier startest, kann dir der Support helfen — " +
                "nach 30 Minuten schaltet sie sich von selbst aus."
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

        stopTunnelBtn = createButton("Fernwartung beenden", COLOR_RED, COLOR_ON_SOLID).apply {
            visibility = View.GONE
            setOnClickListener { stopTunnel() }
        }
        tunnelCard.addView(stopTunnelBtn)

        startTunnelBtn = createButton("Fernwartung starten (30 Min.)", COLOR_BLUE, COLOR_ON_SOLID).apply {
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
    }

    private fun renderNextSteps(snapshot: AssistantStatus.Snapshot) {
        val setup = if (snapshot.reachable) snapshot.setup else null
        val botUsername = if (setup?.telegramConfigured == true) {
            AssistantStatus.cleanTelegramUsername(setup.telegramBotUsername)
        } else {
            null
        }
        val telegramUrl = AssistantStatus.telegramBotUrl(botUsername)
        val needsAgyAuth = setup != null && setup.agyInstalled && !setup.agyAuthenticated
        val visible = telegramUrl != null || needsAgyAuth

        currentTelegramUrl = telegramUrl
        val nextState = NextStepsState(visible = visible, telegramBot = botUsername, needsAgyAuth = needsAgyAuth)
        if (nextState == shownNextSteps) return
        shownNextSteps = nextState

        nextStepsCard.setVisibleIfChanged(visible)
        if (!visible) return

        agyAuthSection.setVisibleIfChanged(needsAgyAuth)
        if (needsAgyAuth) {
            val wantBottomMargin = if (telegramUrl != null) px(12) else 0
            val lp = agyAuthSection.layoutParams as? LinearLayout.LayoutParams
            if (lp != null && lp.bottomMargin != wantBottomMargin) {
                lp.bottomMargin = wantBottomMargin
                agyAuthSection.layoutParams = lp
            }
        }

        if (telegramUrl != null && botUsername != null) {
            telegramBtn.setTextIfChanged("In Telegram öffnen (@$botUsername)")
            telegramBtn.setVisibleIfChanged(true)
        } else {
            telegramBtn.setVisibleIfChanged(false)
        }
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

    private data class NextStepsState(
        val visible: Boolean,
        val telegramBot: String?,
        val needsAgyAuth: Boolean,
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

        internal fun shouldRunHeadless(
            hasIntent: Boolean,
            action: String?,
            hasLauncherCategory: Boolean,
            hasRemotePortExtra: Boolean,
            hasPairCodeExtra: Boolean,
            hasSetupInProgressExtra: Boolean,
        ): Boolean =
            !hasIntent ||
                hasRemotePortExtra ||
                hasPairCodeExtra ||
                action == UsbManager.ACTION_USB_DEVICE_ATTACHED ||
                (!hasSetupInProgressExtra &&
                    (action != Intent.ACTION_MAIN || !hasLauncherCategory))

        private const val TERMUX_PACKAGE = "com.termux"
        private const val TERMUX_ACTIVITY = "com.termux.app.TermuxActivity"

        private const val REQ_NOTIFY_HEADLESS = 1
        const val REQ_NOTIFY_SUPPORT = 2
        const val STATUS_POLL_INTERVAL_S = 4L
        const val TUNNEL_REFRESH_MS = 1_000L
        const val QUICK_REFRESH_DELAY_MS = 150L
        const val SUPPORT_DURATION_MS = 30 * 60_000L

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
