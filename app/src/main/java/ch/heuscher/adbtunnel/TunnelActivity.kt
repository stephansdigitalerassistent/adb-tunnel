package ch.heuscher.adbtunnel

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast

/**
 * The icon. Starts the tunnel, or — when it is already running — only says how it is doing.
 * Pressing it any number of times gives one tunnel. It shows no screen of its own.
 * Also handles USB device attachment to automatically rescue connected ADB devices.
 *
 * To give a phone a different server port (the Fold uses 5556):
 * `adb shell am start -n ch.heuscher.adbtunnel/.TunnelActivity --ei remotePort 5556`
 * (`--ei remotePort 0` lets the server pick a free port, see server/adbtunnel-session.sh)
 *
 * Likewise to pair by hand, with the dialog open (pairPort is optional):
 * `am start -n ch.heuscher.adbtunnel/.TunnelActivity --es pairCode 123456 --ei pairPort 37123`
 */
class TunnelActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 0 asks the server for a dynamic port, so a missing extra must not read as 0.
        val requestedPort = if (intent.hasExtra(Config.EXTRA_REMOTE_PORT)) {
            intent.getIntExtra(Config.EXTRA_REMOTE_PORT, -1)
        } else {
            -1
        }
        if (Config.isValidRemotePort(requestedPort)) {
            Storage.of(this).getSharedPreferences(Config.PREFS, MODE_PRIVATE).edit()
                .putInt(Config.KEY_REMOTE_PORT, requestedPort).apply()
        }
        // Public, so logging it is harmless — and it is how the key reaches the server's list.
        Log.i(TAG, "public key: " + Keys.publicKey(this))

        checkUsbRescue()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            // Without it the Stop button and the status line are invisible. Start either way.
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            return
        }
        startTunnel()
    }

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

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        startTunnel()
    }

    private fun startTunnel() {
        val message = if (TunnelService.running) "adb tunnel: ${TunnelService.status}" else "adb tunnel starting"
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        // From now on it comes back after restarts and updates, until Stop.
        TunnelService.setWanted(this, true)
        startForegroundService(Intent(this, TunnelService::class.java).putExtras(intent))
        finish()
    }
}
