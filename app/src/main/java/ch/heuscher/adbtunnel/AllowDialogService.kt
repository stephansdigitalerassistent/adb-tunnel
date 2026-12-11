package ch.heuscher.adbtunnel

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Presses Allow on Android's "Allow wireless debugging on this network?" question, for access
 * points that were allowed on this phone before, and on "Allow USB debugging?" for the server's own
 * adb key, the one the pairing link named ([ServerAdbKey]), and no other.
 *
 * A Galaxy S10+ (Android 12) cannot read its own list of allowed access points after a restart
 * ("Expected keyStore, but got tag=adbKey"), so it asks again every time and the tunnel stays down
 * until someone stands next to the phone. The question names the access point (BSSID); it is
 * answered only when [AllowedWifi] holds that BSSID, which gets there by a person allowing it or by
 * the server sending Android's own list. A new access point is still a person's decision.
 *
 * The tunnel says when it switches Wireless debugging on ([expectQuestion]) and the service then
 * looks for the question for a while: right after a restart the phone is slow, and waiting for
 * Android to report the window was not enough there (S10+, 2026-10-09: reported nothing at all).
 *
 * For the server's key the tunnel says when it is up ([expectServerKey]), as long as that key was
 * not allowed yet, and the service waits [SERVER_KEY_MS] for the server to connect.
 *
 * The service is switched on only for that while and off again after it, when the question is
 * answered, and on Stop ([switchOff]). Banking apps refuse to start while an accessibility service
 * they do not know is on (UBS Access, 2026-10-25), so it must not stay on for good.
 */
