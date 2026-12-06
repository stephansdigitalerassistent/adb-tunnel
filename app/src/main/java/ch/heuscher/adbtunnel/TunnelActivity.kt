package ch.heuscher.adbtunnel

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.time.Instant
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
 * When launched normally from the launcher icon, shows the local assistant status from
 * [AssistantStatus], an on-demand 30-minute remote-support tunnel toggle (off by default across
 * reboots), and refresh/update actions.
 *
 * Any other launch — a plain `am start -n` (installer, device-watch rescue), automation extras
 * (`remotePort`, `pairCode`) or USB attachment — keeps the headless behavior: saves `remotePort`,
 * starts [TunnelService] persistently, and finishes immediately without showing UI:
 * `adb shell am start -n ch.heuscher.adbtunnel/.TunnelActivity --ei remotePort 5556`
 * `am start -n ch.heuscher.adbtunnel/.TunnelActivity --es pairCode 123456 --ei pairPort 37123`
 */
class TunnelActivity : Activity() {

    private var headless = false
    private var resumed = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private var statusExecutor: ScheduledExecutorService? = null
    private var pollFuture: ScheduledFuture<*>? = null
    private var updateExecutor: ExecutorService? = null

    private lateinit var statusBadge: TextView
    private lateinit var statusHint: TextView
    private lateinit var servicesContainer: LinearLayout
    private lateinit var heartbeatView: TextView

    private lateinit var tunnelBadge: TextView
    private lateinit var tunnelInactiveView: TextView
    private lateinit var tunnelStatusView: TextView
    private lateinit var tunnelTimerView: TextView
    private lateinit var stopTunnelBtn: Button
    private lateinit var startTunnelBtn: Button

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
        if (!headless) {
            setTheme(android.R.style.Theme_Material_NoActionBar)
        }
        super.onCreate(savedInstanceState)

