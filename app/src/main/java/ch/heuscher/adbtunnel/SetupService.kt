package ch.heuscher.adbtunnel

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Does the taps a first setup takes, for someone who has never seen the developer options: build
 * number 7 times, Wireless debugging on and allowed on this Wi-Fi, "Pair with pairing code", whose
 * code and port it reads off the screen and pairs [SelfAdb] with. Then it grants the tunnel's
 * permissions over that adb, applies the pairing link the person confirmed in [PairActivity]
 * ([PairSetup.pending]), starts the tunnel and switches itself off.
 *
 * It is switched on by the person, in Android's accessibility settings, after tapping
 * "Automatisch einrichten" (or by [PairActivity] itself on a phone that already has
 * WRITE_SECURE_SETTINGS). Without a fresh request it switches itself straight off again. A step it
 * cannot do, an entry it does not find or a PIN prompt, is left to the person: a banner at the top
 * of the screen says what to tap, and the service carries on once that is done.
 *
 * It reads only Settings and System UI (res/xml/setup_service.xml), never stays on (banking apps
 * refuse to run next to an unknown accessibility service) and gives up after [GIVE_UP_MS].
 */
class SetupService : AccessibilityService() {
    private enum class Step { WIFI, ABOUT, DEV_LIST, WIRELESS_PAGE, PAIR_DIALOG, BUSY, DONE }

    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var link: PairSetup.Link? = null
    private var step = Step.WIFI
    private var stepSince = 0L
    private var startedAt = 0L
    private var scrolls = 0
    private var taps = 0
    private var lastActionAt = 0L
    private var lastSwitchAt = 0L
    private var lastNotUnderstood: String? = null
    private var adbPort = 0
    private var pairAttempts = 0
    private var banner: TextView? = null

