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
import org.json.JSONObject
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
    // WireGuard egress proxy (hc-proxy serve)
    val proxyConn: ConnState = ConnState.STOPPED,
    val proxyDetail: String = "",
    val proxyEndpoint: String = "",
    val proxyServerPublicKey: String = "",
    val proxyPresharedKey: String = "",
    val proxyClientPublicKey: String = "",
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
                    proxyEndpoint = Prefs.proxyEndpoint,
                    proxyServerPublicKey = Prefs.proxyServerPublicKey,
                    proxyPresharedKey = Prefs.proxyPresharedKey,
                    proxyClientPublicKey = Prefs.proxyClientPublicKey,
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
    // WireGuard egress proxy (hc-proxy serve)
    // ---------------------------------------------------------------------

    /** Saves the proxy form fields (keys and endpoint); persisted across restarts. */
    fun saveProxyConfig(endpoint: String, serverPublicKey: String, presharedKey: String) {
        val ep = endpoint.filterNot { it.isWhitespace() }
        val serverKey = serverPublicKey.filterNot { it.isWhitespace() }
        val psk = presharedKey.filterNot { it.isWhitespace() }
        Prefs.proxyEndpoint = ep
        Prefs.proxyServerPublicKey = serverKey
        Prefs.proxyPresharedKey = psk
        _state.update {
            it.copy(
                proxyEndpoint = ep,
                proxyServerPublicKey = serverKey,
                proxyPresharedKey = psk,
            )
        }
    }

    /** Generates and persists a client keypair the first time it is needed. */
    @Synchronized
    private fun ensureProxyKeypair(): Boolean {
        if (Prefs.proxyPrivateKey.isNotBlank() && Prefs.proxyClientPublicKey.isNotBlank()) return true
        return try {
            val json = JSONObject(GoBridge.proxyKeygen())
            val privateKey = json.getString("privateKey")
            val publicKey = json.getString("publicKey")
            Prefs.proxyPrivateKey = privateKey
            Prefs.proxyClientPublicKey = publicKey
            _state.update { it.copy(proxyClientPublicKey = publicKey) }
            log("已生成客户端 WireGuard 密钥")
            true
        } catch (t: Throwable) {
            log("生成 WireGuard 密钥失败：${t.message ?: t.javaClass.simpleName}")
            false
        }
    }

    fun startProxy(context: Context) {
        val app = context.applicationContext
        appContext = app
        Prefs.init(app)

        val cur = _state.value
        if (cur.proxyConn == ConnState.CONNECTING || cur.proxyConn == ConnState.CONNECTED) {
            log("出网代理已在运行")
            return
        }
        if (cur.proxyEndpoint.isBlank() || cur.proxyServerPublicKey.isBlank()) {
            _state.update {
                it.copy(
                    proxyConn = ConnState.ERROR,
                    proxyDetail = "请先填写 Server WireGuard Endpoint 与 Sandbox WireGuard Public Key",
                )
            }
            log("无法启动代理：Endpoint 或 Sandbox Public Key 为空")
            return
        }
        if (!ensureProxyKeypair()) {
            _state.update { it.copy(proxyConn = ConnState.ERROR, proxyDetail = "生成 WireGuard 密钥失败") }
            return
        }

        _state.update {
            it.copy(proxyConn = ConnState.CONNECTING, proxyDetail = "正在启动 WireGuard 出网代理…")
        }
        log("启动出网代理")
        val cfg = _state.value
        scope.launch {
            try {
                val config = GoBridge.proxyConfig(
                    cfg.proxyEndpoint,
                    cfg.proxyServerPublicKey,
                    cfg.proxyPresharedKey,
                    Prefs.proxyPrivateKey,
                )
                GoBridge.startProxy(config)
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                _state.update { it.copy(proxyConn = ConnState.ERROR, proxyDetail = msg) }
                log("启动代理失败：$msg")
            }
        }
    }

    fun stopProxy() {
        log("停止出网代理")
        try {
            GoBridge.stopProxy()
        } catch (t: Throwable) {
            log("停止代理失败：${t.message ?: t.javaClass.simpleName}")
        }
        _state.update { it.copy(proxyConn = ConnState.STOPPED, proxyDetail = "") }
    }

    /** Called from the Go callback thread for the egress proxy. */
    internal fun onProxyStatus(state: String, detail: String) {
        val conn = when (state.lowercase()) {
            "connecting" -> ConnState.CONNECTING
            "connected" -> ConnState.CONNECTED
            "disconnected" -> ConnState.STOPPED
            "error" -> ConnState.ERROR
            else -> _state.value.proxyConn
        }
        log("代理状态：$state${if (detail.isNotBlank()) " — $detail" else ""}")
        _state.update { it.copy(proxyConn = conn, proxyDetail = detail) }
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
