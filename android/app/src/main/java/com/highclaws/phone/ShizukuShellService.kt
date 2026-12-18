package com.highclaws.phone

import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs inside the Shizuku user-service process (uid 2000 for Shizuku, uid 0 for
 * Sui/root). Executes shell commands with /system/bin/sh and streams stdout /
 * stderr back to the app in small chunks through [IHcCallback].
 *
 * This class must have a public no-arg constructor; Shizuku instantiates it
 * directly (it extends IHcShell.Stub, i.e. it is a Binder, not a normal Service).
 */
class ShizukuShellService : IHcShell.Stub() {

    private val pool = Executors.newCachedThreadPool()

    override fun exec(cmd: String?, timeoutMs: Long, cb: IHcCallback?) {
        if (cb == null) return
        val command = cmd ?: ""
        val timeout = if (timeoutMs > 0L) timeoutMs else DEFAULT_TIMEOUT_MS
        try {
            pool.execute {
                try {
                    runCommand(command, timeout, cb)
                } catch (t: Throwable) {
                    sendData(cb, ("shizuku shell error: ${t.message ?: t.javaClass.simpleName}\n").toByteArray(Charsets.UTF_8), true)
                    sendExit(cb, 127)
                }
            }
        } catch (t: Throwable) {
            sendData(cb, ("shizuku shell rejected command: ${t.message ?: t.javaClass.simpleName}\n").toByteArray(Charsets.UTF_8), true)
            sendExit(cb, 127)
        }
    }

    private fun runCommand(command: String, timeoutMs: Long, cb: IHcCallback) {
        val process = ProcessBuilder("/system/bin/sh", "-c", command)
            .redirectErrorStream(false)
            .start()
        val outPump = pump(process.inputStream, cb, false)
        val errPump = pump(process.errorStream, cb, true)

        val finished = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }

        val exitCode: Int
        if (!finished) {
            try {
                process.destroyForcibly()
            } catch (_: Throwable) {
            }
            sendData(cb, "\n[shizuku] command timed out after ${timeoutMs}ms\n".toByteArray(Charsets.UTF_8), true)
            exitCode = 124
        } else {
            exitCode = try {
                process.exitValue()
            } catch (_: Throwable) {
                1
            }
        }

        try {
            outPump.join(1000)
            errPump.join(1000)
        } catch (_: InterruptedException) {
        }
        sendExit(cb, exitCode)
    }

    private fun pump(input: InputStream, cb: IHcCallback, err: Boolean): Thread {
        val t = Thread {
            val buf = ByteArray(CHUNK_SIZE)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    val ok = sendData(cb, buf.copyOf(n), err)
                    if (!ok) break
                    // Small pause keeps the oneway binder queue from overflowing when
                    // a command (e.g. screencap -p) produces megabytes of output.
                    try {
                        Thread.sleep(1)
                    } catch (_: InterruptedException) {
                        break
                    }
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

    private fun sendData(cb: IHcCallback, data: ByteArray, err: Boolean): Boolean {
        return try {
            cb.onData(data, err)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun sendExit(cb: IHcCallback, code: Int) {
        try {
            cb.onExit(code)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 30_000L
        private const val CHUNK_SIZE = 16 * 1024
    }
}
