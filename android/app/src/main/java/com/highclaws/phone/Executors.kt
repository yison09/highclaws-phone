package com.highclaws.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import hcnode.Callback
import hcnode.Config
import hcnode.ExecResult
import hcnode.Executor
import hcnode.Hcnode
import hcnode.ProxyConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.max

/** Result of one shell command executed by a backend. */
class CmdResult(val stdout: ByteArray, val stderr: String, val exitCode: Int) {
    fun stdoutText(): String = String(stdout, Charsets.UTF_8)
}

interface HcExecutor {
    val name: String
    fun exec(cmd: String, timeoutMs: Long): CmdResult
}

// ---------------------------------------------------------------------------
// Go (gomobile) bridge — the ONLY place that touches generated hcnode classes.
// If gomobile's naming differs (e.g. exec vs Exec), fix it here.
// ---------------------------------------------------------------------------

object GoBridge {
    fun config(endpoint: String, password: String, publicKey: String): Config {
        val c = Config()
        c.setEndpoint(endpoint)
        c.setPassword(password)
        c.setPublicKey(publicKey)
        return c
    }

    fun result(r: CmdResult): ExecResult {
        val e = ExecResult()
        e.setStdout(r.stdout)
        e.setStderr(r.stderr)
        e.setExitCode(r.exitCode.toLong())
        return e
    }

    /** Throws if the Go side fails to start (Go error -> Java exception). */
    fun start(config: Config, executor: Executor, callback: Callback) {
        Hcnode.start(config, executor, callback)
    }

    fun stop() {
        Hcnode.stop()
    }

    fun version(): String = try {
        Hcnode.version() ?: ""
    } catch (_: Throwable) {
        ""
    }

    /** WireGuard egress proxy config (hc-proxy serve's four fields). */
    fun proxyConfig(
        endpoint: String,
        serverPublicKey: String,
        presharedKey: String,
        privateKey: String,
    ): ProxyConfig {
        val c = ProxyConfig()
        c.setEndpoint(endpoint)
        c.setServerPublicKey(serverPublicKey)
        c.setPresharedKey(presharedKey)
        c.setPrivateKey(privateKey)
        return c
    }

    /** Generates a WireGuard keypair; returns {"privateKey":…,"publicKey":…} JSON. */
    fun proxyKeygen(): String = Hcnode.proxyKeygen()

    /** Throws if the Go side fails to start the WireGuard egress proxy. */
    fun startProxy(config: ProxyConfig) {
        Hcnode.startProxy(config, ProxyStatusCallback)
    }

    fun stopProxy() {
        Hcnode.stopProxy()
    }
}

/** Adapter handed to Go: egress proxy status changes update NodeController. */
object ProxyStatusCallback : Callback {
    override fun onStatus(state: String?, detail: String?) {
        NodeController.onProxyStatus(state ?: "", detail ?: "")
    }
}

/** Adapter handed to Go: every Exec() call is dispatched to the selected backend. */
object ExecutorBridge : Executor {
    override fun exec(cmd: String?): ExecResult {
        return GoBridge.result(Dispatcher.exec(cmd ?: ""))
    }
}

/** Adapter handed to Go: tunnel status changes update NodeController.state. */
object StatusCallback : Callback {
    override fun onStatus(state: String?, detail: String?) {
        NodeController.onGoStatus(state ?: "", detail ?: "")
    }
}

// ---------------------------------------------------------------------------
// Dispatcher: picks the backend for each command, records activeBackend, logs.
// ---------------------------------------------------------------------------

object Dispatcher {
    fun timeoutFor(cmd: String): Long {
        val c = cmd.lowercase()
        return when {
            c.contains("screencap") -> 60_000L
            else -> 30_000L
        }
    }

