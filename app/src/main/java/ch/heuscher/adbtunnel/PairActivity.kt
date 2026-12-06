package ch.heuscher.adbtunnel

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * Guided setup wizard opened via `adbtunnel://pair?host=...&port=22&user=adbtunnel&remotePort=5558&hostKey=...&callback=https://...&token=...`.
 * Saves server settings, optionally POSTs this phone's ECDSA public key to the onboarding portal,
 * offers a 1-tap shortcut to Android Developer Options, and starts the tunnel.
 *
 * Any web page can open this link, and the server it names gets full control of the phone. So a
 * link may only choose the server of a phone that was never set up ([PairLink.problem]); after that
 * it can change the remote port at most. To move a phone to another server, clear the app's data.
 */
class PairActivity : Activity() {

    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val link = PairSetup.fromUri(intent?.data)
        val (host, port, user, remotePort, hostKey) = link

        // A phone is only configured once server settings or the tunnel have actually been saved;
        // opening PairActivity generates a keypair for display/copying before the user confirms,
        // so Keys.exists() alone must not lock out a retry after a cancelled or failed setup.
        val prefs = Storage.of(this).getSharedPreferences(Config.PREFS, MODE_PRIVATE)
        val configured = prefs.contains(Config.KEY_SERVER_HOST) || prefs.contains(Config.KEY_WANTED)
        val current = PairLink.Server(
            Config.serverHost(this), Config.serverPort(this), Config.serverUser(this), Config.serverHostKey(this)
        )
        val currentAdbFingerprint = ServerAdbKey.expected(this).orEmpty()
        val resolvedHostKey = PairLink.hostKeyFor(host, hostKey, current)
        val problem = PairLink.problem(
            host, user, hostKey, port, configured, current,
            adbFingerprint = link.adbFingerprint,
            currentAdbFingerprint = currentAdbFingerprint,
        )

        val pubkey = try {
            Keys.publicKey(this)
        } catch (e: Exception) {
            Log.w(TAG, "publicKey unavailable", e)
            ""
        }

        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(28), px(20), px(28))
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        val title = TextView(this).apply {
            text = "ADB Tunnel einrichten"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }

        val remotePortText = if (remotePort == Config.DYNAMIC_REMOTE_PORT) "dynamisch" else "$remotePort"
        val fingerprintLine = if (link.adbFingerprint.isNotEmpty()) "\nADB-Schlüssel: ${link.adbFingerprint}" else ""

        val summary = TextView(this).apply {
            text = if (problem == null) {
                "Server: $host:$port\nBenutzer: $user · Remote-Port: $remotePortText$fingerprintLine\n\n" +
                    "Dieser Server erhält volle Kontrolle über das Telefon. Fahre nur fort, wenn du ihn kennst.\n\n" +
                    "Am einfachsten: «Automatisch einrichten». Die App schaltet dann selbst alles Nötige ein.\n\n" +
                    "Von Hand: 1. In den Entwickleroptionen «USB-Debugging» und «Kabelloses Debugging» " +
                    "aktivieren. 2. «Mit Server verbinden» tippen."
            } else {
                problem
            }
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, px(12), 0, px(16))
        }

        val statusView = TextView(this).apply {
            text = ""
            textSize = 14f
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(0, px(8), 0, px(12))
        }

        val devBtn = Button(this).apply {
            text = "1. Entwickleroptionen öffnen"
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
        }

        val connectBtn = Button(this).apply {
            text = "2. Mit Server verbinden"
            isEnabled = problem == null && pubkey.isNotEmpty()
            setOnClickListener {
                isEnabled = false
                statusView.text = "Speichere Konfiguration…"
                PairSetup.save(this@PairActivity, link, resolvedHostKey)

                if (link.callback.startsWith("https://")) {
                    statusView.text = "Registriere Schlüssel beim Portal…"
                    io.execute {
                        val err = PairSetup.register(link, pubkey)
                        runOnUiThread {
                            if (err != null) {
                                statusView.text = "Registrierung fehlgeschlagen: $err"
                                isEnabled = true
                            } else {
                                statusView.text = "Schlüssel registriert – starte Tunnel…"
                                launchTunnel()
                            }
                        }
                    }
                } else {
                    launchTunnel()
                }
            }
        }

        val autoBtn = Button(this).apply {
            text = "Automatisch einrichten"
            isEnabled = problem == null && pubkey.isNotEmpty()
            setOnClickListener {
                PairSetup.savePending(this@PairActivity, link.copy(hostKey = resolvedHostKey))
                if (SetupService.switchOn(this@PairActivity)) {
                    statusView.text = "Einrichtung läuft…"
                    return@setOnClickListener
                }
                statusView.text = autoSetupSteps()
                val dialog = AlertDialog.Builder(this@PairActivity)
                    .setTitle("Automatisch einrichten")
                    .setMessage(autoSetupSteps())
                    .setPositiveButton("Bedienungshilfen öffnen") { _, _ ->
                        try {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        } catch (_: Exception) {
                            startActivity(Intent(Settings.ACTION_SETTINGS))
                        }
                    }
                    .setNegativeButton("Abbrechen", null)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    dialog.setNeutralButton("App-Info öffnen") { _, _ ->
                        startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.parse("package:$packageName"),
                            )
                        )
                    }
                }
                dialog.show()
            }
        }

        // Android 13+ blocks accessibility for apps installed from a file until this is allowed.
        val restrictedBtn = Button(this).apply {
            text = "Gesperrt? App-Info öffnen"
            visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) android.view.View.VISIBLE
            else android.view.View.GONE
            setOnClickListener {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName"))
                )
            }
        }

        val copyBtn = Button(this).apply {
            text = "Public Key kopieren"
            isEnabled = pubkey.isNotEmpty()
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("adb-tunnel-pubkey", pubkey))
                Toast.makeText(this@PairActivity, "Public Key kopiert", Toast.LENGTH_SHORT).show()
            }
        }

        val updateBtn = Button(this).apply {
            text = "Nach Update suchen"
            setOnClickListener {
                isEnabled = false
                statusView.text = "Prüfe auf neue Version…"
                io.execute {
                    val current = SelfUpdater.currentVersionCode(this@PairActivity)
                    val latest = try {
                        SelfUpdater.fetchLatestRelease()
                    } catch (e: Exception) {
                        null
                    }
                    if (latest == null) {
                        runOnUiThread {
                            statusView.text = "Update-Check fehlgeschlagen."
                            isEnabled = true
                        }
                        return@execute
                    }
                    if (!SelfUpdater.isUpdateAvailable(current, latest.versionCode)) {
                        runOnUiThread {
                            statusView.text = "Aktuell (Version 1.0.$current)."
                            isEnabled = true
                        }
                        return@execute
                    }
                    runOnUiThread { statusView.text = "Lade Version ${latest.versionName}…" }
                    val err = SelfUpdater.downloadAndInstall(this@PairActivity, latest)
                    runOnUiThread {
                        statusView.text = if (err == null) "Update bereit – bitte bestätigen." else "Update-Fehler: $err"
                        isEnabled = true
                    }
                }
            }
        }

        root.addView(title)
        root.addView(summary)
        root.addView(autoBtn)
        root.addView(restrictedBtn)
        root.addView(devBtn)
        root.addView(connectBtn)
        root.addView(copyBtn)
        root.addView(updateBtn)
        root.addView(statusView)

        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
    }

    private fun autoSetupSteps(): String = buildString {
        append("So geht's weiter:\n\n")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            append("Falls Android meldet «Aus Sicherheitsgründen ist diese Einstellung derzeit nicht verfügbar»:\n")
            append("• Tippe unten auf «App-Info öffnen».\n")
            append("• Oben rechts auf ⋮ (oder ganz unten in der App-Info) → «Eingeschränkte Einstellungen zulassen».\n")
            append("• Danach zurück und nochmals «Automatisch einrichten».\n\n")
        }
        append("In den Bedienungshilfen:\n")
        append("1. «ADB Tunnel Einrichtung» antippen (oft unter «Installierte Apps» oder «Heruntergeladene Apps»).\n")
        append("2. Einschalten und «Zulassen» tippen.\n\n")
        append("Danach tippt die App selbst. Fragt das Telefon nach deiner PIN, gib sie ein.")
    }

    private fun launchTunnel() {
        // Temporary setup tunnel only: keeps privacy-by-default after initial onboarding.
        TunnelService.startTimed(this, TunnelService.SETUP_AUTO_STOP_MS)
        Toast.makeText(this, "ADB Tunnel gestartet", Toast.LENGTH_SHORT).show()
        // Asked here, not when the link opens: "Automatisch einrichten" grants it over adb, and its
        // person would otherwise meet Android's question first (Boox, 2026-12-05).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            // Without it the tunnel's Stop button and status line are invisible.
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATIONS_REQUEST)
            return
        }
        finish()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFICATIONS_REQUEST) finish()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private companion object {
        const val NOTIFICATIONS_REQUEST = 1
    }
}

