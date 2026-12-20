package com.highclaws.phone

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

enum class ControlBackend { AUTO, ROOT, SHIZUKU, ACCESSIBILITY }

enum class ConnState { STOPPED, CONNECTING, CONNECTED, ERROR }

data class UiState(
    val conn: ConnState = ConnState.STOPPED,
    val detail: String = "",
    val backend: ControlBackend = ControlBackend.AUTO,
    val activeBackend: String = "",
    val logs: List<String> = emptyList(),
    val rootAvailable: Boolean = false,
    val shizukuReady: Boolean = false,
    val accessibilityReady: Boolean = false,
    val endpoint: String = "",
    val password: String = "",
    val keepScreenOn: Boolean = true,
)

/**
 * Single source of truth for the UI and the node service.
 * All public methods are safe to call from any thread.
 */
object NodeController {
    const val MAX_LOGS = 200
    private const val SHIZUKU_REQUEST_CODE = 0x4843

    private val timeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var appContext: Context? = null
    private val initialized = AtomicBoolean(false)

    /** Called from MainActivity.onCreate (and idempotently from the service). */
    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        Prefs.init(app)
        ShizukuExecutor.init(app)
        if (initialized.compareAndSet(false, true)) {
            val backend = Prefs.backend
            _state.update {
                it.copy(
                    endpoint = Prefs.endpoint,
                    password = Prefs.password,
                    backend = backend,
                    keepScreenOn = Prefs.keepScreenOn,
                )
            }
            registerShizukuListeners()
        }
        refreshCapabilities()
    }

    private fun registerShizukuListeners() {
        try {
            Shizuku.addBinderReceivedListener {
                refreshCapabilities()
            }
            Shizuku.addBinderDeadListener {
                _state.update { it.copy(shizukuReady = false) }
                log("Shizuku 服务已断开")
            }
            Shizuku.addRequestPermissionResultListener { requestCode, grantResult ->
                if (requestCode == SHIZUKU_REQUEST_CODE) {
                    val granted = grantResult == PackageManager.PERMISSION_GRANTED
                    log(if (granted) "Shizuku 权限已授予" else "Shizuku 权限被拒绝")
                    if (granted) {
                        refreshCapabilities()
                    } else {
                        _state.update { it.copy(shizukuReady = false) }
                    }
                }
            }
        } catch (t: Throwable) {
            log("注册 Shizuku 监听失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** Re-detect Root / Shizuku / Accessibility availability off the main thread. */
    fun refreshCapabilities() {
        if (appContext == null) return
        scope.launch {
            val root = RootExecutor.isAvailable()
            val shizuku = ShizukuExecutor.isAvailable()
            val acc = AccessibilityExecutor.isAvailable()
            _state.update {
                it.copy(
                    rootAvailable = root,
                    shizukuReady = shizuku,
                    accessibilityReady = acc,
                )
            }
        }
    }

    /** Called by [PhoneAccessibilityService] when it connects / unbinds. */
    internal fun updateAccessibilityReady(ready: Boolean) {
        _state.update { it.copy(accessibilityReady = ready) }
    }

    fun saveConfig(endpoint: String, password: String, backend: ControlBackend) {
        val ep = endpoint.filterNot { it.isWhitespace() }
        Prefs.endpoint = ep
        Prefs.password = password
        Prefs.backend = backend
        _state.update {
            it.copy(
                endpoint = ep,
                password = password,
                backend = backend,
                activeBackend = "",
            )
        }
    }

    /** Toggle "keep screen on while connected" (persisted; applied by MainActivity). */
    fun setKeepScreenOn(enabled: Boolean) {
        Prefs.keepScreenOn = enabled
        _state.update { it.copy(keepScreenOn = enabled) }
    }

    fun connect(context: Context) {
        val app = context.applicationContext
        appContext = app
        Prefs.init(app)
        ShizukuExecutor.init(app)

        val cur = _state.value
        if (cur.conn == ConnState.CONNECTING || cur.conn == ConnState.CONNECTED) {
            log("已在连接中或已连接")
            return
        }
        if (cur.endpoint.isBlank()) {
            _state.update { it.copy(conn = ConnState.ERROR, detail = "请先填写 Endpoint") }
            log("无法连接：Endpoint 为空")
            return
        }

        Prefs.autoConnect = true
        _state.update { it.copy(conn = ConnState.CONNECTING, detail = "正在启动隧道…", activeBackend = "") }
        log("请求连接")
        try {
            ContextCompat.startForegroundService(app, Intent(app, HcNodeService::class.java))
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            _state.update { it.copy(conn = ConnState.ERROR, detail = "启动服务失败：$msg") }
            log("启动服务失败：$msg")
        }
    }

    fun disconnect(context: Context) {
        val app = context.applicationContext
        Prefs.init(app)
        Prefs.autoConnect = false
        log("断开连接")
        _state.update { it.copy(conn = ConnState.STOPPED, detail = "", activeBackend = "") }
        try {
            app.stopService(Intent(app, HcNodeService::class.java))
        } catch (t: Throwable) {
            log("停止服务失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun requestShizukuPermission(activity: Activity) {
        try {
            if (!Shizuku.pingBinder()) {
                log("Shizuku 服务未运行，请先启动 Shizuku")
                _state.update { it.copy(shizukuReady = false) }
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                log("Shizuku 权限已授予")
                _state.update { it.copy(shizukuReady = true) }
                refreshCapabilities()
                return
            }
            activity.runOnUiThread {
                try {
                    Shizuku.requestPermission(SHIZUKU_REQUEST_CODE)
                } catch (t: Throwable) {
                    log("请求 Shizuku 权限失败：${t.message ?: t.javaClass.simpleName}")
                }
            }
        } catch (t: Throwable) {
            log("请求 Shizuku 权限失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun openAccessibilitySettings(context: Context) {
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (t: Throwable) {
            log("打开无障碍设置失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    // ---------------------------------------------------------------------
    // Internal API used by the service / executors
    // ---------------------------------------------------------------------

    internal fun log(msg: String) {
        val line = "${LocalTime.now().format(timeFmt)} $msg"
        _state.update { s ->
            val next = s.logs + line
            s.copy(logs = if (next.size > MAX_LOGS) next.takeLast(MAX_LOGS) else next)
        }
    }

    internal fun setActiveBackend(name: String) {
        if (_state.value.activeBackend == name) return
        _state.update { it.copy(activeBackend = name) }
    }

    /** Called from the Go callback thread. */
    internal fun onGoStatus(state: String, detail: String) {
        val conn = when (state.lowercase()) {
            "connecting" -> ConnState.CONNECTING
            "connected" -> ConnState.CONNECTED
            "disconnected" -> ConnState.STOPPED
            "error" -> ConnState.ERROR
            else -> _state.value.conn
        }
        log("状态：$state${if (detail.isNotBlank()) " — $detail" else ""}")
        _state.update {
            it.copy(
                conn = conn,
                detail = detail,
                activeBackend = if (conn == ConnState.STOPPED) "" else it.activeBackend,
            )
        }
    }

    /** Called from HcNodeService.onDestroy. Keeps an ERROR state visible. */
    internal fun onServiceDestroyed() {
        _state.update {
            val conn = if (it.conn == ConnState.CONNECTING || it.conn == ConnState.CONNECTED) {
                ConnState.STOPPED
            } else {
                it.conn
            }
            it.copy(conn = conn, activeBackend = "")
        }
    }
}