    fun exec(cmd: String): CmdResult {
        // Default-deny command policy: applied before any backend sees the
        // command, unless the user turned on "Allow arbitrary shell".
        val decision = CommandPolicy.check(cmd, Prefs.allowArbitraryShell)
        if (!decision.allowed) {
            NodeController.log("Blocked command (${decision.reason}): $cmd")
            return CmdResult(ByteArray(0), CommandPolicy.message(decision) + "\n", 126)
        }
        val backend = NodeController.state.value.backend
        val executor = AutoExecutor.resolve(backend)
        if (executor == null) {
            val msg = when (backend) {
                ControlBackend.ROOT -> NodeController.str(R.string.exec_error_root_unavailable)
                ControlBackend.SHIZUKU -> NodeController.str(R.string.exec_error_shizuku_unavailable)
                ControlBackend.ACCESSIBILITY -> NodeController.str(R.string.exec_error_accessibility_unavailable)
                ControlBackend.AUTO -> NodeController.str(R.string.exec_error_no_backend)
            }
            NodeController.setActiveBackend("")
            NodeController.log("Exec failed (no usable backend): $cmd")
            return CmdResult(ByteArray(0), msg + "\n", 127)
        }
        NodeController.setActiveBackend(executor.name)
        val timeout = timeoutFor(cmd)
        NodeController.log("[${executor.name}] $cmd")
        return try {
            executor.exec(cmd, timeout)
        } catch (t: Throwable) {
            CmdResult(ByteArray(0), "exec error: ${t.message ?: t.javaClass.simpleName}\n", 125)
        }
    }
}

// ---------------------------------------------------------------------------
// AutoExecutor: SHIZUKU -> ACCESSIBILITY for AUTO; a single tier when the user
// explicitly selected one. ROOT is never picked automatically: it must be
// selected explicitly by the user because it grants unrestricted uid 0 shell.
// ---------------------------------------------------------------------------

class AutoExecutor(
    private val backend: ControlBackend,
    private val availability: (ControlBackend) -> Boolean,
) : HcExecutor {

    override val name: String
        get() = pick()?.name ?: ""

    fun pick(): HcExecutor? {
        if (backend == ControlBackend.AUTO) {
            for (b in ORDER) {
                if (availability(b)) return of(b)
            }
            return null
        }
        return if (availability(backend)) of(backend) else null
    }

    override fun exec(cmd: String, timeoutMs: Long): CmdResult {
        val e = pick() ?: return CmdResult(ByteArray(0), "no available backend\n", 127)
        return e.exec(cmd, timeoutMs)
    }

    companion object {
        // ROOT is intentionally absent: it is only used when selected directly.
        private val ORDER = listOf(ControlBackend.SHIZUKU, ControlBackend.ACCESSIBILITY)

        fun of(b: ControlBackend): HcExecutor? = when (b) {
            ControlBackend.ROOT -> RootExecutor
            ControlBackend.SHIZUKU -> ShizukuExecutor
            ControlBackend.ACCESSIBILITY -> AccessibilityExecutor
            ControlBackend.AUTO -> null
        }

        fun isAvailable(b: ControlBackend): Boolean = when (b) {
            ControlBackend.ROOT -> RootExecutor.isAvailable()
            ControlBackend.SHIZUKU -> ShizukuExecutor.isAvailable()
            // Accessibility also needs the explicit user consent toggle.
            ControlBackend.ACCESSIBILITY -> Prefs.accessibilityConsent && AccessibilityExecutor.isAvailable()
            ControlBackend.AUTO -> false
        }

        fun resolve(backend: ControlBackend): HcExecutor? = AutoExecutor(backend) { isAvailable(it) }.pick()
    }
}

// ---------------------------------------------------------------------------
// RootExecutor: su -c <cmd>
// ---------------------------------------------------------------------------

object RootExecutor : HcExecutor {
    override val name: String = "root"

    private const val CACHE_MS = 10_000L
    @Volatile
    private var lastCheckAt = 0L
    @Volatile
    private var lastCheckResult = false

