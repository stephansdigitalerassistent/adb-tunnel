package ch.heuscher.adbtunnel

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.io.DataInputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Finds the port this phone's adbd is listening on.
 *
 * Wireless debugging picks a new random port every time it is switched on, and a reboot or system
 * update also drops the fixed 5555 that `adb tcpip` sets — which is exactly what left the old
 * tunnel pointing at nothing. So nothing here is trusted from memory: 5555 is tried first, then
 * the port of the last search, then the port adbd announces over mDNS, then every ephemeral port
 * on loopback, and a listener only counts when it answers an adb handshake.
 */
object AdbPort {
    const val FIXED = 5555
    private val EPHEMERAL = 32768..60999

    // Few threads: with 64 a Galaxy S10+ spent over a minute per pass at full load and still
    // missed the port adbd was listening on. Even with 8 it leaves hundreds of connects without an
    // answer, so the first pass does not wait long for one and the second look does.
    private const val SCAN_THREADS = 8
    private const val SCAN_TIMEOUT_MS = 300
    private const val RETRY_TIMEOUT_MS = 2_000
    private const val RETRY_BUDGET_MS = 30_000
    private const val FIXED_RECHECK_MS = 2_000L
    private const val NONE = -1

    /** What adbd announces its Wireless debugging port as, for `adb mdns services` to find. */
    private const val MDNS_CONNECT = "_adb-tls-connect._tcp"
    private const val MDNS_WAIT_MS = 5_000L

    /** What adbd announces only while Android's pairing dialog is open. */
    private const val MDNS_PAIRING = "_adb-tls-pairing._tcp"
    private const val PAIRING_WAIT_MS = 10_000L

    /** The port of the last successful search: adbd keeps it until Wireless debugging restarts. */
    @Volatile
    private var lastFound = NONE

    /**
     * [wirelessOn] reads Android's Wireless debugging switch. While it is off adbd listens on no
     * port but the fixed one, so there is nothing to search for: Android switches it back off
     * when it asks whether to allow this Wi-Fi, and a scan then only costs minutes.
     */
    fun find(context: Context, wirelessOn: () -> Boolean): Int? {
        if (isAdb(FIXED)) return FIXED
        if (!wirelessOn()) return null
        lastFound.takeIf { it != NONE && isAdb(it) }?.let { return it }
        mdns(context, MDNS_CONNECT, MDNS_WAIT_MS) { isAdb(it.port) }?.let {
            lastFound = it
            return it
        }
        return scan(wirelessOn)
    }

    /**
     * The Wireless debugging port, the one that speaks TLS, for this app's own adb client
     * ([SelfAdb]): never [FIXED], which TCP mode opens in the clear. A phone the tunnel ran on
     * before keeps 5555 open, and the setup then failed with "adbd on :5555 does not ask for TLS"
     * (Boox, 2026-12-05).
     */
    fun findTls(context: Context, wirelessOn: () -> Boolean): Int? {
        if (!wirelessOn()) return null
        lastFound.takeIf { it != NONE && it != FIXED && isAdb(it) }?.let { return it }
        mdns(context, MDNS_CONNECT, MDNS_WAIT_MS) { it.port != FIXED && isAdb(it.port) }?.let {
            lastFound = it
            return it
        }
        return scan(wirelessOn, takeFixed = false)
    }

