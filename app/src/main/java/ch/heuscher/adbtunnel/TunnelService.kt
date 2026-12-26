package ch.heuscher.adbtunnel

import android.Manifest
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Holds the reverse tunnel: server 127.0.0.1:<remotePort> → this phone's adbd.
 *
 * Runs from pressing the icon until pressing Stop, and in between it keeps coming back: START_STICKY
 * has Android restart it after killing it or after a crash, and [RestartReceiver] starts it again
 * after a phone restart (before it is unlocked, see [Storage]) or an app update. Only Stop ends that ([wanted]). While it runs it keeps
 * the tunnel up: a dropped connection is retried, a move between Wi-Fi and mobile data reconnects
 * at once, and when adbd comes back on a different port the forward is moved to it.
 *
 * The tunnel itself needs no Wi-Fi. adbd does, unless it is in TCP mode (`adb tcpip 5555`), which
 * the server switches on through the first tunnel after each reboot — see server/ in this repo —
 * and unless USB debugging is on: with USB and Wireless debugging both off, Android stops adbd.
 * A phone paired with its own adbd ([SelfAdb]) switches TCP mode on by itself as soon as Wireless
 * debugging is up ([rearmTcpMode]), without the server and without a tunnel.
 *
 * Android 8.1 to 10 have no Wireless debugging ([WIRELESS_DEBUGGING]): there only TCP mode is looked for,
 * and after every restart someone has to switch it on again over USB.
 *
 * The phone stays awake only while the tunnel is being built ([holdAwake]), and never for long: that
 * lock is timed, and a build that keeps failing gets [RetryPacing.AWAKE_WINDOW_MS] before the phone
 * sleeps between tries ([waitToRetry]). Without any network nothing is tried at all ([waitForNetwork]),
 * only Wi-Fi gets a short awake window now and then ([OfflineWakes]).
 * Once the tunnel is up the locks are let go ([letSleep]). Asleep, the phone's timers stand still, so
 * an alarm ([ACTION_CHECK]) wakes it at least every [CHECK_ALARM_MS] for a check that pings the
 * server: after a failover or a server reboot only the phone's own packet brings back the reset that
 * ends the dead session. A session the server closes wakes the loop at once ([WatchedSockets]).
 * Each check takes a short timed wake lock. A lock held all the time had Huawei's PowerGenie book
 * the app as a "wakelock high power app", the likely road to the force-stop that left the P20's
 * tunnel down for four hours on 2026-10-15, and held in airplane mode it kept a Tab S6 awake for 13
 * hours on 2026-10-31.
 */
class TunnelService : Service() {

    private var worker: Thread? = null
    @Volatile private var session: Session? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val napLock = ReentrantLock()
    private val networkChanged = napLock.newCondition()
    private val allowedWifi by lazy { AllowedWifi(this) }
    private val autoAllowWifi = AutoAllowWifi()
    private var fallbackAttemptedNetwork: Network? = null
    private var fallbackAttemptedAt = 0L
    private var wirelessWorkedNetwork: Network? = null
    private var wirelessWorkedAt = 0L
    private var lastWifiDecision: String? = null
    @Volatile private var verifyingBssid: String? = null
    /** Android switched Wireless debugging back off here before the first unlock; asked again after it. */
    @Volatile private var flippedBeforeUnlock: String? = null
    @Volatile private var askShown = false
    @Volatile private var pairShown = false
    /** The port the tunnel forwards to, 0 while adb is not found. */
    @Volatile private var adbPort = 0
    /** adbd turned this app's key down: it was revoked, or expired. Pairing again brings it back. */
    @Volatile private var keyRefused = false
    private var nextRearmAt = 0L
    /** Between [letSleep] and [holdAwake]: the locks are let go and the loop waits for a wake-up. */
    @Volatile private var sleepAllowed = false
    private val offlineWakes = OfflineWakes()
    private val retryPacing = RetryPacing()
    private val autoStopHandler = Handler(Looper.getMainLooper())
    private var autoStopRunnable: Runnable? = null