        // 0 asks the server for a dynamic port, so a missing extra must not read as 0.
        val requestedPort = if (intent?.hasExtra(Config.EXTRA_REMOTE_PORT) == true) {
            intent.getIntExtra(Config.EXTRA_REMOTE_PORT, -1)
        } else {
            -1
        }
        if (Config.isValidRemotePort(requestedPort)) {
            Storage.of(this).getSharedPreferences(Config.PREFS, MODE_PRIVATE).edit()
                .putInt(Config.KEY_REMOTE_PORT, requestedPort).apply()
        }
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
    }

    override fun onResume() {
        super.onResume()
        if (headless) return
        resumed = true
        renderTunnelCard()
        uiHandler.removeCallbacks(tunnelRefreshRunnable)
        uiHandler.postDelayed(tunnelRefreshRunnable, TUNNEL_REFRESH_MS)
        startStatusPolling()
    }

    override fun onPause() {
        if (!headless) {
            resumed = false
            uiHandler.removeCallbacks(tunnelRefreshRunnable)
            stopStatusPolling()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (!headless) {
            resumed = false
            uiHandler.removeCallbacksAndMessages(null)
            stopStatusPolling()
            updateExecutor?.shutdownNow()
            updateExecutor = null
        }
        super.onDestroy()
    }

    // Only the launcher icon (MAIN + LAUNCHER) opens the dashboard. A plain
    // `am start -n …/.TunnelActivity` (installer, device-watch rescue) carries neither and must
    // still start the persistent tunnel, as it always did.
    private fun isHeadlessLaunch(launchIntent: Intent?): Boolean =
        launchIntent == null ||
            launchIntent.hasExtra(Config.EXTRA_REMOTE_PORT) ||
            launchIntent.hasExtra(Config.EXTRA_PAIR_CODE) ||
            launchIntent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED ||
            launchIntent.action != Intent.ACTION_MAIN ||
            !launchIntent.hasCategory(Intent.CATEGORY_LAUNCHER)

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
        // Do NOT set TunnelService.wanted(true): on-demand support stays off after timeout or reboot.
        val supportIntent = Intent(this, TunnelService::class.java)
            .putExtra(TunnelService.EXTRA_AUTO_STOP_MS, SUPPORT_DURATION_MS)
        startForegroundService(supportIntent)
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
        refreshBtn.isEnabled = false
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

    private fun buildDashboardUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(24), px(20), px(28))
            setBackgroundColor(Color.parseColor(COLOR_BG))
        }

        val header = TextView(this).apply {
            text = "Dein Assistent"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = marginParams(bottomDp = 16)
        }
        root.addView(header)

        // Card 1 — Assistent-Status
        val statusCard = createCard()
        statusCard.addView(createCardTitle("Assistent-Status"))

        statusBadge = createBadge("Prüfe…", COLOR_MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = px(8) }
        }
        statusCard.addView(statusBadge)

        statusHint = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor(COLOR_TEXT_MUTED))
            visibility = View.GONE
            layoutParams = marginParams(bottomDp = 8)
        }
        statusCard.addView(statusHint)

        servicesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = marginParams(topDp = 2)
        }
        statusCard.addView(servicesContainer)

        heartbeatView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor(COLOR_TEXT_MUTED))
            visibility = View.GONE
            layoutParams = marginParams(topDp = 8)
        }
        statusCard.addView(heartbeatView)
        root.addView(statusCard)

        // Card 2 — Fernwartung / Support
        val tunnelCard = createCard()
        tunnelCard.addView(createCardTitle("Fernwartung / Support"))

        tunnelBadge = createBadge("Fernwartung aktiv", COLOR_GREEN).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = px(8) }
        }
        tunnelCard.addView(tunnelBadge)

        tunnelInactiveView = TextView(this).apply {
            text = "Fernwartung ist aus — dein Gerät ist privat."
            textSize = 14f
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            layoutParams = marginParams(bottomDp = 12)
        }
        tunnelCard.addView(tunnelInactiveView)

        tunnelStatusView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            visibility = View.GONE
            layoutParams = marginParams(bottomDp = 6)
        }
        tunnelCard.addView(tunnelStatusView)

        tunnelTimerView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor(COLOR_ACCENT_INFO))
            visibility = View.GONE
            layoutParams = marginParams(bottomDp = 12)
        }
        tunnelCard.addView(tunnelTimerView)

        stopTunnelBtn = createActionButton("Fernwartung beenden", COLOR_RED).apply {
            visibility = View.GONE
            setOnClickListener { stopTunnel() }
        }
        tunnelCard.addView(stopTunnelBtn)

        startTunnelBtn = createActionButton("Fernwartung starten (30 Min.)", COLOR_BLUE).apply {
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
        root.addView(tunnelCard)

        // Card 3 — Aktionen
        val actionsCard = createCard()
        actionsCard.addView(createCardTitle("Aktionen"))

        refreshBtn = createActionButton("Aktualisieren", COLOR_BTN_NEUTRAL).apply {
            layoutParams = marginParams(bottomDp = 10)
            setOnClickListener { triggerImmediateStatusFetch() }
        }
        actionsCard.addView(refreshBtn)

        updateBtn = createActionButton("Nach Update suchen", COLOR_BTN_NEUTRAL).apply {
            setOnClickListener { checkForUpdates() }
        }
        actionsCard.addView(updateBtn)

        actionStatusView = TextView(this).apply {
            text = ""
            textSize = 13f
            setTextColor(Color.parseColor(COLOR_ACCENT_INFO))
            visibility = View.GONE
            layoutParams = marginParams(topDp = 10)
        }
        actionsCard.addView(actionStatusView)
        root.addView(actionsCard)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            fitsSystemWindows = true
            setBackgroundColor(Color.parseColor(COLOR_BG))
            addView(root)
        }
        setContentView(scroll)
    }

    private fun renderAssistantStatus(snapshot: AssistantStatus.Snapshot) {
        refreshBtn.isEnabled = true
        refreshBtn.text = "Aktualisieren"

        val (badgeText, badgeColor, hintText) = when {
            !snapshot.reachable -> Triple(
                "Nicht gestartet",
                COLOR_MUTED,
                "Der lokale Assistent antwortet noch nicht.",
            )
            snapshot.state == "running" && snapshot.ok -> Triple("Läuft ✓", COLOR_GREEN, null)
            snapshot.state == "starting" -> Triple("Startet…", COLOR_AMBER, null)
            snapshot.state == "offline" -> Triple("Offline – wartet auf Verbindung", COLOR_AMBER, null)
            snapshot.state == "revoked" -> Triple("Gesperrt", COLOR_RED, null)
            snapshot.state == "stopping" -> Triple("Wird gestoppt…", COLOR_AMBER, null)
            else -> Triple(
                snapshot.state.ifEmpty { "Unbekannt" },
                COLOR_AMBER,
                null,
            )
        }

        statusBadge.text = badgeText
        (statusBadge.background as? GradientDrawable)?.setColor(Color.parseColor(badgeColor))

        if (hintText != null) {
            statusHint.text = hintText
            statusHint.visibility = View.VISIBLE
        } else {
            statusHint.visibility = View.GONE
        }

        servicesContainer.removeAllViews()
        if (snapshot.reachable && snapshot.services.isNotEmpty()) {
            for (svc in snapshot.services) {
                val indicator = if (svc.running) "●" else "○"
                val shortName = AssistantStatus.shortServiceName(svc.name).ifEmpty { svc.name }
                val row = TextView(this).apply {
                    text = "$indicator $shortName"
                    textSize = 14f
                    setTextColor(Color.parseColor(if (svc.running) COLOR_TEXT_SERVICE_UP else COLOR_TEXT_MUTED))
                    setPadding(0, px(2), 0, px(2))
                }
                servicesContainer.addView(row)
            }
            servicesContainer.visibility = View.VISIBLE
        } else {
            servicesContainer.visibility = View.GONE
        }

        val hb = snapshot.lastHeartbeatAt
        if (snapshot.reachable && !hb.isNullOrBlank()) {
            heartbeatView.text = "Letzter Heartbeat: ${formatHeartbeat(hb)}"
            heartbeatView.visibility = View.VISIBLE
        } else {
            heartbeatView.visibility = View.GONE
        }
    }

    private fun renderTunnelCard() {
        if (TunnelService.running) {
            tunnelBadge.visibility = View.VISIBLE
            tunnelInactiveView.visibility = View.GONE
            tunnelStatusView.text = TunnelService.status
            tunnelStatusView.visibility = View.VISIBLE

            val stopAt = TunnelService.autoStopAtMs
            if (stopAt > 0L) {
                val remainingMs = (stopAt - System.currentTimeMillis()).coerceAtLeast(0L)
                tunnelTimerView.text = "Restzeit: ${AssistantStatus.formatRemaining(remainingMs)}"
                tunnelTimerView.visibility = View.VISIBLE
            } else {
                tunnelTimerView.visibility = View.GONE
            }
            stopTunnelBtn.visibility = View.VISIBLE
            startTunnelBtn.visibility = View.GONE
        } else {
            tunnelBadge.visibility = View.GONE
            tunnelInactiveView.visibility = View.VISIBLE
            tunnelStatusView.visibility = View.GONE
            tunnelTimerView.visibility = View.GONE
            stopTunnelBtn.visibility = View.GONE
            startTunnelBtn.visibility = View.VISIBLE
        }
    }

    private fun checkForUpdates() {
        updateBtn.isEnabled = false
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
                    updateBtn.isEnabled = true
                }
                return@execute
            }
            if (!SelfUpdater.isUpdateAvailable(current, latest.versionCode)) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    actionStatusView.text = "Aktuell (Version 1.0.$current)."
                    updateBtn.isEnabled = true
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
                updateBtn.isEnabled = true
            }
        }
    }

    private fun createCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBackground(COLOR_CARD, radiusDp = 14, strokeHex = COLOR_CARD_BORDER)
        setPadding(px(16), px(16), px(16), px(16))
        layoutParams = marginParams(bottomDp = 14)
    }

    private fun createCardTitle(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 15f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
        layoutParams = marginParams(bottomDp = 10)
    }

    private fun createBadge(label: String, colorHex: String): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.WHITE)
        background = roundedBackground(colorHex, radiusDp = 999)
        setPadding(px(12), px(5), px(12), px(5))
    }

    private fun createActionButton(label: String, colorHex: String): Button = Button(this).apply {
        text = label
        textSize = 15f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.WHITE)
        isAllCaps = false
        stateListAnimator = null
        background = roundedBackground(colorHex, radiusDp = 10)
        setPadding(px(16), px(12), px(16), px(12))
        layoutParams = marginParams()
    }

    private fun roundedBackground(
        colorHex: String,
        radiusDp: Int,
        strokeHex: String? = null,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = px(radiusDp).toFloat()
        setColor(Color.parseColor(colorHex))
        if (strokeHex != null) setStroke(px(1), Color.parseColor(strokeHex))
    }

    private fun marginParams(topDp: Int = 0, bottomDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = px(topDp)
            bottomMargin = px(bottomDp)
        }

    private fun px(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun formatHeartbeat(raw: String): String = try {
        HEARTBEAT_FORMATTER.format(Instant.parse(raw))
    } catch (_: Exception) {
        raw
    }

    private companion object {
        const val REQ_NOTIFY_HEADLESS = 1
        const val REQ_NOTIFY_SUPPORT = 2
        const val STATUS_POLL_INTERVAL_S = 4L
        const val TUNNEL_REFRESH_MS = 1_000L
        const val QUICK_REFRESH_DELAY_MS = 150L
        const val SUPPORT_DURATION_MS = 30 * 60_000L

        const val COLOR_BG = "#0F172A"
        const val COLOR_CARD = "#1E293B"
        const val COLOR_CARD_BORDER = "#334155"
        const val COLOR_TEXT_SECONDARY = "#CBD5E1"
        const val COLOR_TEXT_SERVICE_UP = "#E2E8F0"
        const val COLOR_TEXT_MUTED = "#94A3B8"
        const val COLOR_ACCENT_INFO = "#93C5FD"
        const val COLOR_BTN_NEUTRAL = "#334155"

        const val COLOR_GREEN = "#16A34A"
        const val COLOR_AMBER = "#D97706"
        const val COLOR_RED = "#DC2626"
        const val COLOR_MUTED = "#64748B"
        const val COLOR_BLUE = "#2563EB"

        val HEARTBEAT_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("dd.MM.yyyy, HH:mm:ss", Locale.GERMANY)
                .withZone(ZoneId.systemDefault())
    }
}