    /**
     * Asks Android's service discovery for the port instead of trying them all: a few seconds
     * where the scan takes a minute or two on a slow phone. Other phones on the Wi-Fi announce
     * theirs too, so a port only counts when [accept] says it is this phone's.
     */
    private fun mdns(context: Context, type: String, waitMs: Long, accept: (NsdServiceInfo) -> Boolean): Int? {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return null
        val started = System.currentTimeMillis()
        val deadline = started + waitMs
        val announced = LinkedBlockingQueue<NsdServiceInfo>()
        val discovery = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { announced.add(info) }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, error: Int) {}
            override fun onStopDiscoveryFailed(type: String, error: Int) {}
        }
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, discovery)
        } catch (e: Exception) {
            Log.w(TAG, "mDNS: ${e.message}")
            return null
        }
        try {
            while (true) {
                val info = announced.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS) ?: break
                // One at a time: before Android 14 a second resolve fails while one is running.
                val resolved = LinkedBlockingQueue<NsdServiceInfo>()
                val failed = NsdServiceInfo()
                @Suppress("DEPRECATION")
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(info: NsdServiceInfo) { resolved.add(info) }
                    override fun onResolveFailed(info: NsdServiceInfo, error: Int) { resolved.add(failed) }
                })
                val service = resolved.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS) ?: break
                if (service !== failed && accept(service)) {
                    Log.i(TAG, "mDNS $type: ${service.port} after ${System.currentTimeMillis() - started} ms")
                    return service.port
                }
            }
            Log.i(TAG, "mDNS $type: nothing after ${System.currentTimeMillis() - started} ms")
            return null
        } finally {
            try {
                nsd.stopServiceDiscovery(discovery)
            } catch (e: Exception) {
                // never started
            }
        }
    }

    /**
     * The port of the open pairing dialog. Going by the address and not by a try: every failed
     * connection counts against the dialog, which ends after a few.
     */
    @Suppress("DEPRECATION") // host: hostAddresses only came with Android 14.
    fun pairingPort(context: Context): Int? = mdns(context, MDNS_PAIRING, PAIRING_WAIT_MS) { isThisPhone(it.host) }

    private fun isThisPhone(address: InetAddress?): Boolean = try {
        address != null && NetworkInterface.getByInetAddress(address) != null
    } catch (e: Exception) {
        false
    }

    private fun scan(wirelessOn: () -> Boolean, takeFixed: Boolean = true): Int? {
        val started = System.currentTimeMillis()
        val found = AtomicInteger(NONE)
        val givenUp = AtomicBoolean(false)
        val unsure = ConcurrentLinkedQueue<Int>()
        val next = AtomicInteger(EPHEMERAL.first)
        val pool = Executors.newFixedThreadPool(SCAN_THREADS)
        // The scan takes minutes on a phone that leaves a third of the connects unanswered. TCP
        // mode switched on meanwhile (the server's re-arm, a USB cable) must not wait for it: on a
        // Galaxy S10+ 5555 came up during a six-minute scan and the tunnel stayed down to its end.
        val fixedWatch = Thread {
            try {
                while (found.get() == NONE && !givenUp.get()) {
                    Thread.sleep(FIXED_RECHECK_MS)
                    if (takeFixed && isAdb(FIXED)) found.compareAndSet(NONE, FIXED)
                    else if (!wirelessOn()) givenUp.set(true)
                }
            } catch (e: InterruptedException) {
                // the scan is over
            }
        }.apply { isDaemon = true; start() }
        val scanMs: Long
        try {
            try {
                (1..SCAN_THREADS).map {
                    pool.submit(Callable {
                        while (found.get() == NONE && !givenUp.get() &&
                            !Thread.currentThread().isInterrupted
                        ) {
                            val port = next.getAndIncrement()
                            if (port > EPHEMERAL.last) break
                            when (probe(port, SCAN_TIMEOUT_MS)) {
                                Probe.OPEN -> if (isAdb(port)) found.compareAndSet(NONE, port)
                                Probe.UNSURE -> unsure.add(port)
                                Probe.CLOSED -> {}
                            }
                        }
                    })
                }.forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            // A port that neither accepted nor refused in time gets a second look, one at a time:
            // when the scan's own load was the reason, it answers at once now. Bounded, in case it
            // was not.
            scanMs = System.currentTimeMillis() - started
            if (found.get() == NONE && !givenUp.get()) {
                val deadline = System.currentTimeMillis() + RETRY_BUDGET_MS
                unsure.asSequence()
                    .takeWhile {
                        found.get() == NONE && !givenUp.get() && System.currentTimeMillis() < deadline &&
                            !Thread.currentThread().isInterrupted
                    }
                    .firstOrNull { probe(it, RETRY_TIMEOUT_MS) == Probe.OPEN && isAdb(it) }
                    ?.let { found.compareAndSet(NONE, it) }
            }
        } finally {
            fixedWatch.interrupt()
        }
        val port = found.get().takeIf { it != NONE }
        Log.i(
            TAG,
            "port scan: ${port ?: if (givenUp.get()) "given up, Wireless debugging went off," else "nothing"} " +
                "after $scanMs ms, ${unsure.size} without an answer" +
                "${unansweredRuns(unsure.sorted())}, " +
                "${System.currentTimeMillis() - started - scanMs} ms on a second look"
        )
        lastFound = port ?: NONE
        return port
    }

    /**
     * Where the unanswered ports lie, for the log: whole blocks point at a firewall dropping
     * them, ports scattered one by one at the scan outrunning the phone.
     */
    internal fun unansweredRuns(sorted: List<Int>): String {
        if (sorted.isEmpty()) return ""
        var runs = 1
        var longestStart = sorted.first()
        var longestLength = 1
        var runStart = sorted.first()
        for (i in 1 until sorted.size) {
            if (sorted[i] != sorted[i - 1] + 1) {
                runs++
                runStart = sorted[i]
            }
            val length = sorted[i] - runStart + 1
            if (length > longestLength) {
                longestLength = length
                longestStart = runStart
            }
        }
        return " (${sorted.first()}–${sorted.last()} in $runs runs, longest " +
            "$longestStart–${longestStart + longestLength - 1})"
    }

    private enum class Probe { OPEN, CLOSED, UNSURE }

    private fun probe(port: Int, timeoutMs: Int): Probe = try {
        Socket().use { it.connect(InetSocketAddress(LOOPBACK, port), timeoutMs) }
        Probe.OPEN
    } catch (e: ConnectException) {
        Probe.CLOSED
    } catch (e: Exception) {
        Probe.UNSURE
    }

    /** Sends an adb CNXN and reads the first reply. adbd answers CNXN or AUTH (legacy tcpip mode)
     * or STLS (Wireless debugging). Nothing past that is sent, so no authorization prompt appears. */
    fun isAdb(port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(LOOPBACK, port), 1_000)
            socket.soTimeout = 3_000
            val payload = "host::\u0000".toByteArray(Charsets.US_ASCII)
            val checksum = payload.fold(0) { sum, b -> sum + (b.toInt() and 0xff) }
            val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(A_CNXN).putInt(A_VERSION).putInt(MAX_PAYLOAD)
                .putInt(payload.size).putInt(checksum).putInt(A_CNXN xor -1)
            socket.getOutputStream().apply { write(header.array()); write(payload); flush() }
            val reply = ByteArray(4)
            DataInputStream(socket.getInputStream()).readFully(reply)
            String(reply, Charsets.US_ASCII) in ADBD_REPLIES
        }
    } catch (e: Exception) {
        false
    }

    const val LOOPBACK = "127.0.0.1"
    private const val A_CNXN = 0x4e584e43
    private const val A_VERSION = 0x01000001
    private const val MAX_PAYLOAD = 1024 * 1024
    private val ADBD_REPLIES = setOf("CNXN", "AUTH", "STLS")
}