    fun isAvailable(force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!force && now - lastCheckAt < CACHE_MS) return lastCheckResult
        val ok = checkRoot()
        lastCheckAt = System.currentTimeMillis()
        lastCheckResult = ok
        return ok
    }

    private fun checkRoot(): Boolean {
        return try {
            val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val done = p.waitFor(3, TimeUnit.SECONDS)
            if (!done) {
                p.destroyForcibly()
                return false
            }
            val out = p.inputStream.use { it.readBytes() }
            String(out, Charsets.UTF_8).contains("uid=0")
        } catch (_: Throwable) {
            false
        }
    }

    override fun exec(cmd: String, timeoutMs: Long): CmdResult {
        val timeout = if (timeoutMs > 0L) timeoutMs else 30_000L
        val p = try {
            ProcessBuilder("su", "-c", cmd).redirectErrorStream(false).start()
        } catch (t: Throwable) {
            return CmdResult(ByteArray(0), "root exec failed: ${t.message ?: t.javaClass.simpleName}\n", 125)
        }
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val outPump = pump(p.inputStream, out)
        val errPump = pump(p.errorStream, err)
        val finished = try {
            p.waitFor(timeout, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        val exit: Int
        if (!finished) {
            try {
                p.destroyForcibly()
            } catch (_: Throwable) {
            }
            exit = 124
            err.write("\n[root] command timed out after ${timeout}ms\n".toByteArray(Charsets.UTF_8))
        } else {
            exit = try {
                p.exitValue()
            } catch (_: Throwable) {
                1
            }
        }
        try {
            outPump.join(1000)
            errPump.join(1000)
        } catch (_: InterruptedException) {
        }
        return CmdResult(out.toByteArray(), String(err.toByteArray(), Charsets.UTF_8), exit)
    }

    private fun pump(input: InputStream, sink: ByteArrayOutputStream): Thread {
        val t = Thread {
            try {
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    synchronized(sink) { sink.write(buf, 0, n) }
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    input.close()
                } catch (_: Throwable) {
                }
            }
        }
        t.isDaemon = true
        t.start()
        return t
    }
}

// ---------------------------------------------------------------------------
// ShizukuExecutor: binds ShizukuShellService (Shizuku UserService) via AIDL.
// ---------------------------------------------------------------------------

object ShizukuExecutor : HcExecutor {
    override val name: String = "shizuku"

    private const val USER_SERVICE_VERSION = 1
    private const val BIND_WAIT_MS = 10_000L