/** The checks on a pairing link, apart from Android so they can be unit tested. */
internal object PairLink {
    data class Server(val host: String, val port: Int, val user: String, val hostKey: String)

    private val HOST = Regex("^[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?$")
    private val USER = Regex("^[a-z_][a-z0-9_.-]{0,31}$")
    /** The only host key algorithm TunnelService.connect accepts. */
    private val HOST_KEY = Regex("^ecdsa-sha2-nistp256 [A-Za-z0-9+/]+={0,2}$")

    /** The link's host key, or for the server already in use its pinned one; empty when unknown. */
    fun hostKeyFor(host: String, hostKey: String, current: Server): String =
        hostKey.ifEmpty { if (host == current.host) current.hostKey else "" }

    /** Why the link may not be applied, or null when it may. */
    fun problem(
        host: String,
        user: String,
        hostKey: String,
        port: Int,
        configured: Boolean,
        current: Server,
        adbFingerprint: String = "",
        currentAdbFingerprint: String = "",
    ): String? {
        if (host.isEmpty()) return "Kein Server im Link angegeben. Scanne den QR-Code im Onboarding-Portal."
        if (!HOST.matches(host)) return "Ungültiger Server im Link."
        if (!USER.matches(user)) return "Ungültiger Benutzer im Link."
        if (hostKey.isNotEmpty() && !HOST_KEY.matches(hostKey)) {
            return "Ungültiger Host-Key im Link (erwartet: ecdsa-sha2-nistp256)."
        }
        val key = hostKeyFor(host, hostKey, current)
        if (key.isEmpty()) return "Der Link enthält keinen Host-Key für $host."
        if (configured && Server(host, port, user, key) != current) {
            return "Dieses Telefon ist bereits mit ${current.host} eingerichtet. Ein Link darf den Server " +
                "nicht ändern. Zum Wechseln die App-Daten von ADB Tunnel löschen."
        }
        if (configured && currentAdbFingerprint.isNotEmpty() &&
            adbFingerprint.isNotEmpty() && adbFingerprint != currentAdbFingerprint
        ) {
            return "Dieses Telefon hat bereits einen anderen Server-ADB-Schlüssel. Ein Link darf ihn " +
                "nicht ändern. Zum Wechseln die App-Daten von ADB Tunnel löschen."
        }
        return null
    }
}
