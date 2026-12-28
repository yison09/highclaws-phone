package com.highclaws.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service that owns both Go engines:
 * - the tunnel (hcnode.Hcnode.start/stop) started by ACTION_CONNECT;
 * - the WireGuard egress proxy started by ACTION_START_PROXY.
 *
 * It runs as a specialUse foreground service with a persistent notification
 * and holds a PARTIAL_WAKE_LOCK while either engine is active. The egress
 * proxy never outlives the service: disconnect, tunnel failure, onDestroy and
 * onTaskRemoved all stop it as well.
 */
class HcNodeService : Service() {

    companion object {
        const val ACTION_CONNECT = "com.highclaws.phone.action.CONNECT"
        const val ACTION_DISCONNECT = "com.highclaws.phone.action.DISCONNECT"
        const val ACTION_START_PROXY = "com.highclaws.phone.action.START_PROXY"
        const val ACTION_STOP_PROXY = "com.highclaws.phone.action.STOP_PROXY"
        private const val CHANNEL_ID = "hcnode"
        private const val NOTIFICATION_ID = 0x4843
        private const val WAKE_LOCK_TAG = "HighClawsPhone:node"

        @Volatile
        var isRunning = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var tunnelStarted = false

    @Volatile
    private var wantTunnel = false

    @Volatile
    private var wantProxy = false

    @Volatile
    private var destroyed = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        val app = applicationContext
        Prefs.init(app)
        ShizukuExecutor.init(app)
        NodeController.init(app)

        createChannel()
        val type = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(NodeController.state.value), type)
        } catch (t: Throwable) {
            NodeController.log("Failed to start foreground notification: ${t.message ?: t.javaClass.simpleName}")
            stopSelf()
            return
        }
        acquireWakeLock()
        observeState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                wantTunnel = false
                wantProxy = false
                NodeController.disconnect(this)
                return START_NOT_STICKY
            }

            ACTION_CONNECT -> {
                wantTunnel = true
                startTunnel()
                updateNotification()
            }

            ACTION_START_PROXY -> {
                wantProxy = true
                NodeController.launchProxyStart()
                updateNotification()
            }

            ACTION_STOP_PROXY -> {
                wantProxy = false
                NodeController.beginProxyStop()
                updateNotification()
                stopIfIdle()
            }

            else -> {
                // No action: only keep running if something is still wanted.
                if (!wantTunnel && !wantProxy) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away must never leave the egress proxy running.
        if (wantProxy) {
            wantProxy = false
            NodeController.beginProxyStop()
            updateNotification()
        }
        if (!wantTunnel) stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroyed = true
        isRunning = false
        wantTunnel = false
        wantProxy = false
        // Go Stop can block for up to 20s; never run it on the main thread.
        NodeController.stopTunnelAsync()
        NodeController.beginProxyStop()
        scope.cancel()
        releaseWakeLock()
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        NodeController.onServiceDestroyed()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------

    private fun startTunnel() {
        if (tunnelStarted || destroyed) return
        tunnelStarted = true
        NodeController.log("Node service starting")
        scope.launch {
            try {
                val config = GoBridge.config(Prefs.endpoint, Prefs.password, Prefs.publicKey)
                GoBridge.start(config, ExecutorBridge, StatusCallback)
                if (destroyed) {
                    NodeController.stopTunnelAsync()
                }
            } catch (t: Throwable) {
                if (!destroyed) {
                    val msg = t.message ?: t.javaClass.simpleName
                    NodeController.onGoStatus("error", msg)
                    withContext(Dispatchers.Main) { stopSelf() }
                }
            }
        }
    }

    private fun stopIfIdle() {
        if (!wantTunnel && !wantProxy) stopSelf()
    }

    private fun createChannel() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                AppLocale.str(this, R.string.app_name),
                NotificationManager.IMPORTANCE_LOW,
            )
            channel.description = AppLocale.str(this, R.string.notif_channel_desc)
            channel.setShowBadge(false)
            nm.createNotificationChannel(channel)
        } catch (t: Throwable) {
            NodeController.log("Failed to create notification channel: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun tunnelStatusText(state: UiState): String = when (state.conn) {
        ConnState.STOPPED -> AppLocale.str(this, R.string.notif_status_stopped)
        ConnState.CONNECTING -> AppLocale.str(this, R.string.notif_status_connecting)
        ConnState.CONNECTED -> if (state.detail.isNotBlank()) {
            AppLocale.str(this, R.string.notif_status_connected_detail, state.detail)
        } else {
            AppLocale.str(this, R.string.notif_status_connected)
        }
        ConnState.ERROR -> if (state.detail.isNotBlank()) {
            AppLocale.str(this, R.string.notif_status_error_detail, state.detail)
        } else {
            AppLocale.str(this, R.string.notif_status_error)
        }
    }

    private fun buildNotification(state: UiState): Notification {
        var statusText = tunnelStatusText(state)
        val proxyActive = state.proxyConn == ConnState.CONNECTED || state.proxyConn == ConnState.CONNECTING
        if (proxyActive) {
            val proxyText = if (state.proxyConn == ConnState.CONNECTED) {
                AppLocale.str(this, R.string.notif_proxy_running)
            } else {
                AppLocale.str(this, R.string.notif_proxy_starting)
            }
            statusText = AppLocale.str(this, R.string.notif_status_with_proxy, statusText, proxyText)
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_logo)
            .setContentTitle(AppLocale.str(this, R.string.app_name))
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)

        val launch = packageManager.getLaunchIntentForPackage(packageName)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val pi = PendingIntent.getActivity(
                this,
                0,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setContentIntent(pi)
        }
        val disconnectIntent = Intent(this, HcNodeService::class.java).setAction(ACTION_DISCONNECT)
        val disconnectPi = PendingIntent.getService(
            this,
            1,
            disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            AppLocale.str(this, R.string.notif_action_disconnect),
            disconnectPi,
        )
        if (proxyActive) {
            val stopProxyIntent = Intent(this, HcNodeService::class.java).setAction(ACTION_STOP_PROXY)
            val stopProxyPi = PendingIntent.getService(
                this,
                2,
                stopProxyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                AppLocale.str(this, R.string.notif_action_stop_proxy),
                stopProxyPi,
            )
        }
        return builder.build()
    }

    private fun observeState() {
        scope.launch(Dispatchers.Default) {
            NodeController.state
                .map {
                    listOf(
                        it.conn, it.detail, it.activeBackend,
                        it.proxyConn, it.proxyDetail,
                    )
                }
                .distinctUntilChanged()
                .collect {
                    updateNotification()
                }
        }
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(NodeController.state.value))
        } catch (_: Throwable) {
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            wl.setReferenceCounted(false)
            wl.acquire()
            wakeLock = wl
        } catch (t: Throwable) {
            NodeController.log("Failed to acquire wake lock: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun releaseWakeLock() {
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) wl.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }
}