    private val lock = Any()
    private val dataLock = Any()

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var shell: IHcShell? = null
    private var connection: ServiceConnection? = null
    private var args: Shizuku.UserServiceArgs? = null
    private val waiters = ArrayList<CountDownLatch>()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun isAvailable(): Boolean {
        return try {
            if (!Shizuku.pingBinder()) return false
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    private fun currentShell(): IHcShell? {
        val s = shell ?: return null
        return try {
            if (s.asBinder().pingBinder()) s else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseWaitersLocked() {
        for (w in waiters) w.countDown()
        waiters.clear()
    }

    private fun ensureShell(waitMs: Long): IHcShell? {
        currentShell()?.let { return it }
        val ctx = appContext ?: return null
        val latch = CountDownLatch(1)
        synchronized(lock) {
            currentShell()?.let { return it }
            waiters.add(latch)
            if (connection == null) {
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        synchronized(lock) {
                            shell = IHcShell.Stub.asInterface(service)
                            releaseWaitersLocked()
                        }
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        synchronized(lock) {
                            shell = null
                        }
                    }

                    override fun onBindingDied(name: ComponentName?) {
                        synchronized(lock) {
                            shell = null
                            connection = null
                            args = null
                            releaseWaitersLocked()
                        }
                    }

                    override fun onNullBinding(name: ComponentName?) {
                        synchronized(lock) {
                            shell = null
                            connection = null
                            args = null
                            releaseWaitersLocked()
                        }
                    }
                }
                val newArgs = Shizuku.UserServiceArgs(ComponentName(ctx, ShizukuShellService::class.java))
                    .daemon(true)
                    .processNameSuffix("shell")
                    .version(USER_SERVICE_VERSION)
                try {
                    Shizuku.bindUserService(newArgs, conn)
                    connection = conn
                    args = newArgs
                } catch (_: Throwable) {
                    waiters.remove(latch)
                    return null
                }
            }
        }
        val connected = try {
            latch.await(waitMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        val s = currentShell()
        if (s == null && !connected) {
            // Binding stalled (e.g. Shizuku restarted) — drop the stale connection so a later call retries.
            synchronized(lock) {
                if (currentShell() == null) {
                    val c = connection
                    val a = args
                    connection = null
                    args = null
                    if (c != null && a != null) {
                        try {
                            Shizuku.unbindUserService(a, c, true)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
        return s
    }

    override fun exec(cmd: String, timeoutMs: Long): CmdResult {
        val timeout = if (timeoutMs > 0L) timeoutMs else 30_000L
        val sh = ensureShell(BIND_WAIT_MS)
            ?: return CmdResult(
                ByteArray(0),
                NodeController.str(R.string.exec_error_shizuku_user_service),
                125,
            )

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val done = CountDownLatch(1)
        val exitCode = AtomicInteger(-1)
        val cb = object : IHcCallback.Stub() {
            override fun onData(data: ByteArray?, errFlag: Boolean) {
                if (data == null || data.isEmpty()) return
                synchronized(dataLock) {
                    if (errFlag) err.write(data) else out.write(data)
                }
            }

            override fun onExit(code: Int) {
                exitCode.set(code)
                done.countDown()
            }
        }
        try {
            sh.exec(cmd, timeout, cb)
        } catch (t: Throwable) {
            synchronized(lock) { shell = null }
            return CmdResult(ByteArray(0), "shizuku exec failed: ${t.message ?: t.javaClass.simpleName}\n", 125)
        }
        val finished = try {
            done.await(timeout + 5_000L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        val outBytes: ByteArray
        val errText: String
        synchronized(dataLock) {
            outBytes = out.toByteArray()
            errText = String(err.toByteArray(), Charsets.UTF_8)
        }
        if (!finished) {
            return CmdResult(outBytes, errText + "\n[shizuku] exec timeout after ${timeout}ms\n", 124)
        }
        return CmdResult(outBytes, errText, exitCode.get())
    }
}

// ---------------------------------------------------------------------------
// AccessibilityExecutor: translates a subset of shell commands into
// AccessibilityService operations. Runs commands from any thread; UI-bound
// work is marshalled to the main thread and awaited with a timeout.
// ---------------------------------------------------------------------------

object AccessibilityExecutor : HcExecutor {
    override val name: String = "accessibility"

    fun isAvailable(): Boolean = PhoneAccessibilityService.instance != null

    override fun exec(cmd: String, timeoutMs: Long): CmdResult {
        if (!Prefs.accessibilityConsent) {
            return CmdResult(
                ByteArray(0),
                NodeController.str(R.string.exec_error_accessibility_not_allowed) + "\n",
                126,
            )
        }
        if (!NodeController.isTunnelConnected()) {
            return CmdResult(
                ByteArray(0),
                NodeController.str(R.string.exec_error_accessibility_not_connected) + "\n",
                126,
            )
        }
        val svc = PhoneAccessibilityService.instance
            ?: return CmdResult(
                ByteArray(0),
                NodeController.str(R.string.exec_error_accessibility_unavailable) + "\n",
                127,
            )
        val trimmed = cmd.trim()
        if (trimmed.isEmpty()) return fail(1, "empty command")
        val timeout = if (trimmed.startsWith("screencap")) {
            max(timeoutMs, 30_000L)
        } else if (timeoutMs > 0L) {
            timeoutMs
        } else {
            30_000L
        }
        return try {
            runBlocking {
                withTimeoutOrNull(timeout) { handle(svc, trimmed) }
                    ?: CmdResult(
                        ByteArray(0),
                        "accessibility command timeout after ${timeout}ms: $trimmed\n",
                        124,
                    )
            }
        } catch (t: Throwable) {
            CmdResult(ByteArray(0), "accessibility exec error: ${t.message ?: t.javaClass.simpleName}\n", 125)
        }
    }

    private suspend fun handle(svc: PhoneAccessibilityService, cmd: String): CmdResult {
        val tokens = splitArgs(cmd)
        if (tokens.isEmpty()) return fail(1, "empty command")
        return when (tokens[0]) {
            "input" -> handleInput(svc, tokens)
            "screencap" -> screencap(svc)
            "uiautomator" -> handleUiAutomator(svc, tokens)
            "am" -> handleAm(svc, tokens)
            "pm" -> handlePm(svc, tokens)
            "dumpsys" -> handleDumpsys(svc, tokens)
            else -> fail(
                127,
                NodeController.str(R.string.exec_error_accessibility_unsupported, tokens[0]),
            )
        }
    }

    // ----- input -----------------------------------------------------------

    private suspend fun handleInput(svc: PhoneAccessibilityService, t: List<String>): CmdResult {
        if (t.size < 2) return fail(1, "input: missing subcommand")
        return when (t[1]) {
            "tap" -> {
                if (t.size < 4) return fail(1, "usage: input tap x y")
                val x = t[2].toFloatOrNull()
                val y = t[3].toFloatOrNull()
                if (x == null || y == null) return fail(1, "input tap: invalid coordinates")
                val done = gesture(svc, x, y, x, y, 50L)
                if (done) ok() else fail(1, "input tap: gesture rejected")
            }

            "swipe" -> {
                if (t.size < 6) return fail(1, "usage: input swipe x1 y1 x2 y2 [duration_ms]")
                val x1 = t[2].toFloatOrNull()
                val y1 = t[3].toFloatOrNull()
                val x2 = t[4].toFloatOrNull()
                val y2 = t[5].toFloatOrNull()
                if (x1 == null || y1 == null || x2 == null || y2 == null) {
                    return fail(1, "input swipe: invalid coordinates")
                }
                val dur = (t.getOrNull(6)?.toLongOrNull() ?: 300L).coerceIn(10L, 60_000L)
                val done = gesture(svc, x1, y1, x2, y2, dur)
                if (done) ok() else fail(1, "input swipe: gesture rejected")
            }

            "text" -> {
                val text = t.drop(2).joinToString(" ").replace("%s", " ")
                setText(svc, text)
            }

            "keyevent" -> {
                val key = t.getOrNull(2)?.uppercase()
                    ?: return fail(1, "usage: input keyevent KEYCODE_BACK|KEYCODE_HOME|KEYCODE_RECENTS")
                val action = when (key) {
                    "KEYCODE_BACK", "BACK", "4" -> AccessibilityService.GLOBAL_ACTION_BACK
                    "KEYCODE_HOME", "HOME", "3" -> AccessibilityService.GLOBAL_ACTION_HOME
                    "KEYCODE_RECENTS", "KEYCODE_APP_SWITCH", "RECENTS", "APP_SWITCH", "187" ->
                        AccessibilityService.GLOBAL_ACTION_RECENTS
                    else -> return fail(1, "input keyevent: unsupported key $key (supported: BACK/HOME/RECENTS)")
                }
                val done = withContext(Dispatchers.Main.immediate) { svc.performGlobalAction(action) }
                if (done) ok() else fail(1, "input keyevent: performGlobalAction failed for $key")
            }

            else -> fail(127, "input: unsupported subcommand ${t[1]}")
        }
    }

    private suspend fun gesture(
        svc: PhoneAccessibilityService,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
    ): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            if (x1 != x2 || y1 != y2) lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(1L))
        val description = GestureDescription.Builder().addStroke(stroke).build()
        return withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val cb = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }
                val accepted = try {
                    svc.dispatchGesture(description, cb, null)
                } catch (_: Throwable) {
                    false
                }
                if (!accepted && cont.isActive) cont.resume(false)
            }
        }
    }

    private suspend fun setText(svc: PhoneAccessibilityService, text: String): CmdResult {
        return withContext(Dispatchers.Main.immediate) {
            try {
                val root = svc.rootInActiveWindow
                if (root == null) return@withContext fail(1, "input text: no active window")
                var target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (target == null) {
                    val activeRoot = svc.windows.firstOrNull { it.isActive }?.root
                    target = activeRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                }
                if (target == null || !target.isEditable) {
                    target = findEditable(root, 0) ?: target
                }
                if (target == null) return@withContext fail(1, "input text: no focused/editable node")
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val done = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (done) ok() else fail(1, "input text: ACTION_SET_TEXT failed")
            } catch (t: Throwable) {
                fail(1, "input text error: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun findEditable(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 40) return null
        if (node.isEditable) return node
        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            val found = findEditable(child, depth + 1)
            if (found != null) return found
        }
        return null
    }

    // ----- screencap -------------------------------------------------------

    private suspend fun screencap(svc: PhoneAccessibilityService): CmdResult {
        val shot = withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine<AccessibilityService.ScreenshotResult?> { cont ->
                try {
                    svc.takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        svc.mainExecutor,
                        object : AccessibilityService.TakeScreenshotCallback {
                            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                                if (cont.isActive) {
                                    cont.resume(screenshot)
                                } else {
                                    try {
                                        screenshot.hardwareBuffer.close()
                                    } catch (_: Throwable) {
                                    }
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) cont.resume(null)
                            }
                        },
                    )
                } catch (_: Throwable) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        } ?: return fail(1, "screencap: takeScreenshot failed")

        val bytes = withContext(Dispatchers.Default) {
            val buffer = shot.hardwareBuffer
            var software: Bitmap? = null
            try {
                val hw = Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace)
                software = hw?.copy(Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
            } finally {
                try {
                    buffer.close()
                } catch (_: Throwable) {
                }
            }
            val bmp = software
            if (bmp == null) {
                null
            } else {
                val baos = ByteArrayOutputStream()
                try {
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                } finally {
                    bmp.recycle()
                }
                baos.toByteArray()
            }
        } ?: return fail(1, "screencap: failed to encode PNG")

        return CmdResult(bytes, "", 0)
    }

    // ----- uiautomator dump ------------------------------------------------

    private suspend fun handleUiAutomator(svc: PhoneAccessibilityService, t: List<String>): CmdResult {
        if (t.getOrNull(1) != "dump") return fail(127, "uiautomator: only 'dump' is supported")
        var path: String? = null
        for (i in 2 until t.size) {
            val a = t[i]
            if (a.startsWith("-")) continue
            path = a
        }
        val xml = withContext(Dispatchers.Main.immediate) {
            val root = svc.rootInActiveWindow ?: return@withContext null
            val sb = StringBuilder(4096)
            sb.append("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>")
            sb.append("<hierarchy rotation=\"").append(displayRotation(svc)).append("\">")
            val counter = intArrayOf(0)
            appendNode(sb, root, 0, counter)
            sb.append("</hierarchy>")
            sb.toString()
        } ?: return fail(1, "uiautomator dump: no active window")

        var note = ""
        if (!path.isNullOrBlank()) {
            try {
                File(path).writeText(xml)
            } catch (t2: Throwable) {
                note = "uiautomator dump: cannot write $path: ${t2.message ?: t2.javaClass.simpleName}\n"
            }
        }
        return CmdResult(xml.toByteArray(Charsets.UTF_8), note, 0)
    }

    private fun displayRotation(svc: PhoneAccessibilityService): Int {
        return try {
            val dm = svc.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun appendNode(
        sb: StringBuilder,
        node: AccessibilityNodeInfo,
        index: Int,
        counter: IntArray,
    ) {
        if (counter[0] > MAX_DUMP_NODES) return
        counter[0]++
        val rect = Rect()
        node.getBoundsInScreen(rect)
        sb.append("<node")
        sb.append(" index=\"").append(index).append("\"")
        sb.append(" text=\"").append(esc(node.text)).append("\"")
        sb.append(" resource-id=\"").append(esc(node.viewIdResourceName)).append("\"")
        sb.append(" class=\"").append(esc(node.className)).append("\"")
        sb.append(" package=\"").append(esc(node.packageName)).append("\"")
        sb.append(" content-desc=\"").append(esc(node.contentDescription)).append("\"")
        sb.append(" checkable=\"").append(node.isCheckable).append("\"")
        sb.append(" checked=\"").append(node.isChecked).append("\"")
        sb.append(" clickable=\"").append(node.isClickable).append("\"")
        sb.append(" enabled=\"").append(node.isEnabled).append("\"")
        sb.append(" focusable=\"").append(node.isFocusable).append("\"")
        sb.append(" focused=\"").append(node.isFocused).append("\"")
        sb.append(" scrollable=\"").append(node.isScrollable).append("\"")
        sb.append(" long-clickable=\"").append(node.isLongClickable).append("\"")
        sb.append(" password=\"").append(node.isPassword).append("\"")
        sb.append(" selected=\"").append(node.isSelected).append("\"")
        sb.append(" bounds=\"").append(rect.toShortString()).append("\"")
        val count = node.childCount
        if (count == 0) {
            sb.append(" />")
            return
        }
        sb.append(">")
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            appendNode(sb, child, i, counter)
        }
        sb.append("</node>")
    }

    private fun esc(cs: CharSequence?): String {
        if (cs == null) return ""
        val s = cs.toString()
        val sb = StringBuilder(s.length + 8)
        for (ch in s) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                '\n' -> sb.append("&#10;")
                '\r' -> sb.append("&#13;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    // ----- am start --------------------------------------------------------

    private suspend fun handleAm(svc: PhoneAccessibilityService, t: List<String>): CmdResult {
        if (t.getOrNull(1) != "start") return fail(127, "am: only 'am start' is supported")
        val intent = Intent()
        var component: String? = null
        var action: String? = null
        var data: String? = null
        var pkg: String? = null
        var mime: String? = null
        var i = 2
        while (i < t.size) {
            when (val a = t[i]) {
                "-n" -> {
                    component = t.getOrNull(i + 1)
                    i += 2
                }

                "-a" -> {
                    action = t.getOrNull(i + 1)
                    i += 2
                }

                "-d" -> {
                    data = t.getOrNull(i + 1)
                    i += 2
                }

                "-p" -> {
                    pkg = t.getOrNull(i + 1)
                    i += 2
                }

                "-t" -> {
                    mime = t.getOrNull(i + 1)
                    i += 2
                }

                "-f" -> i += 2

                "-e", "--es" -> {
                    val k = t.getOrNull(i + 1)
                    val v = t.getOrNull(i + 2)
                    if (k != null && v != null) intent.putExtra(k, v)
                    i += 3
                }

                else -> i += 1
            }
        }
        if (component != null) {
            val parts = component.split("/", limit = 2)
            if (parts.size != 2 || parts[0].isEmpty()) {
                return fail(1, "Error: bad component: $component")
            }
            val p = parts[0]
            val c = if (parts[1].startsWith(".")) p + parts[1] else parts[1]
            intent.component = ComponentName(p, c)
        }
        if (action != null) intent.action = action
        if (data != null) intent.data = Uri.parse(data)
        if (mime != null) intent.type = mime
        if (pkg != null && component == null) intent.setPackage(pkg)
        if (intent.component == null && intent.action == null && intent.data == null) {
            return fail(1, "Error: Intent does not specify a component (-n) or action (-a)")
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            withContext(Dispatchers.Main.immediate) { svc.startActivity(intent) }
            CmdResult(
                "Starting: Intent { $intent }\nStatus: ok\n".toByteArray(Charsets.UTF_8),
                "",
                0,
            )
        } catch (t2: Throwable) {
            CmdResult(
                ByteArray(0),
                "Error: Activity not started, ${t2.javaClass.simpleName}: ${t2.message}\n",
                1,
            )
        }
    }

    // ----- pm list packages ------------------------------------------------

    private fun handlePm(svc: PhoneAccessibilityService, t: List<String>): CmdResult {
        if (t.getOrNull(1) != "list" || t.getOrNull(2) != "packages") {
            return fail(127, "pm: only 'pm list packages' is supported")
        }
        val opts = t.drop(3)
        val showPath = opts.contains("-f")
        val thirdOnly = opts.contains("-3")
        val systemOnly = opts.contains("-s")
        val enabledOnly = opts.contains("-e")
        val filter = opts.lastOrNull { !it.startsWith("-") }
        return try {
            val pm = svc.packageManager
            val pkgs = pm.getInstalledPackages(0)
            val lines = ArrayList<String>()
            for (pi in pkgs) {
                val app = pi.applicationInfo ?: continue
                val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (thirdOnly && isSystem) continue
                if (systemOnly && !isSystem) continue
                if (enabledOnly && !app.enabled) continue
                if (!filter.isNullOrEmpty() && !pi.packageName.contains(filter)) continue
                if (showPath) {
                    lines.add("package:${app.sourceDir ?: ""}=${pi.packageName}")
                } else {
                    lines.add("package:${pi.packageName}")
                }
            }
            lines.sort()
            val text = if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n"
            CmdResult(text.toByteArray(Charsets.UTF_8), "", 0)
        } catch (t2: Throwable) {
            fail(1, "pm list packages error: ${t2.message ?: t2.javaClass.simpleName}")
        }
    }

    // ----- dumpsys window --------------------------------------------------

    private suspend fun handleDumpsys(svc: PhoneAccessibilityService, t: List<String>): CmdResult {
        val sub = t.getOrNull(1)
        if (sub != "window" && sub != "windows") {
            return fail(127, "dumpsys: only 'dumpsys window' is supported")
        }
        return withContext(Dispatchers.Main.immediate) {
            val sb = StringBuilder()
            sb.append("WINDOW MANAGER WINDOWS (dumpsys window)\n")
            val wins: List<AccessibilityWindowInfo> = try {
                svc.windows
            } catch (_: Throwable) {
                emptyList()
            }
            val root = try {
                svc.rootInActiveWindow
            } catch (_: Throwable) {
                null
            }
            val active = wins.firstOrNull { it.isActive } ?: wins.firstOrNull { it.isFocused }
            val pkg = active?.root?.packageName ?: root?.packageName
            val title = active?.title?.toString() ?: ""
            val cls = when {
                title.contains("/") -> title.substringAfter("/")
                title.isNotEmpty() -> title
                else -> ""
            }
            if (pkg != null || title.isNotEmpty()) {
                val hash = Integer.toHexString(active?.hashCode() ?: root?.hashCode() ?: 0)
                sb.append("  mCurrentFocus=Window{").append(hash).append(" u0 ")
                    .append(pkg ?: "").append("/").append(cls).append("}\n")
                sb.append("  mFocusedApp=ActivityRecord{")
                    .append(pkg ?: "").append("/").append(cls).append("}\n")
            } else {
                sb.append("  mCurrentFocus=null\n")
            }
            sb.append("  windows=").append(wins.size).append("\n")
            for (w in wins.take(12)) {
                val wr = Rect()
                w.getBoundsInScreen(wr)
                val wpkg = w.root?.packageName ?: ""
                sb.append("  Window{").append(Integer.toHexString(w.hashCode()))
                    .append(" u0 ").append(wpkg).append("/").append(w.title ?: "").append("}")
                    .append(" type=").append(w.type)
                    .append(" active=").append(w.isActive)
                    .append(" focused=").append(w.isFocused)
                    .append(" bounds=").append(wr.toShortString())
                    .append("\n")
            }
            CmdResult(sb.toString().toByteArray(Charsets.UTF_8), "", 0)
        }
    }

    // ----- helpers ---------------------------------------------------------

    private fun ok(stdout: ByteArray = ByteArray(0), stderr: String = ""): CmdResult =
        CmdResult(stdout, stderr, 0)

    private fun fail(code: Int, msg: String): CmdResult =
        CmdResult(ByteArray(0), if (msg.endsWith("\n")) msg else msg + "\n", code)

    /** Minimal POSIX-ish tokenizer: whitespace splits, single/double quotes group. */
    private fun splitArgs(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var hasToken = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            val q = quote
            when {
                q != null -> {
                    if (c == q) {
                        quote = null
                    } else if (c == '\\' && q == '"' && i + 1 < s.length) {
                        i++
                        cur.append(s[i])
                    } else {
                        cur.append(c)
                    }
                }

                c == '\'' || c == '"' -> {
                    quote = c
                    hasToken = true
                }

                c.isWhitespace() -> {
                    if (hasToken || cur.isNotEmpty()) {
                        out.add(cur.toString())
                        cur.setLength(0)
                        hasToken = false
                    }
                }

                else -> {
                    cur.append(c)
                    hasToken = true
                }
            }
            i++
        }
        if (hasToken || cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    private const val MAX_DUMP_NODES = 5000
}
