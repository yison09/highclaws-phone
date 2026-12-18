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
 * Foreground service that owns the Go tunnel (hcnode.Hcnode.start/stop).
 * - specialUse foreground service + persistent notification
 * - holds a PARTIAL_WAKE_LOCK while the tunnel is up
 * - Go callbacks update NodeController.state
 */
class HcNodeService : Service() {

    companion object {
        const val ACTION_CONNECT = "com.highclaws.phone.action.CONNECT"
        const val ACTION_DISCONNECT = "com.highclaws.phone.action.DISCONNECT"
        private const val CHANNEL_ID = "hcnode"
        private const val NOTIFICATION_ID = 0x4843
        private const val WAKE_LOCK_TAG = "HighClawsPhone:node"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var started = false

    @Volatile
    private var destroyed = false

    override fun onCreate() {
        super.onCreate()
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
            NodeController.log("启动前台通知失败：${t.message ?: t.javaClass.simpleName}")
            stopSelf()
            return
        }
        acquireWakeLock()
        observeState()
        startNode()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                NodeController.disconnect(this)
                return START_NOT_STICKY
            }

            else -> {
                // onCreate already started the tunnel; duplicate starts are a no-op.
                updateNotification()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        try {
            GoBridge.stop()
        } catch (t: Throwable) {
            NodeController.log("停止隧道失败：${t.message ?: t.javaClass.simpleName}")
        }
        scope.cancel()
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) wl.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        NodeController.onServiceDestroyed()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------

    private fun startNode() {
        if (started) return
        started = true
        val config = GoBridge.config(Prefs.endpoint, Prefs.password, Prefs.publicKey)
        NodeController.log("节点服务启动")
        scope.launch {
            try {
                GoBridge.start(config, ExecutorBridge, StatusCallback)
                if (destroyed) {
                    try {
                        GoBridge.stop()
                    } catch (_: Throwable) {
                    }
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

    private fun createChannel() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(CHANNEL_ID, "HighClaws Phone", NotificationManager.IMPORTANCE_LOW)
            channel.description = "HighClaws Phone 隧道服务状态"
            channel.setShowBadge(false)
            nm.createNotificationChannel(channel)
        } catch (t: Throwable) {
            NodeController.log("创建通知渠道失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun buildNotification(state: UiState): Notification {
        val statusText = when (state.conn) {
            ConnState.STOPPED -> "已停止"
            ConnState.CONNECTING -> "连接中…"
            ConnState.CONNECTED -> if (state.detail.isNotBlank()) "已连接 · ${state.detail}" else "已连接"
            ConnState.ERROR -> if (state.detail.isNotBlank()) "错误：${state.detail}" else "连接错误"
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_logo)
            .setContentTitle("HighClaws Phone")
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
        builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "断开", disconnectPi)
        return builder.build()
    }

    private fun observeState() {
        scope.launch(Dispatchers.Default) {
            NodeController.state
                .map { Triple(it.conn, it.detail, it.activeBackend) }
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
            NodeController.log("获取 WakeLock 失败：${t.message ?: t.javaClass.simpleName}")
        }
    }
}