class AllowDialogService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private val allowedWifi by lazy { AllowedWifi(this) }
    private var looksLeft = 0
    private var lastSeen = "nothing looked at"
    /** The slow look pending while the server's key is awaited. */
    private var pollTask: Runnable? = null
    private var missLogged = false

    override fun onServiceConnected() {
        Log.i(TAG, "allow-dialog service connected")
        instance = this
        // The question may be up already: after a restart the tunnel can be quicker than this.
        look(if (expecting() != null) EXPECTED_LOOKS else EVENT_LOOKS)
    }

    override fun onDestroy() {
        instance = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (event.packageName?.toString() != SYSTEM_UI) return
        look(EVENT_LOOKS)
    }

    override fun onInterrupt() = Unit

    /** Looks now and then every [LOOK_MS], at least [times] times, until the question is dealt with. */
    private fun look(times: Int) {
        pollTask?.let {
            // A window came up: look now rather than at the next slow look.
            handler.removeCallbacks(it)
            pollTask = null
            looksLeft = 0
        }
        val idle = looksLeft <= 0
        if (times > looksLeft) looksLeft = times
        if (idle) lookOnce()
    }

    /**
     * The server's key may be asked about at any time while it is awaited, and Android does not
     * always report the window: on a Boox the question came up behind the open notification shade
     * and waited 52 s, until the next one was reported (2026-12-05).
     */
    private fun awaitingServerKey(): Boolean =
        System.currentTimeMillis() < serverKeyUntil && ServerAdbKey.pending(this) != null

    private fun lookOnce() {
        val done = try {
            answer()
        } catch (e: RuntimeException) {
            // A window that goes away while it is read; the next look sees what is there then.
            lastSeen = "failed: $e"
            false
        }
        looksLeft = if (done) 0 else looksLeft - 1
        if (looksLeft > 0) {
            handler.postDelayed(::lookOnce, LOOK_MS)
        } else if (!done && awaitingServerKey()) {
            if (!missLogged) Log.i(TAG, "the server's adb key is not asked about yet, looking every ${KEY_POLL_MS / 1000} s: $lastSeen")
            missLogged = true
            looksLeft = 1
            val task = Runnable {
                pollTask = null
                lookOnce()
            }
            pollTask = task
            handler.postDelayed(task, KEY_POLL_MS)
        } else if (!done && expecting() != null) {
            Log.w(TAG, "Wireless debugging was switched on, but Android's question was not found: $lastSeen")
            expectedUntil = 0
        }
    }

    /** True when there is nothing more to do: the question was answered, or is not ours to answer. */
    private fun answer(): Boolean {
        val roots = (windows.mapNotNull { it.root } + listOfNotNull(rootInActiveWindow))
            .filter { it.packageName?.toString() == SYSTEM_UI }
        val seen = ArrayList<String>()
        for (root in roots) {
            val nodes = ArrayList<AccessibilityNodeInfo>()
            collect(root, nodes)
            val texts = nodes.mapNotNull { it.text?.toString()?.takeIf { text -> text.isNotBlank() } }
            val named = texts.flatMap { text -> MAC.findAll(text.lowercase()).map { it.value } }.toSet()
            val always = nodes.firstOrNull { it.viewIdResourceName in ALWAYS_IDS }
                ?: nodes.singleOrNull { it.isCheckable }
            val buttons = nodes.filter { it.isClickable && it.className?.toString()?.endsWith("Button") == true }
            val allowButton = nodes.firstOrNull { it.viewIdResourceName == ALLOW_ID }
                ?: buttons.takeIf { it.size == 2 }?.last()
            // "Allow USB debugging?" names a key, not an access point; a fingerprint also holds
            // runs that look like one, so it is checked first.
            val keys = texts.flatMap { ServerAdbKey.fingerprintsIn(it) }.toSet()
            if (keys.isNotEmpty()) {
                if (keys.size != 1 || always == null || allowButton == null) {
                    seen += "window(${nodes.size} nodes, keys $keys, ${buttons.size} buttons, box=${always != null})"
                    continue
                }
                return answerKey(keys.single(), always, allowButton)
            }
            // Android's question, and nothing else in System UI: one access point, the "always" box,
            // and two buttons. Allow is the dialog's positive button, the last of the two.
            val allow = allowButton
            if (named.size != 1 || always == null || allow == null) {
                seen += "window(${nodes.size} nodes, Wi-Fi $named, ${buttons.size} buttons, " +
                    "box=${always != null}, ${texts.take(8)})"
                continue
            }
            val bssid = named.single()
            val autoAllowed = bssid == expecting() || System.currentTimeMillis() < allowAnyUntil
            if (!allowedWifi.contains(bssid) && !autoAllowed) {
                Log.i(TAG, "Android asks about Wi-Fi $bssid, not allowed before: left for a person")
                return true
            }
            val checked = always.isChecked || always.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val pressed = allow.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (checked && pressed) allowedWifi.add(bssid)
            Log.i(
                TAG,
                "Android asked about Wi-Fi $bssid (${if (autoAllowed) "auto-allowed" else "allowed before"}): " +
                    "pressed \"${allow.text}\" (${allow.viewIdResourceName}, $pressed, always=$checked)"
            )
            expectedUntil = 0
            allowAnyUntil = 0
            questionUntil = 0
            // A moment later, so the press is not cut off by the service going away.
            switchOffLater(applicationContext, ANSWERED_OFF_MS)
            return true
        }
        lastSeen = "active window ${rootInActiveWindow?.packageName}, ${windows.size} windows, System UI: $seen"
        return false
    }

    /** Allows [key] if it is the server's, else leaves the question to a person. True when dealt with. */
    private fun answerKey(key: String, always: AccessibilityNodeInfo, allow: AccessibilityNodeInfo): Boolean {
        if (key != ServerAdbKey.expected(this)) {
            Log.i(TAG, "Android asks about adb key $key, not the server's: left for a person")
            return true
        }
        val checked = always.isChecked || always.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val pressed = allow.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        Log.i(TAG, "Android asked about the server's adb key $key: pressed \"${allow.text}\" ($pressed, always=$checked)")
        if (!pressed) return false
        if (checked) ServerAdbKey.markAllowed(this, key)
        serverKeyUntil = 0
        switchOffLater(applicationContext, ANSWERED_OFF_MS)
        return true
    }

    private fun collect(node: AccessibilityNodeInfo, into: MutableList<AccessibilityNodeInfo>) {
        if (into.size >= MAX_NODES) return
        into.add(node)
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collect(it, into) }
        }
    }

    companion object {
        private const val TAG = "AdbTunnel"
        private const val SYSTEM_UI = "com.android.systemui"
        // System UI's own id on some phones, the framework's always_use_checkbox on others.
        private val ALWAYS_IDS = setOf("com.android.systemui:id/alwaysUse", "android:id/alwaysUse")
        private const val ALLOW_ID = "android:id/button1"
        private const val LOOK_MS = 500L
        private const val EVENT_LOOKS = 6
        private const val EXPECTED_LOOKS = 60
        private const val EXPECT_MS = 60_000L
        private const val ANSWERED_OFF_MS = 2_000L
        /** Between looks while the server's key is awaited and nothing was reported. */
        private const val KEY_POLL_MS = 2_000L
        /** How long after the tunnel came up the server's first connection is waited for. */
        private const val SERVER_KEY_MS = 10 * 60_000L
        private const val MAX_NODES = 400
        private val MAC = Regex("([0-9a-f]{2}:){5}[0-9a-f]{2}")
        private const val ENABLED_SERVICES = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES

        @Volatile
        private var instance: AllowDialogService? = null

        @Volatile
        private var expected: String? = null

        @Volatile
        private var expectedUntil = 0L

        @Volatile
        private var allowAnyUntil = 0L

        @Volatile
        private var questionUntil = 0L

        @Volatile
        private var serverKeyUntil = 0L

        /** Wall-clock deadline for [switchOffUnlessExpected], since [Handler.postDelayed] stands still in deep sleep. */
        @Volatile
        private var offAt = 0L

        private val main = Handler(Looper.getMainLooper())
        @Volatile
        private var offTask: Runnable? = null

        private fun expecting(): String? = expected.takeIf { System.currentTimeMillis() < expectedUntil }

        /** How much longer anything is expected: an access point's question or the server's key. */
        private fun expectedLeftMs(): Long = maxOf(questionUntil, serverKeyUntil) - System.currentTimeMillis()

        /**
         * The tunnel is up, so the server may connect with adb now. If its key from the pairing link
         * was not allowed yet, the service watches for Android's question for [SERVER_KEY_MS].
         */
        fun expectServerKey(context: Context) {
            val app = context.applicationContext
            val key = ServerAdbKey.pending(app) ?: return
            if (!switchOn(app)) return
            serverKeyUntil = System.currentTimeMillis() + SERVER_KEY_MS
            Log.i(TAG, "waiting for Android to ask about the server's adb key $key")
            instance?.let { service -> service.handler.post { service.look(EVENT_LOOKS) } }
            switchOffLater(app, SERVER_KEY_MS)
        }

        /**
         * The tunnel is about to switch Wireless debugging on at [bssid], or at an access point it
         * cannot name ([bssid] null: only an allowed one is answered unless [allowAny] is true).
         * Switches the service on and remembers the access point for a minute, because the tunnel
         * drops it from its list when Android switches Wireless debugging back off to ask, which is
         * before the answer. Then the service goes off again.
         */
        fun expectQuestion(context: Context, bssid: String?, allowAny: Boolean = false) {
            val app = context.applicationContext
            val clean = bssid?.let { AllowedWifi.clean(it) ?: return }
            if (!switchOn(app)) return
            val until = System.currentTimeMillis() + EXPECT_MS
            questionUntil = until
            if (clean != null) {
                expected = clean
                expectedUntil = until
            }
            if (allowAny) {
                allowAnyUntil = until
            }
            // Only once connected; a service connecting later looks by itself (onServiceConnected).
            instance?.let { service -> service.handler.post { service.look(EXPECTED_LOOKS) } }
            switchOffLater(app, EXPECT_MS)
        }

        /** Switches the service off unless a question is still expected; the tunnel calls it on every round. */
        fun switchOffUnlessExpected(context: Context) {
            if (System.currentTimeMillis() >= offAt) switchOff(context)
        }

        private fun switchOffLater(context: Context, ms: Long) {
            val now = System.currentTimeMillis()
            offAt = maxOf(questionUntil, serverKeyUntil, now + ms)
            main.post {
                offTask?.let { main.removeCallbacks(it) }
                offTask = null
                if (offAt == 0L) return@post
                val task = Runnable {
                    offTask = null
                    // A shorter wait may have replaced a longer one; that one still counts.
                    val left = expectedLeftMs()
                    if (left <= 0) switchOff(context) else switchOffLater(context, left)
                }
                offTask = task
                main.postDelayed(task, ms)
            }
        }

        /**
         * Android offers switching a service on only in its settings, to a person; with
         * WRITE_SECURE_SETTINGS, which the tunnel has anyway, the app can do it itself.
         */
        private fun switchOn(context: Context): Boolean {
            val me = ComponentName(context, AllowDialogService::class.java)
            val resolver = context.contentResolver
            return try {
                val enabled = enabledServices(context)
                if (me !in enabled) {
                    Settings.Secure.putString(resolver, ENABLED_SERVICES, (enabled + me).joinToString(":") { it.flattenToString() })
                    Log.i(TAG, "switched the allow-dialog service on")
                }
                if (Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                    Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                }
                true
            } catch (e: SecurityException) {
                Log.w(TAG, "cannot switch the allow-dialog service on: WRITE_SECURE_SETTINGS not granted")
                false
            }
        }

        /** Switches the service off, and accessibility with it when no other service is left. */
        fun switchOff(context: Context) {
            expectedUntil = 0
            allowAnyUntil = 0
            questionUntil = 0
            serverKeyUntil = 0
            offAt = 0
            val me = ComponentName(context, AllowDialogService::class.java)
            val resolver = context.contentResolver
            try {
                val enabled = enabledServices(context)
                if (me !in enabled && offTask == null) return
                main.post {
                    offTask?.let { main.removeCallbacks(it) }
                    offTask = null
                }
                if (me !in enabled) return
                val others = enabled - me
                Settings.Secure.putString(resolver, ENABLED_SERVICES, others.joinToString(":") { it.flattenToString() })
                if (others.isEmpty()) Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
                Log.i(TAG, "switched the allow-dialog service off")
            } catch (e: SecurityException) {
                Log.w(TAG, "cannot switch the allow-dialog service off: WRITE_SECURE_SETTINGS not granted")
            }
        }

        private fun enabledServices(context: Context): List<ComponentName> =
            Settings.Secure.getString(context.contentResolver, ENABLED_SERVICES).orEmpty()
                .split(':').mapNotNull { ComponentName.unflattenFromString(it) }
    }
}