    override fun onServiceConnected() {
        link = PairSetup.pending(this)
        if (link == null) {
            Log.i(TAG, "setup service: no setup requested, switching off")
            disableSelf()
            return
        }
        Log.i(TAG, "setup service connected")
        startedAt = now()
        showBanner("Einrichtung startet…")
        go(Step.WIFI)
        handler.post(::tick)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) = Unit // [tick] looks on its own

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        io.shutdownNow()
        hideBanner()
        super.onDestroy()
    }

    private fun tick() {
        if (step == Step.DONE) return
        if (now() - startedAt > GIVE_UP_MS) {
            finishWith("Einrichtung abgebrochen (Zeit abgelaufen). Öffne den Link erneut, um es nochmals zu versuchen.")
            return
        }
        try {
            act()
        } catch (e: RuntimeException) {
            // A window that went away while it was read; the next tick sees what is there then.
            Log.w(TAG, "setup step $step failed: $e")
        }
        if (step != Step.DONE) handler.postDelayed(::tick, TICK_MS)
    }

    private fun act() {
        when (step) {
            Step.WIFI -> if (onWifi()) {
                go(firstStep())
            } else {
                showBanner("Verbinde das Telefon mit einem WLAN. Die Einrichtung geht danach von selbst weiter.")
            }
            Step.ABOUT -> about()
            // The question may come while the list is still up: a tap on the row's own switch.
            Step.DEV_LIST -> if (!allowThisWifi()) devList()
            Step.WIRELESS_PAGE -> wirelessPage()
            Step.PAIR_DIALOG -> pairDialog()
            Step.BUSY, Step.DONE -> Unit
        }
    }

    /** Skips what an earlier setup, or the person, has done already. */
    private fun firstStep(): Step = when {
        !developerOptionsOn() -> {
            open(Settings.ACTION_DEVICE_INFO_SETTINGS)
            Step.ABOUT
        }
        SelfAdb.paired(this) && wirelessOn() -> {
            grantAndConnect()
            Step.BUSY
        }
        else -> {
            open(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            Step.DEV_LIST
        }
    }

    /** "About phone": the build number 7 times (Samsung: under "Software information"). */
    private fun about() {
        if (developerOptionsOn()) {
            open(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            go(Step.DEV_LIST)
            return
        }
        showBanner(
            "Entwickleroptionen werden eingeschaltet…\n" +
                "Fragt das Telefon nach deiner PIN, gib sie ein."
        )
        if (!settled()) return
        val nodes = settingsNodes()
        nodes.firstOrNull { SetupScreen.isBuildNumber(it.label()) }?.let { build ->
            if (taps >= MAX_BUILD_TAPS) {
                showBanner("Tippe 7-mal auf «${build.label()}». Fragt das Telefon nach deiner PIN, gib sie ein.")
                return
            }
            // One tap per tick: a PIN prompt that comes up in between must not get the rest.
            if (click(build)) taps++
            return
        }
        if (taps > 0) {
            // Most likely Android's PIN prompt, which is the person's to answer: nothing to scroll there.
            hintAfterWhile("Gib deine PIN ein. Danach geht die Einrichtung von selbst weiter.")
            return
        }
        nodes.firstOrNull { SetupScreen.isSoftwareInfo(it.label()) }?.let { click(it); return }
        scrollOr(nodes, "Öffne «Über das Telefon» und tippe 7-mal auf «Build-Nummer».")
    }

    /** The developer options: open Wireless debugging. */
    private fun devList() {
        showBanner("Kabelloses Debugging wird geöffnet…")
        if (!settled()) return
        val nodes = settingsNodes()
        val entry = nodes.firstOrNull { SetupScreen.isWirelessDebugging(it.label()) }
        if (entry != null) {
            if (click(entry)) go(Step.WIRELESS_PAGE)
            return
        }
        scrollOr(nodes, "Tippe in den Entwickleroptionen auf «Kabelloses Debugging».")
    }

    /** The Wireless debugging page: switch it on, allow this Wi-Fi, then open the pairing dialog. */
    private fun wirelessPage() {
        if (allowThisWifi()) return
        if (!settled()) return
        val nodes = settingsNodes()
        if (nodes.any { SetupScreen.isUsbDebugging(it.label()) }) {
            // Still, or again, on the developer options list.
            if (now() - stepSince > STEP_HINT_MS) go(Step.DEV_LIST)
            return
        }
        if (!wirelessOn()) {
            showBanner("Kabelloses Debugging wird eingeschaltet…")
            val switch = nodes.firstOrNull { SetupScreen.isUseWirelessDebugging(it.label()) }
                ?: nodes.firstOrNull { it.isCheckable }
            if (switch == null || (switch.isCheckable && switch.isChecked)) {
                hintAfterWhile("Schalte «Kabelloses Debugging» oben auf der Seite ein und tippe auf «Zulassen».")
                return
            }
            // Android switches it back off while it asks about the Wi-Fi: no second tap meanwhile.
            if (now() - lastSwitchAt < SWITCH_WAIT_MS) return
            lastSwitchAt = now()
            click(switch)
            return
        }
        showBanner("Telefon wird mit der App gekoppelt…")
        nodes.firstNotNullOfOrNull { SetupScreen.addressPort(it.label()) }?.let { adbPort = it }
        if (SelfAdb.paired(this)) {
            grantAndConnect()
            go(Step.BUSY)
            return
        }
        val pair = nodes.firstOrNull { SetupScreen.isPairWithCode(it.label()) }
        if (pair != null) {
            if (click(pair)) go(Step.PAIR_DIALOG)
            return
        }
        scrollOr(nodes, "Tippe auf «Gerät über einen Kopplungscode koppeln».")
    }

    /** Reads the code and port off Android's dialog and pairs with them. */
    private fun pairDialog() {
        // One window at a time: the page behind the dialog shows an address too, but no code.
        val dialog = settingsRoots().firstNotNullOfOrNull { root ->
            SetupScreen.pairingDialog(nodesOf(root).map { it.label() })
        }
        if (dialog == null) {
            if (now() - stepSince > STEP_HINT_MS) go(Step.WIRELESS_PAGE)
            return
        }
        go(Step.BUSY)
        pairAttempts++
        io.execute {
            val error = try {
                SelfAdb.pair(this, dialog.code, dialog.port)
                null
            } catch (e: IOException) {
                e.message ?: e.javaClass.simpleName
            }
            handler.post {
                when {
                    error == null -> grantAndConnect()
                    pairAttempts < MAX_PAIR_ATTEMPTS -> {
                        Log.w(TAG, "setup: pairing failed ($error), trying once more")
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        go(Step.WIRELESS_PAGE)
                    }
                    else -> finishWith("Koppeln fehlgeschlagen: $error")
                }
            }
        }
    }

    /** Allows Wireless debugging on this Wi-Fi when Android asks; true when it did. */
    private fun allowThisWifi(): Boolean {
        val roots = (windows.mapNotNull { it.root } + listOfNotNull(rootInActiveWindow))
            .filter { it.packageName?.toString() == SYSTEM_UI }
        for (root in roots) {
            val nodes = nodesOf(root)
            // "Allow USB debugging?" has the same box and buttons, but names a key: AllowDialogService
            // answers that one, and only for the server's key. A fingerprint also holds MAC-like runs.
            if (nodes.any { ServerAdbKey.fingerprintsIn(it.label()).isNotEmpty() }) continue
            val bssid = nodes.flatMap { node -> MAC.findAll(node.label().lowercase()).map { it.value } }
                .distinct().singleOrNull() ?: continue
            // System UI's own id on some phones, the framework's on others (AOSP's Wi-Fi question
            // inflates android's always_use_checkbox): the Boox's went unanswered (2026-12-05).
            // As in AllowDialogService: else the one box, and the last of two buttons.
            val always = nodes.firstOrNull { it.viewIdResourceName in ALWAYS_IDS }
                ?: nodes.singleOrNull { it.isCheckable }
            val buttons = nodes.filter { it.isClickable && it.className?.toString()?.endsWith("Button") == true }
            val allow = nodes.firstOrNull { it.viewIdResourceName == ALLOW_ID }
                ?: buttons.takeIf { it.size == 2 }?.last()
            if (always == null || allow == null) {
                val seen = "${nodes.size} nodes, ${buttons.size} buttons, box=${always != null}, " +
                    "ids ${nodes.mapNotNull { it.viewIdResourceName }.distinct().take(12)}"
                if (seen != lastNotUnderstood) Log.w(TAG, "setup: System UI question not understood: $seen")
                lastNotUnderstood = seen
                continue
            }
            if (!always.isChecked) always.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            allow.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            lastActionAt = now()
            // So AllowDialogService answers for this Wi-Fi by itself when Android asks again.
            AllowedWifi(this).add(bssid)
            Log.i(TAG, "setup: allowed Wireless debugging on Wi-Fi $bssid (${allow.viewIdResourceName})")
            return true
        }
        return false
    }

    /** Over adb: the tunnel's permissions; then the link's server, the key at its portal, the tunnel. */
    private fun grantAndConnect() {
        go(Step.BUSY)
        showBanner("Berechtigungen werden erteilt…")
        val link = link ?: return finishWith("Keine Einrichtung angefordert.")
        io.execute {
            val error = try {
                // First: should the adb steps fail, a tunnel started by hand still goes to the link's
                // server and port, not the default 5555 its server refuses.
                PairSetup.save(this, link, link.hostKey)
                // The Wireless debugging port: 5555 may be open too, in TCP mode, but without TLS.
                val port = adbPort.takeIf { it > 0 && it != AdbPort.FIXED } ?: AdbPort.findTls(this, ::wirelessOn)
                    ?: throw IOException("Wireless debugging port not found")
                SelfAdb.grantPermissions(this, port)
                handler.post { showBanner("Verbindung zum Assistenten wird eingerichtet…") }
                PairSetup.register(link, Keys.publicKey(this))?.let { throw IOException("Registrierung: $it") }
                // Temporary setup tunnel only: closes automatically after SETUP_AUTO_STOP_MS or completion.
                TunnelService.startTimed(this, TunnelService.SETUP_AUTO_STOP_MS)
                PairSetup.clearPending(this)
                null
            } catch (e: Exception) {
                Log.w(TAG, "setup: connecting failed", e)
                e.message ?: e.javaClass.simpleName
            }
            handler.post {
                if (error == null) {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    finishWith("Fertig! Dein Assistent ist jetzt mit diesem Telefon verbunden.")
                } else {
                    finishWith("Einrichtung fehlgeschlagen: $error")
                }
            }
        }
    }

    private fun finishWith(message: String) {
        Log.i(TAG, "setup: $message")
        go(Step.DONE)
        showBanner(message)
        handler.postDelayed({
            hideBanner()
            disableSelf()
        }, FINAL_MESSAGE_MS)
    }

    private fun go(next: Step) {
        if (next != step) Log.i(TAG, "setup: $step -> $next")
        step = next
        stepSince = now()
        scrolls = 0
    }

    /** True when the last tap, scroll or step change is long enough ago for the screen to show its result. */
    private fun settled(): Boolean = now() - maxOf(lastActionAt, stepSince) >= SETTLE_MS

    private fun open(action: String) {
        try {
            startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        } catch (e: RuntimeException) {
            startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        lastActionAt = now()
    }

    /** Scrolls the page for what was not found; at the end of it, leaves the step to the person. */
    private fun scrollOr(nodes: List<AccessibilityNodeInfo>, hint: String) {
        val list = nodes.firstOrNull { it.isScrollable }
        if (scrolls < MAX_SCROLLS && list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true) {
            scrolls++
            lastActionAt = now()
            return
        }
        showBanner(hint)
        // Back to the top: the entry may have been above where the page was when this step began.
        if (scrolls >= MAX_SCROLLS || list == null) return
        repeat(MAX_SCROLLS) { list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) }
        scrolls = MAX_SCROLLS
    }

    private fun hintAfterWhile(hint: String) {
        if (now() - stepSince > STEP_HINT_MS) showBanner(hint)
    }

    /** Clicks the node, or the row it is the title of. */
    private fun click(node: AccessibilityNodeInfo): Boolean {
        var target: AccessibilityNodeInfo? = node
        var depth = 0
        while (target != null && !target.isClickable && depth++ < MAX_PARENT_DEPTH) target = target.parent
        val done = (target ?: node).performAction(AccessibilityNodeInfo.ACTION_CLICK)
        lastActionAt = now()
        Log.i(TAG, "setup: tapped \"${node.label()}\" ($done)")
        return done
    }

    private fun settingsRoots(): List<AccessibilityNodeInfo> =
        (windows.mapNotNull { it.root } + listOfNotNull(rootInActiveWindow))
            .filter { it.packageName?.toString() in SETTINGS_PACKAGES }
            .distinctBy { it.windowId }

    private fun settingsNodes(): List<AccessibilityNodeInfo> = settingsRoots().flatMap(::nodesOf)

    private fun nodesOf(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun collect(node: AccessibilityNodeInfo) {
            if (out.size >= MAX_NODES) return
            out.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(::collect)
        }
        collect(root)
        return out
    }

    private fun AccessibilityNodeInfo.label(): String = (text ?: contentDescription)?.toString().orEmpty()

    private fun developerOptionsOn(): Boolean =
        Settings.Global.getInt(contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

    private fun wirelessOn(): Boolean = Settings.Global.getInt(contentResolver, ADB_WIFI_ENABLED, 0) == 1

    private fun onWifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    /** What to do next, at the top of the screen, above Settings; it takes no touches. */
    private fun showBanner(message: String) {
        banner?.let {
            if (it.text != message) it.text = message
            return
        }
        val view = TextView(this).apply {
            text = message
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#E61E3A8A"))
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad * 2, pad, pad)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP }
        try {
            getSystemService(WindowManager::class.java).addView(view, params)
            banner = view
        } catch (e: RuntimeException) {
            Log.w(TAG, "setup: no banner: $e")
        }
    }

    private fun hideBanner() {
        banner?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }
        banner = null
    }

    private fun now() = System.currentTimeMillis()

    companion object {
        private const val SYSTEM_UI = "com.android.systemui"
        private val SETTINGS_PACKAGES = setOf("com.android.settings")
        private val ALWAYS_IDS = setOf("com.android.systemui:id/alwaysUse", "android:id/alwaysUse")
        private const val ALLOW_ID = "android:id/button1"
        private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
        private val MAC = Regex("([0-9a-f]{2}:){5}[0-9a-f]{2}")
        private const val TICK_MS = 500L
        private const val SETTLE_MS = 700L
        private const val STEP_HINT_MS = 8_000L
        private const val FINAL_MESSAGE_MS = 6_000L
        private const val GIVE_UP_MS = 10 * 60_000L
        private const val SWITCH_WAIT_MS = 4_000L
        private const val MAX_BUILD_TAPS = 10
        private const val MAX_SCROLLS = 15
        private const val MAX_PAIR_ATTEMPTS = 2
        private const val MAX_PARENT_DEPTH = 6
        private const val MAX_NODES = 600

        /**
         * Switches the service on without the person, on a phone that granted WRITE_SECURE_SETTINGS
         * before; false on a new phone, where the person switches it on in the accessibility settings.
         */
        fun switchOn(context: Context): Boolean {
            if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
                return false
            }
            val me = ComponentName(context, SetupService::class.java)
            val resolver = context.contentResolver
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
                .split(':').mapNotNull { ComponentName.unflattenFromString(it) }
            return try {
                if (me !in enabled) {
                    Settings.Secure.putString(
                        resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        (enabled + me).joinToString(":") { it.flattenToString() },
                    )
                }
                Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                true
            } catch (e: SecurityException) {
                false
            }
        }
    }
}