    private val systemReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    Log.i(TAG, "USB device attached")
                    handleUsbDeviceAttached()
                }
                android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    Log.i(TAG, "USB device detached")
                    refreshUsbState()
                }
                // Someone is at the phone: a tunnel that is down should not make them wait for a long sleep.
                Intent.ACTION_SCREEN_ON -> if (!up) wakeForCheck()
                // Phone unlocked: Android can now show Wireless debugging prompts for new Wi-Fis.
                Intent.ACTION_USER_PRESENT -> if (!up || (onWifi() && !wirelessDebuggingOn())) wakeForCheck()
                UsbRescue.ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(android.hardware.usb.UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    Log.i(TAG, "USB permission result: granted=$granted")
                    if (granted) {
                        UsbRescue.findAttachedAdbDevice(context)?.let { executeUsbRescue(it) }
                    } else {
                        refreshUsbState()
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = android.content.IntentFilter().apply {
            addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(UsbRescue.ACTION_USB_PERMISSION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(systemReceiver, filter)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // Satisfy startForeground() when ACTION_STOP arrives via startForegroundService (e.g. from adb),
            // otherwise Android kills the app process (and any open dashboard) 10 s later.
            runCatching { goForeground() }
            cancelAutoStop()
            setWanted(this, false)
            // Stop leaves no accessibility service on, so banking apps start again.
            AllowDialogService.switchOff(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_ASK_WIFI) {
            // The button only exists on the running tunnel's notification, so nothing else to start.
            Thread({ askForThisWifi() }, "ask-wifi").start()
            return START_STICKY
        }
        if (intent?.action == ACTION_RESCUE_USB) {
            handleUsbRescueAction()
            return START_STICKY
        }
        if (intent?.action == ACTION_CHECK && worker?.isAlive == true) {
            if (isAutoStopExpired()) {
                stopFromAutoStop()
                return START_NOT_STICKY
            }
            wakeForCheck()
            return if (autoStopAtMs > 0L) START_NOT_STICKY else START_STICKY
        }
        // No intent: Android restarting it after killing the process. Stop wins over that, and
        // over a check alarm left over from a process that died.
        if ((intent == null || intent.action == ACTION_CHECK) && !wanted(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.hasExtra(Config.EXTRA_AUTO_ALLOW_NEW_WIFI) == true) {
            Config.setAutoAllowNewWifi(this, intent.getBooleanExtra(Config.EXTRA_AUTO_ALLOW_NEW_WIFI, true))
        }
        val autoStopMs = intent?.getLongExtra(EXTRA_AUTO_STOP_MS, 0L) ?: 0L
        if (autoStopMs > 0L) {
            scheduleAutoStop(autoStopMs)
            // Keep timed support starts off after timeout or reboot.
            setWanted(this, false)
        } else if (intent != null && intent.action != ACTION_CHECK && intent.action != ACTION_ASK_WIFI &&
            intent.action != ACTION_RESCUE_USB && intent.action != ACTION_PAIR
        ) {
            cancelAutoStop()
        }
        val starting = worker?.isAlive != true
        if (starting) {
            synchronized(this) {
                status = "Starting…"
                up = false
            }
        }
        try {
            goForeground()
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException: a restart Android allowed to run but not
            // in the foreground. Stay wanted, so the next restart, update or icon press retries.
            Log.w(TAG, "not allowed into the foreground, waiting for the next start: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (starting) {
            synchronized(this) {
                running = true
            }
            createLocks()
            keepAwakeForCheck() // The first round's own lock comes after the check for a network.
            watchNetwork()
            worker = Thread({ keepTunnelUp() }, "adb-tunnel").also { it.start() }
        } else {
            if (up) AllowDialogService.expectServerKey(this)
            wakeForCheck()
        }
        if (intent == null) Log.i(TAG, "restarted by Android")
        intent?.let(::pairingCode)?.let { code ->
            val port = intent.getIntExtra(Config.EXTRA_PAIR_PORT, 0)
            Thread({ pair(code, port) }, "adb-pair").start()
        }
        return if (autoStopAtMs > 0L) START_NOT_STICKY else START_STICKY
    }

    override fun onDestroy() {
        cancelAutoStop()
        try {
            unregisterReceiver(systemReceiver)
        } catch (e: Exception) {
            // ignore
        }
        networkCallback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        networkCallback = null
        worker?.interrupt()
        worker = null
        // Disconnecting writes to the socket, which the main thread may not do.
        session?.let { Thread { it.disconnect() }.start() }
        synchronized(this) {
            running = false
            status = "Stopped"
            up = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        }
        getSystemService(AlarmManager::class.java).cancel(checkAlarm)
        releaseLocks()
        fallbackAttemptedNetwork = null
        wirelessWorkedNetwork = null
        lastWifiDecision = null
        verifyingBssid = null
        flippedBeforeUnlock = null
        Log.i(TAG, "stopped")
        super.onDestroy()
    }

    private fun keepTunnelUp() {
        // The last try failed: showing "Connecting" before the next one would repost the notification
        // each round, and on a Tab S6 that was 11,091 posts in under 16 hours of retrying.
        var failing = false
        try {
            while (!Thread.currentThread().isInterrupted) {
                if (isAutoStopExpired()) {
                    autoStopHandler.post { if (isAutoStopExpired()) stopFromAutoStop() }
                    break
                }
                // Left on by a process that died while a question was expected.
                AllowDialogService.switchOffUnlessExpected(this)
                keepAdbdOn()
                refreshAskButton()
                if (offline()) {
                    failing = false
                    waitForNetwork()
                    continue
                }
                offlineWakes.reset()
                holdAwake()
                val found = AdbPort.find(this, ::wirelessDebuggingOn)
                adbPort = found ?: 0
                if (found == null) {
                    waitForAdb()
                    continue
                }
                val port = if (rearmTcpMode(found)) TCP_MODE_PORT else found
                adbPort = port
                noteWirelessWorked(port)
                if (!failing) update("Connecting to the server…")
                // Read for every try: a pairing link applied while the tunnel runs (setup, or the
                // icon pressed before it) changes it, and a stale port is refused for good.
                val remotePort = Storage.of(this).getSharedPreferences(Config.PREFS, MODE_PRIVATE)
                    .getInt(Config.KEY_REMOTE_PORT, Config.DEFAULT_REMOTE_PORT)
                val connected = try {
                    connect()
                } catch (e: Exception) {
                    update("Server not reachable, retrying: ${e.message}")
                    failing = true
                    waitToRetry(RETRY_MS)
                    continue
                }
                session = connected
                var upSince = NOT_UP
                // Open for as long as the session, so the server's registry sees the phone leave.
                var regChannel: ChannelExec? = null
                try {
                    // The server port the forward is on: the fixed one, or the one the server picked.
                    val boundPort = if (remotePort > 0) {
                        connected.setPortForwardingR(AdbPort.LOOPBACK, remotePort, AdbPort.LOOPBACK, port)
                        remotePort
                    } else {
                        connected.setPortForwardingR(AdbPort.LOOPBACK, Config.DYNAMIC_REMOTE_PORT, AdbPort.LOOPBACK, port)
                        val channel = connected.openChannel("exec") as ChannelExec
                        regChannel = channel
                        channel.setCommand("register")
                        // Before connect, so the answer cannot arrive before anything reads it.
                        val answer = channel.inputStream
                        channel.connect(CONNECT_TIMEOUT_MS)
                        val line = readRegisterLine(channel, answer, REGISTER_TIMEOUT_MS)
                        Config.parseAssignedPort(line)
                            ?: throw IllegalStateException("Server did not return PORT=<n> for dynamic tunnel")
                    }
                    try {
                        connected.setPortForwardingL(
                            AdbPort.LOOPBACK, Config.LOCAL_HOME_PORT, AdbPort.LOOPBACK, Config.SERVER_HOME_PORT
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "home forward :${Config.LOCAL_HOME_PORT} failed: ${e.message}")
                    }
                    var current: Int = port
                    update(upText(boundPort, current), isUp = true)
                    // The server connects through the tunnel now; Android asks about its key the first time.
                    AllowDialogService.expectServerKey(this)
                    failing = false
                    upSince = SystemClock.elapsedRealtime()
                    while (connected.isConnected) {
                        letSleep()
                        nap(15_000)
                        // Woken by the timer, a network change, the check alarm or the session ending.
                        keepAwakeForCheck()
                        // A server that lost the session answers with a reset; give it a moment.
                        connected.sendKeepAliveMsg()
                        nap(2_000)
                        AllowDialogService.switchOffUnlessExpected(this)
                        if (Config.autoAllowNewWifi(this) && onWifi() && !wirelessDebuggingOn()) {
                            keepAdbdOn()
                        }
                        refreshAskButton()
                        if (!connected.isConnected) continue
                        // A Wireless debugging port dies with the Wi-Fi, TCP mode does not: move to
                        // it as soon as it is there, even while the current port still answers.
                        val next = when {
                            current != TCP_MODE_PORT && (AdbPort.isAdb(TCP_MODE_PORT) || rearmTcpMode(current)) -> TCP_MODE_PORT
                            AdbPort.isAdb(current) -> current
                            else -> {
                                keepAdbdOn()
                                AdbPort.find(this, ::wirelessDebuggingOn)
                            }
                        }
                        adbPort = next ?: 0
                        if (next == null) {
                            update(adbMissingText())
                            continue
                        }
                        if (next != current) {
                            connected.delPortForwardingR(AdbPort.LOOPBACK, boundPort)
                            connected.setPortForwardingR(AdbPort.LOOPBACK, boundPort, AdbPort.LOOPBACK, next)
                            current = next
                            if (current == TCP_MODE_PORT) AllowDialogService.expectServerKey(this)
                        }
                        noteWirelessWorked(current)
                        update(upText(boundPort, current), isUp = true)
                    }
                    update("Connection lost, reconnecting")
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    // Most often "remote port forwarding failed": the server still holds the port
                    // for a session lost on the previous network, until its keep-alive gives up.
                    update("Retrying: ${e.message}")
                    failing = true
                } finally {
                    holdAwake()
                    regChannel?.disconnect()
                    try {
                        connected.delPortForwardingL(AdbPort.LOOPBACK, Config.LOCAL_HOME_PORT)
                    } catch (_: Exception) {
                    }
                    connected.disconnect()
                    session = null
                }
                // A tunnel that falls over right after coming up has not earned a new awake window.
                if (upSince != NOT_UP && SystemClock.elapsedRealtime() - upSince >= HELD_MS) retryPacing.restart()
                waitToRetry(RETRY_MS)
            }
        } catch (e: InterruptedException) {
            // Stop was pressed.
        }
    }

    /**
     * Switches adbd to TCP mode over Wireless debugging [port], the job the server's re-arm does
     * through the tunnel. Paired phones only, and at most every [REARM_RETRY_MS], as it restarts
     * adbd. True when 5555 answers afterwards.
     */
    private fun rearmTcpMode(port: Int): Boolean {
        if (port == TCP_MODE_PORT || !WIRELESS_DEBUGGING || !SelfAdb.paired(this)) return false
        val now = SystemClock.elapsedRealtime()
        if (now < nextRearmAt) return false
        nextRearmAt = now + REARM_RETRY_MS
        try {
            SelfAdb.switchOnTcpMode(this, port, TCP_MODE_PORT)
            keyRefused = false
            Log.i(TAG, "switched adb to TCP mode over :$port")
        } catch (e: AdbKeyRefused) {
            Log.w(TAG, "adbd no longer accepts this app's key")
            keyRefused = true
            refreshAskButton()
            return false
        } catch (e: IOException) {
            Log.w(TAG, "could not switch adb to TCP mode: ${e.message}")
            return false
        }
        repeat(REARM_CHECKS) {
            nap(1_000)
            if (AdbPort.isAdb(TCP_MODE_PORT)) return true
        }
        return false
    }

    /** The code typed into the notification, or given as an extra to the icon. */
    private fun pairingCode(intent: Intent): String? =
        (RemoteInput.getResultsFromIntent(intent)?.getCharSequence(Config.EXTRA_PAIR_CODE)
            ?: intent.getStringExtra(Config.EXTRA_PAIR_CODE))?.toString()?.trim()?.takeIf { it.isNotEmpty() }

    private fun pair(code: String, port: Int) {
        val message = try {
            SelfAdb.pair(this, code, port)
            keyRefused = false
            nextRearmAt = 0
            "Paired with this phone's adb"
        } catch (e: WrongPairingCode) {
            "Wrong pairing code, or the dialog closed"
        } catch (e: IOException) {
            "Pairing failed: ${e.message}"
        }
        Log.i(TAG, message)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
        }
        refreshAskButton()
        wakeForCheck()
    }

    private fun upText(remotePort: Int, phonePort: Int) = "Up: server :$remotePort → phone :$phonePort"

    /**
     * The first line [channel] sends, without its line end, or null when it closes or [timeoutMs]
     * passes first. Polls, as JSch's channel stream has no read timeout.
     */
    private fun readRegisterLine(channel: ChannelExec, input: InputStream, timeoutMs: Long): String? {
        val line = StringBuilder()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline && line.length < MAX_REGISTER_LINE) {
            if (input.available() > 0) {
                val b = input.read()
                if (b < 0) return null
                if (b == '\n'.code) return line.toString()
                line.append(b.toChar())
            } else if (channel.isClosed) {
                return null
            } else {
                Thread.sleep(50)
            }
        }
        return null
    }

    /**
     * Probing every loopback port is not free, so without Wi-Fi it is retried only now and then.
     * Without Wireless debugging only 5555 is tried, which costs nothing.
     */
    private fun waitForAdb() {
        update(adbMissingText())
        waitToRetry(if (onWifi() || !WIRELESS_DEBUGGING) 5_000 else 30_000)
    }

    /**
     * Without a network there is nothing to try and nothing that needs the phone awake: the network
     * callback ends the wait. With Wi-Fi off the alarm is only there in case a callback never comes.
     * With Wi-Fi on, [offlineWakes] wakes the phone sooner, and each wake gets a short awake window
     * with a scan ([giveWifiAChance]), for a phone that lost its access point while frozen.
     */
    private fun waitForNetwork() {
        update("No network, waiting for one")
        val sleepMs = if (wifiEnabled()) {
            val woken = offlineWakes.woken
            val nextMs = offlineWakes.nextSleepMs()
            if (woken && giveWifiAChance(nextMs)) return
            nextMs
        } else {
            offlineWakes.reset()
            OFFLINE_CHECK_MS
        }
        letSleep(sleepMs)
        // Asked inside the lock: a network that comes right now cannot signal before the wait begins.
        napLock.withLock { if (offline()) networkChanged.await(sleepMs, TimeUnit.MILLISECONDS) }
    }

    private fun wifiEnabled(): Boolean =
        applicationContext.getSystemService(WifiManager::class.java)?.isWifiEnabled == true

    /**
     * Woken while offline with Wi-Fi on: awake for [OfflineWakes.WINDOW_MS] with a scan, which is
     * what makes Android look for the access point again. The alarm for the next wake, [nextWakeMs]
     * from now, is set before, so a phone that freezes in the window still wakes again. True if a
     * network came.
     */
    private fun giveWifiAChance(nextWakeMs: Long): Boolean {
        setCheckAlarm(nextWakeMs)
        sleepAllowed = false
        wakeLock?.acquire(OfflineWakes.WINDOW_MS)
        wifiLock?.acquire()
        // Deprecated and throttled (four in two minutes in the foreground), but still how an app asks.
        @Suppress("DEPRECATION")
        val scanning = runCatching {
            applicationContext.getSystemService(WifiManager::class.java)?.startScan() == true
        }.getOrDefault(false)
        Log.i(TAG, "offline with Wi-Fi on: awake ${OfflineWakes.WINDOW_MS / 1000} s for it (scan started: $scanning)")
        napLock.withLock { if (offline()) networkChanged.await(OfflineWakes.WINDOW_MS, TimeUnit.MILLISECONDS) }
        return !offline()
    }

    /**
     * Between two tries at building the tunnel: [awakeMs] while [retryPacing] keeps the phone awake
     * or someone is at it, after that with the locks let go until an alarm, the network or the
     * screen ends the sleep. With the screen on the phone is awake anyway and waiting long only
     * hides the fix someone just made, so that counts as a new start. The screen coming on ends a
     * sleep through [systemReceiver].
     */
    private fun waitToRetry(awakeMs: Long) {
        if (offline()) return // The loop's own check takes it from here, without waiting for [awakeMs].
        if (getSystemService(PowerManager::class.java).isInteractive) retryPacing.restart()
        val sleepMs = retryPacing.nextSleepMs(SystemClock.elapsedRealtime())
        if (sleepMs == 0L) {
            nap(awakeMs)
        } else {
            letSleep(sleepMs)
            nap(sleepMs)
        }
    }

    /**
     * On a Wi-Fi Android has not allowed, waiting brings nothing: someone has to answer Android's
     * question, and the button asks it again. A Galaxy S10+ (Android 12) forgets its allowed Wi-Fi
     * with every restart, so there this is what a restart without a USB cable ends in.
     */
    private fun adbMissingText() = when {
        !WIRELESS_DEBUGGING -> "adb is not on port 5555: connect USB and run adb tcpip 5555"
        !onWifi() -> "adb is off since the phone restarted: join any Wi-Fi once"
        !wirelessDebuggingOn() && wantAskButton() -> "Not allowed on this Wi-Fi: press Ask for this Wi-Fi"
        else -> "Waiting for Wireless debugging"
    }

    private fun wirelessDebuggingOn(): Boolean =
        WIRELESS_DEBUGGING && Settings.Global.getInt(contentResolver, ADB_WIFI_ENABLED, 0) == 1

    private fun connect(): Session {
        val jsch = JSch()
        val host = Config.serverHost(this)
        val port = Config.serverPort(this)
        val user = Config.serverUser(this)
        val hostKey = Config.serverHostKey(this)
        val knownHostEntry = if (port == 22) "$host $hostKey\n" else "[$host]:$port $hostKey\n"
        jsch.setKnownHosts(ByteArrayInputStream(knownHostEntry.toByteArray()))
        jsch.addIdentity("adbtunnel", Keys.privateKey(this), Keys.publicKey(this).toByteArray(), null)
        val s = jsch.getSession(user, host, port)
        s.setConfig("StrictHostKeyChecking", "yes")
        s.setConfig("PreferredAuthentications", "publickey")
        // Only algorithms Android's own providers implement, so nothing depends on JSch probing.
        s.setConfig("server_host_key", "ecdsa-sha2-nistp256")
        s.setConfig("PubkeyAcceptedAlgorithms", "ecdsa-sha2-nistp256")
        s.setConfig("kex", "ecdh-sha2-nistp256")
        s.setConfig("cipher.c2s", "aes128-gcm@openssh.com,aes128-ctr")
        s.setConfig("cipher.s2c", "aes128-gcm@openssh.com,aes128-ctr")
        s.setConfig("mac.c2s", "hmac-sha2-256-etm@openssh.com,hmac-sha2-256")
        s.setConfig("mac.s2c", "hmac-sha2-256-etm@openssh.com,hmac-sha2-256")
        s.setSocketFactory(WatchedSockets())
        s.setServerAliveInterval(30_000)
        s.setServerAliveCountMax(3)
        s.connect(CONNECT_TIMEOUT_MS)
        return s
    }

    /**
     * A move between Wi-Fi and mobile data leaves the SSH socket dead without an error, and the
     * keep-alives would only notice after 90 s. So on a new default network the session is dropped
     * straight away and the loop woken to build a new one. A network also ends [waitForNetwork], and
     * losing the last one has the loop find that out now, not at the next check alarm.
     */
    private fun watchNetwork() {
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null

            override fun onAvailable(network: Network) {
                val previous = current
                current = network
                if (previous != null && previous != network) {
                    Log.i(TAG, "default network changed, reconnecting")
                    session?.let { Thread { it.disconnect() }.start() }
                }
                refreshAskButton()
                retryPacing.restart()
                wakeForCheck()
            }

            override fun onLost(network: Network) {
                refreshAskButton()
                wakeForCheck()
            }

            // Doze can hide the network from this app, which [offline] then sees as none.
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (!blocked) wakeForCheck()
            }
        }
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback)
        networkCallback = callback
    }

    /** Sleeps up to [ms], or less when the network changes. Stop still ends it by interrupting. */
    private fun nap(ms: Long) {
        napLock.withLock { networkChanged.await(ms, TimeUnit.MILLISECONDS) }
    }

    @Suppress("DEPRECATION") // allNetworks: a Wi-Fi without internet is not the default network, but counts here.
    private fun currentWifiNetwork(): Network? {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        return cm.allNetworks.firstOrNull { isWifiClient(cm.getNetworkCapabilities(it)) }
    }

    /**
     * Joined to a Wi-Fi. Since Android 15 this phone's own hotspot shows up as a Wi-Fi network too,
     * marked LOCAL_NETWORK; without leaving that out, sharing mobile data counted as an unknown Wi-Fi.
     */
    private fun isWifiClient(caps: NetworkCapabilities?): Boolean {
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK)
    }

    private fun onWifi(): Boolean = currentWifiNetwork() != null

    /** Airplane mode or simply no signal: no default network, not even a Wi-Fi without internet. */
    private fun offline(): Boolean =
        getSystemService(ConnectivityManager::class.java).activeNetwork == null && !onWifi()

    private fun currentBssid(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return null
            @Suppress("DEPRECATION")
            try {
                for (network in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    if (isWifiClient(caps)) {
                        val wifiInfo = caps.transportInfo as? WifiInfo
                        val bssid = AllowedWifi.clean(wifiInfo?.bssid)
                        if (bssid != null) return bssid
                    }
                }
            } catch (e: Exception) {
                // Permission or security exception
            }
        }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val bssid = try { wm?.connectionInfo?.bssid } catch (e: Exception) { null }
        return AllowedWifi.clean(bssid)
    }

    private fun canReadLocation(): Boolean {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lm = getSystemService(LocationManager::class.java)
            return lm?.isLocationEnabled == true
        }
        @Suppress("DEPRECATION")
        return Settings.Secure.getInt(
            contentResolver,
            Settings.Secure.LOCATION_MODE,
            Settings.Secure.LOCATION_MODE_OFF
        ) != Settings.Secure.LOCATION_MODE_OFF
    }

    private fun logWifiDecision(key: String, message: String, warn: Boolean = false) {
        if (key != lastWifiDecision) {
            lastWifiDecision = key
            if (warn) Log.w(TAG, message) else Log.i(TAG, message)
        }
    }

    private fun verifyWifi(bssid: String) {
        verifyingBssid = bssid
        Thread({
            try {
                Thread.sleep(5_000)
                // Roamed meanwhile (router ↔ extender): the reading says nothing about [bssid].
                if (currentBssid() != bssid) return@Thread
                if (Settings.Global.getInt(contentResolver, ADB_WIFI_ENABLED, 0) == 1) {
                    allowedWifi.add(bssid)
                    autoAllowWifi.markAllowed(bssid)
                    Log.i(TAG, "learned allowed Wi-Fi: $bssid")
                    refreshAskButton()
                } else if (!Storage.unlocked(this)) {
                    // Android asks, but its question cannot be answered before the first unlock
                    // (S10+, 2026-10-25: only the lock screen to be seen), so it says nothing about the access point.
                    flippedBeforeUnlock = bssid
                    Log.i(TAG, "Wireless debugging flipped back to 0 on $bssid before the unlock; asking again after it")
                } else {
                    allowedWifi.remove(bssid)
                    Log.i(TAG, "Wireless debugging flipped back to 0 on $bssid; not allowed")
                }
            } catch (e: InterruptedException) {
                // Interrupted
            } finally {
                if (verifyingBssid == bssid) verifyingBssid = null
            }
        }, "verify-wifi").start()
    }

    /**
     * adb answered on a Wireless debugging port, so Android allows the access point the phone is on,
     * whatever its BSSID is. Remembered for the fallback in [keepAdbdOn].
     */
    private fun noteWirelessWorked(port: Int) {
        if (port == TCP_MODE_PORT || !wirelessDebuggingOn()) return
        wirelessWorkedNetwork = currentWifiNetwork() ?: return
        wirelessWorkedAt = SystemClock.elapsedRealtime()
    }

    /**
     * Wireless debugging worked on this Wi-Fi connection a moment ago, and the last try is not too
     * recent: the phone is most likely still at the same access point, so one more try is safe.
     */
    private fun workedLately(wifiNetwork: Network): Boolean {
        if (wirelessWorkedNetwork != wifiNetwork) return false
        val now = SystemClock.elapsedRealtime()
        return now - wirelessWorkedAt < FALLBACK_WORKED_MS && now - fallbackAttemptedAt >= FALLBACK_RETRY_MS
    }

    private fun verifyFallback() {
        Thread({
            try {
                Thread.sleep(5_000)
                if (!onWifi()) return@Thread
                if (Settings.Global.getInt(contentResolver, ADB_WIFI_ENABLED, 0) == 1) {
                    currentBssid()?.let { allowedWifi.add(it) }
                    refreshAskButton()
                }
            } catch (e: InterruptedException) {
                // Interrupted
            }
        }, "verify-fallback").start()
    }

    /**
     * Needs WRITE_SECURE_SETTINGS and location permissions (granted over adb):
     * adb shell pm grant ch.heuscher.adbtunnel android.permission.WRITE_SECURE_SETTINGS
     * adb shell pm grant ch.heuscher.adbtunnel android.permission.ACCESS_FINE_LOCATION
     * adb shell pm grant ch.heuscher.adbtunnel android.permission.ACCESS_BACKGROUND_LOCATION
     *
     * USB debugging stays on so that adbd is not stopped when the Wi-Fi goes: Android stops it once
     * USB and Wireless debugging are both off, and TCP mode dies with it. Wireless debugging is only
     * switched on when the current Wi-Fi BSSID is in the allowed set, to prevent Android from asking
     * "Debugging über WLAN in diesem Netzwerk zulassen?" on unknown networks.
     */
    private fun isUnlockedForDialog(): Boolean {
        if (!Storage.unlocked(this)) return false
        val km = getSystemService(KeyguardManager::class.java)
        return km == null || !km.isKeyguardLocked
    }

    private fun keepAdbdOn() {
        try {
            if (Settings.Global.getInt(contentResolver, Settings.Global.ADB_ENABLED, 0) != 1) {
                Settings.Global.putInt(contentResolver, Settings.Global.ADB_ENABLED, 1)
                Log.i(TAG, "switched USB debugging on")
            }
            if (!WIRELESS_DEBUGGING) return
            val wifiNetwork = currentWifiNetwork()
            if (wifiNetwork == null) {
                fallbackAttemptedNetwork = null
                lastWifiDecision = "not_on_wifi"
                return
            }
            val bssid = currentBssid()
            val wifiEnabled = Settings.Global.getInt(contentResolver, ADB_WIFI_ENABLED, 0) == 1

            if (bssid != null) {
                if (verifyingBssid == bssid) {
                    // A 5 s check is running; it decides.
                } else if (wifiEnabled) {
                    // On right after roaming can still be the previous access point's "on", so it is
                    // only learned once it stays on here for 5 s.
                    if (!allowedWifi.contains(bssid)) verifyWifi(bssid)
                    logWifiDecision("allowed:$bssid:on", "Wireless debugging is on; Wi-Fi $bssid is allowed")
                } else if (allowedWifi.contains(bssid) && flippedBeforeUnlock == bssid && !Storage.unlocked(this)) {
                    logWifiDecision("allowed:$bssid:wait_unlock", "Wi-Fi $bssid is allowed; Android asks again, waiting for the unlock to answer")
                } else if (allowedWifi.contains(bssid)) {
                    flippedBeforeUnlock = null
                    AllowDialogService.expectQuestion(this, bssid)
                    Settings.Global.putInt(contentResolver, ADB_WIFI_ENABLED, 1)
                    logWifiDecision("allowed:$bssid:switched_on", "switched Wireless debugging on for allowed Wi-Fi $bssid")
                    verifyWifi(bssid)
                } else {
                    when (autoAllowWifi.shouldAttempt(bssid, Config.autoAllowNewWifi(this), isUnlockedForDialog())) {
                        AutoAllowWifi.Decision.ALLOW -> {
                            flippedBeforeUnlock = null
                            AllowDialogService.expectQuestion(this, bssid)
                            Settings.Global.putInt(contentResolver, ADB_WIFI_ENABLED, 1)
                            logWifiDecision("auto_allow:$bssid", "new Wi-Fi $bssid; switched Wireless debugging on to auto-allow")
                            verifyWifi(bssid)
                        }
                        AutoAllowWifi.Decision.WAIT_UNLOCK -> {
                            logWifiDecision("auto_allow_wait_unlock:$bssid", "new Wi-Fi $bssid; waiting for unlock to auto-allow")
                        }
                        AutoAllowWifi.Decision.COOLDOWN -> {
                            logWifiDecision("auto_allow_cooldown:$bssid", "new Wi-Fi $bssid; auto-allow on cooldown, leaving Wireless debugging off")
                        }
                        AutoAllowWifi.Decision.DISABLED -> {
                            logWifiDecision("disallowed:$bssid", "Wi-Fi $bssid is not in allowed set, leaving Wireless debugging off")
                        }
                    }
                }
            } else if (!canReadLocation()) {
                // Fallback when BSSID cannot be read at all (permission missing or location off):
                // try once per Wi-Fi connection (per Network object), and again when Android
                // switched it off although adb answered here within the last minutes — a phone
                // that just restarted flips between Wi-Fi and mobile data and loses it that way.
                val allowAny = Config.autoAllowNewWifi(this) && isUnlockedForDialog()
                if (wifiEnabled) {
                    fallbackAttemptedNetwork = wifiNetwork
                    logWifiDecision("fallback_on:$wifiNetwork", "Wireless debugging is on for network $wifiNetwork (BSSID unavailable)")
                } else if (fallbackAttemptedNetwork != wifiNetwork) {
                    fallbackAttemptedNetwork = wifiNetwork
                    fallbackAttemptedAt = SystemClock.elapsedRealtime()
                    AllowDialogService.expectQuestion(this, null, allowAny = allowAny)
                    Settings.Global.putInt(contentResolver, ADB_WIFI_ENABLED, 1)
                    logWifiDecision("fallback_try:$wifiNetwork", "BSSID unknown; trying Wireless debugging once for network $wifiNetwork")
                    verifyFallback()
                } else if (workedLately(wifiNetwork)) {
                    fallbackAttemptedAt = SystemClock.elapsedRealtime()
                    AllowDialogService.expectQuestion(this, null, allowAny = allowAny)
                    Settings.Global.putInt(contentResolver, ADB_WIFI_ENABLED, 1)
                    logWifiDecision("fallback_retry:$wifiNetwork", "BSSID unknown, but Wireless debugging worked on network $wifiNetwork a moment ago; switched it on again")
                } else {
                    logWifiDecision("fallback_skip:$wifiNetwork", "BSSID unknown and Wireless debugging was reset to 0; leaving off on network $wifiNetwork")
                }
            } else {
                logWifiDecision("unknown_bssid", "Wi-Fi BSSID is unknown, leaving Wireless debugging off")
            }
        } catch (e: SecurityException) {
            logWifiDecision("security_exception", "cannot switch debugging on: WRITE_SECURE_SETTINGS not granted", warn = true)
        }
    }

    /**
     * Makes Android ask "Debugging über WLAN in diesem Netzwerk zulassen?" for the Wi-Fi the phone
     * is on now, so someone standing next to the phone can allow it once for good. Android asks
     * only when Wireless debugging is switched on while on an access point not allowed yet, so it is
     * switched off and on again; on an access point already allowed that passes silently. Android
     * remembers the access point (BSSID), not the Wi-Fi name: a router with an extender needs this
     * once near each of them. When allowed, the BSSID is learned and remembered.
     *
     * Needs WRITE_SECURE_SETTINGS and location permissions (granted over adb):
     * adb shell pm grant ch.heuscher.adbtunnel android.permission.WRITE_SECURE_SETTINGS
     * adb shell pm grant ch.heuscher.adbtunnel android.permission.ACCESS_FINE_LOCATION
     * adb shell pm grant ch.heuscher.adbtunnel android.permission.ACCESS_BACKGROUND_LOCATION
     *
     * TCP mode (port 5555), which the tunnel prefers, is not touched by this.
     */
    private fun askForThisWifi() {
        // Pressed on a notification from before the Wi-Fi went: nothing to ask. Only logged — the
        // status line belongs to the tunnel loop, which would not write "Up" back while adb answers.
        if (!onWifi()) {
            Log.i(TAG, "Ask for this Wi-Fi: not on Wi-Fi")
            refreshAskButton()
            return
        }
        try {
            Settings.Global.putInt(contentResolver, ADB_WIFI_ENABLED, 0)
            Thread.sleep(1_000)
            Settings.Global.putInt(contentResolver, ADB_WIFI_ENABLED, 1)
            Log.i(TAG, "switched Wireless debugging off and on, so Android asks for this Wi-Fi")
            currentWifiNetwork()?.let { fallbackAttemptedNetwork = it }
            val startBssid = currentBssid()
            val deadline = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(2_000)
                if (!onWifi()) break
                if (currentBssid() != startBssid) break // roamed: the answer was for another access point
                if (Settings.Global.getInt(contentResolver, ADB_WIFI_ENABLED, 0) == 1) {
                    Thread.sleep(5_000)
                    if (!onWifi()) break
                    if (currentBssid() != startBssid) break
                    if (Settings.Global.getInt(contentResolver, ADB_WIFI_ENABLED, 0) == 1) {
                        val bssid = currentBssid() ?: startBssid
                        if (bssid != null) {
                            allowedWifi.add(bssid)
                            Log.i(TAG, "learned allowed Wi-Fi: $bssid")
                        }
                        refreshAskButton()
                        break
                    }
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Ask for this Wi-Fi: WRITE_SECURE_SETTINGS not granted")
        } catch (e: InterruptedException) {
            // Only the sleep; nothing to undo — the tunnel loop switches it back on anyway.
        }
    }

    /** Anything but an "Up" line counts as down: waiting, connecting, retrying. */
    private fun update(text: String, isUp: Boolean = false) = synchronized(this) {
        if (!running) return
        if (text == status && isUp == up) return
        status = text
        up = isUp
        Log.i(TAG, text)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
    }

    private fun handleUsbRescueAction() {
        val adbDev = UsbRescue.findAttachedAdbDevice(this)
        if (adbDev == null) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(this, "No ADB USB device found", android.widget.Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (!UsbRescue.hasUsbPermission(this, adbDev.device)) {
            UsbRescue.requestUsbPermission(this, adbDev.device)
            return
        }
        if (UsbRescue.isRecentlyRescued(adbDev.device)) {
            // A tap on the button should not do nothing silently.
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(applicationContext, "USB device was just rescued; try again in 30 s", android.widget.Toast.LENGTH_SHORT).show()
            }
            return
        }
        executeUsbRescue(adbDev)
    }

    private fun handleUsbDeviceAttached() {
        val adbDev = UsbRescue.findAttachedAdbDevice(this)
        if (adbDev != null) {
            if (UsbRescue.hasUsbPermission(this, adbDev.device)) {
                executeUsbRescue(adbDev)
            } else {
                UsbRescue.requestUsbPermission(this, adbDev.device)
            }
        }
        refreshUsbState()
    }

    private fun executeUsbRescue(adbDev: UsbRescue.AdbDevice) {
        if (UsbRescue.isRecentlyRescued(adbDev.device)) return
        val devName = adbDev.device.productName ?: adbDev.device.deviceName
        Log.i(TAG, "Auto-rescuing attached USB device: $devName")
        UsbRescue.rescueAttachedAsync(this) { success, msg ->
            if (success) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(applicationContext, msg, android.widget.Toast.LENGTH_LONG).show()
                }
            } else if (!msg.contains("duplicate") && !msg.contains("cooldown")) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(applicationContext, msg, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            refreshUsbState()
        }
    }

    private fun refreshUsbState() = synchronized(this) {
        if (!running) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
    }

    /**
     * "Ask for this Wi-Fi" only makes sense on a Wi-Fi not allowed yet: off Wi-Fi there is nothing to
     * ask, and on an allowed access point it would only switch Wireless debugging off and on. An
     * unreadable BSSID counts as not allowed. Re-posts the notification when that changes, which
     * also turns the icon orange or back. Likewise for the Pair button.
     */
    private fun refreshAskButton() = synchronized(this) {
        if (!running) return
        if (wantAskButton() != askShown || wantPairButton() != pairShown) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
        }
    }

    private fun wantAskButton(): Boolean = WIRELESS_DEBUGGING && onWifi() &&!allowedWifi.contains(currentBssid())

    /** Only on a Wireless debugging port: a phone in TCP mode has no use for it, and nobody to press it. */
    private fun wantPairButton(): Boolean =
        WIRELESS_DEBUGGING && adbPort != 0 && adbPort != TCP_MODE_PORT && (keyRefused || !SelfAdb.paired(this))

    private fun goForeground() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "adb tunnel", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = notification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun notification(): Notification {
        val stop = PendingIntent.getService(
            this, 0, Intent(this, TunnelService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val askWifi = PendingIntent.getService(
            this, 1, Intent(this, TunnelService::class.java).setAction(ACTION_ASK_WIFI), PendingIntent.FLAG_IMMUTABLE
        )
        val showAsk = wantAskButton()
        askShown = showAsk
        val builder = Notification.Builder(this, CHANNEL)
            // Full-colour icons rather than the usual white mask: One UI shows them in colour in the
            // status bar — green with arrows while up, whatever the Wi-Fi: a tunnel that works has
            // nothing to ask. Orange with a question mark while down on a Wi-Fi not allowed yet
            // (asking may be what is missing), red with a cross otherwise.
            .setSmallIcon(
                when {
                    up -> R.mipmap.ic_tunnel_up
                    showAsk -> R.mipmap.ic_tunnel_unknown_wifi
                    else -> R.mipmap.ic_tunnel_down
                }
            )
            .setContentTitle("adb tunnel")
            .setContentText(status)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat_tunnel), "Stop", stop).build()
            )
        if (showAsk) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stat_tunnel), "Ask for this Wi-Fi", askWifi
                ).build()
            )
        }
        val adbDev = UsbRescue.findAttachedAdbDevice(this)
        if (adbDev != null) {
            val devName = adbDev.device.productName ?: adbDev.device.deviceName
            val rescueUsb = PendingIntent.getService(
                this, 3, Intent(this, TunnelService::class.java).setAction(ACTION_RESCUE_USB),
                PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stat_tunnel), "Rescue $devName (5555)", rescueUsb
                ).build()
            )
        }
        val showPair = wantPairButton()
        pairShown = showPair
        if (showPair) {
            // Mutable, or the typed code would not arrive.
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pair = PendingIntent.getService(
                this, 4, Intent(this, TunnelService::class.java).setAction(ACTION_PAIR),
                PendingIntent.FLAG_UPDATE_CURRENT or mutable
            )
            builder.addAction(
                Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat_tunnel), "Pair", pair)
                    .addRemoteInput(RemoteInput.Builder(Config.EXTRA_PAIR_CODE).setLabel("Pairing code").build())
                    .build()
            )
        }
        return builder.build()
    }

    @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF: the low-latency mode only holds while in the foreground UI.
    private fun createLocks() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "adbtunnel:tunnel")
            .apply { setReferenceCounted(false) }
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "adbtunnel:tunnel")
            .apply { setReferenceCounted(false) }
    }

    /**
     * Sockets for the SSH session that wake the loop when the server ends it. With the phone asleep
     * the loop's timer stands still, so without this a closed session stayed unnoticed until the
     * next check alarm, up to a quarter of an hour.
     */
    private inner class WatchedSockets : SocketFactory {
        override fun createSocket(host: String, port: Int): Socket =
            Socket().apply { connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS) }

        override fun getInputStream(socket: Socket): InputStream =
            object : FilterInputStream(socket.getInputStream()) {
                override fun read(): Int = watched { super.read() }
                override fun read(b: ByteArray, off: Int, len: Int): Int = watched { super.read(b, off, len) }
            }

        override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()

        private fun watched(read: () -> Int): Int =
            try {
                read().also { if (it < 0) sessionEnded() }
            } catch (e: SocketTimeoutException) {
                throw e // JSch's cue for a keep-alive, not an end
            } catch (e: IOException) {
                sessionEnded()
                throw e
            }

        /** Only a loop that let go of the locks waits for it; while building, it would skip the wait. */
        private fun sessionEnded() {
            if (sleepAllowed) wakeForCheck()
        }
    }

    /** Wakes the loop for a check now, from the check alarm or a session that ended. */
    private fun wakeForCheck() {
        if (isAutoStopExpired()) {
            autoStopHandler.post { if (isAutoStopExpired()) stopFromAutoStop() }
            return
        }
        keepAwakeForCheck()
        napLock.withLock { networkChanged.signalAll() }
    }

    /** A short timed lock for one check; never shortens the longer one [holdAwake] took. */
    private fun keepAwakeForCheck() {
        wakeLock?.takeIf { !it.isHeld }?.acquire(CHECK_AWAKE_MS)
    }

    private val checkAlarm: PendingIntent by lazy {
        PendingIntent.getService(
            this, 2, Intent(this, TunnelService::class.java).setAction(ACTION_CHECK), PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Building the tunnel: one try must not stall in deep sleep. Timed, so nothing that goes wrong
     * in the loop can keep the phone awake past [HOLD_AWAKE_MS]; each round takes it anew. The alarm
     * stays set meanwhile, in case the phone falls asleep in a try that outlasted the lock.
     */
    private fun holdAwake() {
        sleepAllowed = false
        setCheckAlarm(CHECK_ALARM_MS)
        wakeLock?.acquire(HOLD_AWAKE_MS)
        wifiLock?.acquire()
    }

    /**
     * Nothing to do for now: the phone may sleep, and Wi-Fi may save power, until [checkInMs] from
     * now at the latest. Each call moves the check alarm on, so it only fires when no check ran.
     */
    private fun letSleep(checkInMs: Long = CHECK_ALARM_MS) {
        setCheckAlarm(checkInMs)
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        sleepAllowed = true
    }

    private fun setCheckAlarm(inMs: Long) {
        getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + inMs, checkAlarm
        )
    }

    private fun releaseLocks() {
        sleepAllowed = false
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        wifiLock = null
    }

    private fun isAutoStopExpired(): Boolean {
        val deadline = autoStopAtMs
        return deadline > 0L && System.currentTimeMillis() >= deadline
    }

    /**
     * Fires a check at the support deadline. The handler alone counts uptime, which stands still
     * in deep sleep, so without this a 30-minute support tunnel could stay open until the next
     * regular check — up to [OFFLINE_CHECK_MS] later. Its own request code: [setCheckAlarm] keeps
     * moving the regular one.
     */
    private val autoStopAlarm: PendingIntent by lazy {
        PendingIntent.getService(
            this, 5, Intent(this, TunnelService::class.java).setAction(ACTION_CHECK), PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun cancelAutoStop() {
        autoStopRunnable?.let { autoStopHandler.removeCallbacks(it) }
        autoStopRunnable = null
        if (autoStopAtMs > 0L) getSystemService(AlarmManager::class.java).cancel(autoStopAlarm)
        autoStopAtMs = 0L
    }

    private fun scheduleAutoStop(autoStopMs: Long) {
        cancelAutoStop()
        autoStopAtMs = System.currentTimeMillis() + autoStopMs
        val task = Runnable { stopFromAutoStop() }
        autoStopRunnable = task
        autoStopHandler.postDelayed(task, autoStopMs)
        getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + autoStopMs, autoStopAlarm
        )
    }

    private fun stopFromAutoStop() {
        cancelAutoStop()
        setWanted(this, false)
        AllowDialogService.switchOff(this)
        stopSelf()
    }

    companion object {
        @Volatile var running = false
        @Volatile var status = "Starting…"
        @Volatile var up = false
        @Volatile var autoStopAtMs: Long = 0L

        /**
         * Whether the tunnel should be running: set by pressing the icon, cleared only by Stop.
         *
         * Versions before this did not record it. For them, a phone whose icon was ever pressed —
         * it has a login key, made on the first press — counts as wanted, so the update that
         * brings this in also brings the running tunnel back.
         */
        fun wanted(context: Context): Boolean {
            val prefs = Storage.of(context).getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE)
            return if (prefs.contains(Config.KEY_WANTED)) prefs.getBoolean(Config.KEY_WANTED, false)
            else Keys.exists(context)
        }

        fun setWanted(context: Context, wanted: Boolean) {
            // commit, not apply: after Stop the process may be gone before an apply is written.
            Storage.of(context).getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(Config.KEY_WANTED, wanted).commit()
        }

        /** Starts the tunnel as a timed session that stays off after timeout or reboot. */
        fun startTimed(context: Context, autoStopMs: Long) {
            setWanted(context, false)
            context.startForegroundService(
                Intent(context, TunnelService::class.java).putExtra(EXTRA_AUTO_STOP_MS, autoStopMs)
            )
        }

        const val ACTION_STOP = "ch.heuscher.adbtunnel.STOP"
        const val EXTRA_AUTO_STOP_MS = "autoStopMs"
        const val SETUP_AUTO_STOP_MS = 45 * 60_000L
        private const val ACTION_ASK_WIFI = "ch.heuscher.adbtunnel.ASK_WIFI"
        private const val ACTION_RESCUE_USB = "ch.heuscher.adbtunnel.RESCUE_USB"
        private const val ACTION_CHECK = "ch.heuscher.adbtunnel.CHECK"
        private const val ACTION_PAIR = "ch.heuscher.adbtunnel.PAIR"
        private const val CHANNEL = "tunnel"
        private const val NOTIFICATION_ID = 1
        private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
        /**
         * Wireless debugging came with Android 11. Android 8.1 to 10 (Huawei's EMUI 12) have only TCP mode,
         * which a restart switches off and nothing but USB switches on again: the server's re-arm
         * needs a working adb to send `adb tcpip`, and without Wireless debugging there is none.
         */
        private val WIRELESS_DEBUGGING = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        /** The port the server's `adb tcpip` puts adbd on. */
        private const val TCP_MODE_PORT = 5555
        private const val REARM_RETRY_MS = 5 * 60_000L
        /** Seconds adbd gets to come back on 5555. */
        private const val REARM_CHECKS = 6
        /** How long after adb last answered over Wireless debugging the fallback still retries. */
        private const val FALLBACK_WORKED_MS = 10 * 60_000L
        private const val FALLBACK_RETRY_MS = 30_000L
        /** One check of a running tunnel: probe adbd, maybe move the forward. */
        private const val CHECK_AWAKE_MS = 10_000L
        /** A safety limit, not how long a try takes: the port scan alone has taken six minutes. */
        private const val HOLD_AWAKE_MS = 10 * 60_000L
        private const val RETRY_MS = 10_000L
        /** How long a tunnel has to stay up to count as working again. */
        private const val HELD_MS = 60_000L
        private const val NOT_UP = -1L
        private const val CONNECT_TIMEOUT_MS = 15_000
        // How long a dynamic tunnel waits for the server's PORT=<n>, and how long that line may be.
        private const val REGISTER_TIMEOUT_MS = 10_000L
        private const val MAX_REGISTER_LINE = 64
        /** Doze lets an idle alarm through at most every 9 minutes. */
        private const val CHECK_ALARM_MS = 10 * 60_000L
        /** Only for a network callback that never came, so an airplane-mode night stays quiet. */
        private const val OFFLINE_CHECK_MS = 30 * 60_000L
    }
}
