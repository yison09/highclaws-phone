package com.highclaws.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Re-starts the tunnel after a reboot when the user left it connected
 * (Prefs.autoConnect is set by NodeController.connect and cleared by disconnect).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            val app = context.applicationContext
            Prefs.init(app)
            if (!Prefs.autoConnect) return
            if (Prefs.endpoint.isBlank()) return
            val serviceIntent = Intent(app, HcNodeService::class.java)
                .setAction(HcNodeService.ACTION_CONNECT)
            ContextCompat.startForegroundService(app, serviceIntent)
        } catch (t: Throwable) {
            try {
                NodeController.log("Auto-connect after boot failed: ${t.message ?: t.javaClass.simpleName}")
            } catch (_: Throwable) {
            }
        }
    }
}
