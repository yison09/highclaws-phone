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
    // Command policy / accessibility consent (both off by default)
    val allowArbitraryShell: Boolean = false,
    val accessibilityConsent: Boolean = false,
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
                    allowArbitraryShell = Prefs.allowArbitraryShell,
                    accessibilityConsent = Prefs.accessibilityConsent,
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

    /** Resolves a string resource in the selected UI language. */
    internal fun str(resId: Int, vararg args: Any): String {
        val ctx = appContext ?: return ""
        return AppLocale.str(ctx, resId, *args)
    }

    private fun registerShizukuListeners() {
        try {
            Shizuku.addBinderReceivedListener {
                refreshCapabilities()
            }
            Shizuku.addBinderDeadListener {
                _state.update { it.copy(shizukuReady = false) }
                log("Shizuku service disconnected")
            }
            Shizuku.addRequestPermissionResultListener { requestCode, grantResult ->
                if (requestCode == SHIZUKU_REQUEST_CODE) {
                    val granted = grantResult == PackageManager.PERMISSION_GRANTED
                    log(if (granted) "Shizuku permission granted" else "Shizuku permission denied")
                    if (granted) {
                        refreshCapabilities()
                    } else {
                        _state.update { it.copy(shizukuReady = false) }
                    }
                }
            }
        } catch (t: Throwable) {
            log("Failed to register Shizuku listeners: ${t.message ?: t.javaClass.simpleName}")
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

    fun isTunnelConnected(): Boolean = _state.value.conn == ConnState.CONNECTED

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

    /** Toggle the "Allow arbitrary shell" override of the command policy. */
    fun setAllowArbitraryShell(enabled: Boolean) {
        Prefs.allowArbitraryShell = enabled
        _state.update { it.copy(allowArbitraryShell = enabled) }
        log(if (enabled) "Arbitrary shell enabled (command policy bypassed)" else "Arbitrary shell disabled (command policy enforced)")
    }

    /** Toggle user consent for the accessibility backend (screen access). */
    fun setAccessibilityConsent(enabled: Boolean) {
        Prefs.accessibilityConsent = enabled
        _state.update { it.copy(accessibilityConsent = enabled) }
        log(if (enabled) "Accessibility backend enabled by user" else "Accessibility backend disabled by user")
    }

    fun connect(context: Context) {
        val app = context.applicationContext
        appContext = app
        Prefs.init(app)
        ShizukuExecutor.init(app)

        val cur = _state.value
        if (cur.conn == ConnState.CONNECTING || cur.conn == ConnState.CONNECTED) {
            log("Already connecting or connected")
            return
        }
        if (cur.endpoint.isBlank()) {
            _state.update { it.copy(conn = ConnState.ERROR, detail = str(R.string.endpoint_missing)) }
            log("Cannot connect: endpoint is empty")
            return
        }

        Prefs.autoConnect = true
        _state.update {
            it.copy(
                conn = ConnState.CONNECTING,
                detail = str(R.string.detail_starting_tunnel),
                activeBackend = "",
            )
        }
        log("Connect requested")
        try {
            ContextCompat.startForegroundService(
                app,
                Intent(app, HcNodeService::class.java).setAction(HcNodeService.ACTION_CONNECT),
            )
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            _state.update {
                it.copy(conn = ConnState.ERROR, detail = str(R.string.detail_start_service_failed, msg))
            }
            log("Failed to start service: $msg")
        }
    }

    fun disconnect(context: Context) {
        val app = context.applicationContext
        Prefs.init(app)
        Prefs.autoConnect = false
        log("Disconnecting")
        _state.update { it.copy(conn = ConnState.STOPPED, detail = "", activeBackend = "") }
        // The egress proxy never outlives the tunnel.
        beginProxyStop()
        try {
            app.stopService(Intent(app, HcNodeService::class.java))
        } catch (t: Throwable) {
            log("Failed to stop service: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun requestShizukuPermission(activity: Activity) {
        try {
            if (!Shizuku.pingBinder()) {
                log("Shizuku service is not running")
                _state.update { it.copy(shizukuReady = false) }
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                log("Shizuku permission granted")
                _state.update { it.copy(shizukuReady = true) }
                refreshCapabilities()
                return
            }
            activity.runOnUiThread {
                try {
                    Shizuku.requestPermission(SHIZUKU_REQUEST_CODE)
                } catch (t: Throwable) {
                    log("Failed to request Shizuku permission: ${t.message ?: t.javaClass.simpleName}")
                }
            }
        } catch (t: Throwable) {
            log("Failed to request Shizuku permission: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun openAccessibilitySettings(context: Context) {
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (t: Throwable) {
            log("Failed to open accessibility settings: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    // ---------------------------------------------------------------------
    // WireGuard egress proxy (hc-proxy serve)
    // ---------------------------------------------------------------------

    private val proxyLock = Any()

    /** Incremented on every start/stop request; stale completions are dropped. */
    @Volatile
    private var proxyGen = 0L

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
            log("Generated client WireGuard key pair")
            true
        } catch (t: Throwable) {
            log("Failed to generate WireGuard key: ${t.message ?: t.javaClass.simpleName}")
            false
        }
    }

    /**
     * Validates the proxy form, marks the state as starting and asks
     * [HcNodeService] to run the proxy in the foreground service (so it gets a
     * persistent notification and the PARTIAL_WAKE_LOCK).
     */
    fun startProxy(context: Context) {
        val app = context.applicationContext
        appContext = app
        Prefs.init(app)

        val cur = _state.value
        if (cur.proxyConn == ConnState.CONNECTING || cur.proxyConn == ConnState.CONNECTED) {
            log("Egress proxy already running")
            return
        }
        if (cur.proxyEndpoint.isBlank() || cur.proxyServerPublicKey.isBlank()) {
            _state.update {
                it.copy(
                    proxyConn = ConnState.ERROR,
                    proxyDetail = str(R.string.proxy_error_missing_fields),
                )
            }
            log("Cannot start proxy: endpoint or sandbox public key is empty")
            return
        }
        if (!ensureProxyKeypair()) {
            _state.update {
                it.copy(proxyConn = ConnState.ERROR, proxyDetail = str(R.string.proxy_error_keygen_failed))
            }
            return
        }

        _state.update {
            it.copy(proxyConn = ConnState.CONNECTING, proxyDetail = str(R.string.proxy_detail_starting))
        }
        log("Starting egress proxy")
        try {
            ContextCompat.startForegroundService(
                app,
                Intent(app, HcNodeService::class.java).setAction(HcNodeService.ACTION_START_PROXY),
            )
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            _state.update { it.copy(proxyConn = ConnState.ERROR, proxyDetail = msg) }
            log("Failed to start proxy service: $msg")
        }
    }

    /** Called by [HcNodeService] when ACTION_START_PROXY arrives. */
    internal fun launchProxyStart() {
        val gen = synchronized(proxyLock) { ++proxyGen }
        scope.launch {
            try {
                val cfg = _state.value
                val config = GoBridge.proxyConfig(
                    cfg.proxyEndpoint,
                    cfg.proxyServerPublicKey,
                    cfg.proxyPresharedKey,
                    Prefs.proxyPrivateKey,
                )
                if (synchronized(proxyLock) { proxyGen != gen }) return@launch
                GoBridge.startProxy(config)
                // A stop that raced with the Go call must win.
                if (synchronized(proxyLock) { proxyGen != gen }) {
                    GoBridge.stopProxy()
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                if (synchronized(proxyLock) { proxyGen == gen }) {
                    _state.update { it.copy(proxyConn = ConnState.ERROR, proxyDetail = msg) }
                    log("Failed to start proxy: $msg")
                }
            }
        }
    }

    /** Stops the egress proxy off the main thread; safe to call repeatedly. */
    fun stopProxy(context: Context) {
        val app = context.applicationContext
        beginProxyStop()
        if (!HcNodeService.isRunning) return
        try {
            app.startService(
                Intent(app, HcNodeService::class.java).setAction(HcNodeService.ACTION_STOP_PROXY),
            )
        } catch (t: Throwable) {
            log("Failed to notify proxy service: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * Invalidates any in-flight start request and stops the Go proxy on an IO
     * thread. Used by stopProxy, disconnect, service onDestroy and
     * onTaskRemoved.
     */
    internal fun beginProxyStop() {
        synchronized(proxyLock) { proxyGen++ }
        val cur = _state.value
        if (cur.proxyConn != ConnState.STOPPED || cur.proxyDetail.isNotEmpty()) {
            if (cur.proxyConn == ConnState.CONNECTING || cur.proxyConn == ConnState.CONNECTED) {
                log("Stopping egress proxy")
            }
            _state.update { it.copy(proxyConn = ConnState.STOPPED, proxyDetail = "") }
        }
        scope.launch {
            try {
                GoBridge.stopProxy()
            } catch (t: Throwable) {
                log("Failed to stop proxy: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    /** Stops the Go tunnel off the main thread (Go Stop may block up to 20s). */
    internal fun stopTunnelAsync() {
        scope.launch {
            try {
                GoBridge.stop()
            } catch (t: Throwable) {
                log("Failed to stop tunnel: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    /** Called from the Go callback thread for the egress proxy. */
    internal fun onProxyStatus(state: String, detail: String) {
        val normalized = state.lowercase()
        if (normalized == "log") {
            if (detail.isNotBlank()) log("Proxy: $detail")
            return
        }
        val conn = when (normalized) {
            "connecting" -> ConnState.CONNECTING
            "connected" -> ConnState.CONNECTED
            "disconnected" -> ConnState.STOPPED
            "error" -> ConnState.ERROR
            else -> _state.value.proxyConn
        }
        log("Proxy status: $state${if (detail.isNotBlank()) " — $detail" else ""}")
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
        log("Status: $state${if (detail.isNotBlank()) " — $detail" else ""}")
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
            val proxyConn = if (it.proxyConn == ConnState.CONNECTING || it.proxyConn == ConnState.CONNECTED) {
                ConnState.STOPPED
            } else {
                it.proxyConn
            }
            it.copy(
                conn = conn,
                activeBackend = "",
                proxyConn = proxyConn,
                proxyDetail = if (proxyConn == ConnState.STOPPED) "" else it.proxyDetail,
            )
        }
    }
}
