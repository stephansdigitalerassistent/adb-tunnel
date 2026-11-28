package ch.heuscher.adbtunnel

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Guided setup wizard opened via `adbtunnel://pair?host=...&port=22&user=adbtunnel&remotePort=5558&hostKey=...&callback=https://...&token=...`.
 * Saves server settings, optionally POSTs this phone's ECDSA public key to the onboarding portal,
 * offers a 1-tap shortcut to Android Developer Options, and starts the tunnel.
 */
class PairActivity : Activity() {

    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uri = intent?.data
        val host = uri?.getQueryParameter("host")?.trim().orEmpty()
        val port = uri?.getQueryParameter("port")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: Config.SERVER_PORT
        val user = uri?.getQueryParameter("user")?.trim().takeUnless { it.isNullOrEmpty() } ?: Config.SERVER_USER
        val remotePort = uri?.getQueryParameter("remotePort")?.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: Config.DEFAULT_REMOTE_PORT
        val hostKey = uri?.getQueryParameter("hostKey")?.trim().orEmpty()
        val callback = uri?.getQueryParameter("callback")?.trim().orEmpty()
        val token = uri?.getQueryParameter("token")?.trim().orEmpty()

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

        val summary = TextView(this).apply {
            text = if (host.isNotEmpty()) {
                "Server: $host:$port\nBenutzer: $user · Remote-Port: $remotePort\n\n" +
                    "1. Aktiviere in den Entwickleroptionen «USB-Debugging» und «Kabelloses Debugging».\n" +
                    "2. Tippe auf «Mit Server verbinden»."
            } else {
                "Kein Server im Link angegeben. Scanne den QR-Code im Onboarding-Portal."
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
            isEnabled = host.isNotEmpty() && !host.any { it.isWhitespace() } && pubkey.isNotEmpty()
            setOnClickListener {
                isEnabled = false
                statusView.text = "Speichere Konfiguration…"
                val prefs = Storage.of(this@PairActivity).getSharedPreferences(Config.PREFS, MODE_PRIVATE).edit()
                prefs.putString(Config.KEY_SERVER_HOST, host)
                prefs.putInt(Config.KEY_SERVER_PORT, port)
                prefs.putString(Config.KEY_SERVER_USER, user)
                prefs.putInt(Config.KEY_REMOTE_PORT, remotePort)
                if (hostKey.isNotEmpty() && !hostKey.contains('\n') && !hostKey.contains('\r')) {
                    prefs.putString(Config.KEY_SERVER_HOST_KEY, hostKey)
                }
                prefs.apply()

                if (callback.startsWith("https://")) {
                    statusView.text = "Registriere Schlüssel beim Portal…"
                    io.execute {
                        val err = postPublicKey(callback, token, pubkey)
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

        val copyBtn = Button(this).apply {
            text = "Public Key kopieren"
            isEnabled = pubkey.isNotEmpty()
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("adb-tunnel-pubkey", pubkey))
                Toast.makeText(this@PairActivity, "Public Key kopiert", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(title)
        root.addView(summary)
        root.addView(devBtn)
        root.addView(connectBtn)
        root.addView(copyBtn)
        root.addView(statusView)

        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
    }

    private fun postPublicKey(callbackUrl: String, token: String, pubkey: String): String? {
        return try {
            val conn = (URL(callbackUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 10_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (token.isNotEmpty()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            val body = JSONObject().put("pubkey", pubkey).toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) null else "HTTP $code"
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }

    private fun launchTunnel() {
        TunnelService.setWanted(this, true)
        startForegroundService(Intent(this, TunnelService::class.java))
        Toast.makeText(this, "ADB Tunnel gestartet", Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }
}
