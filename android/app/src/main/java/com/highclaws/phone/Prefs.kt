package com.highclaws.phone

import android.content.Context
import android.content.SharedPreferences

/**
 * Tiny SharedPreferences wrapper. Call [init] once with an application context
 * before reading/writing; every accessor is safe to call from any thread.
 */
object Prefs {
    private const val FILE_NAME = "hcphone"
    private const val KEY_ENDPOINT = "endpoint"
    private const val KEY_PASSWORD = "password"
    private const val KEY_PUBLIC_KEY = "public_key"
    private const val KEY_BACKEND = "backend"
    private const val KEY_AUTO_CONNECT = "auto_connect"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun prefs(): SharedPreferences? {
        val ctx = appContext ?: return null
        return ctx.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
    }

    var endpoint: String
        get() = prefs()?.getString(KEY_ENDPOINT, "") ?: ""
        set(value) {
            prefs()?.edit()?.putString(KEY_ENDPOINT, value)?.apply()
        }

    var password: String
        get() = prefs()?.getString(KEY_PASSWORD, "") ?: ""
        set(value) {
            prefs()?.edit()?.putString(KEY_PASSWORD, value)?.apply()
        }

    var publicKey: String
        get() = prefs()?.getString(KEY_PUBLIC_KEY, "") ?: ""
        set(value) {
            prefs()?.edit()?.putString(KEY_PUBLIC_KEY, value)?.apply()
        }

    var backend: ControlBackend
        get() {
            val name = prefs()?.getString(KEY_BACKEND, ControlBackend.AUTO.name) ?: ControlBackend.AUTO.name
            return try {
                ControlBackend.valueOf(name)
            } catch (_: Throwable) {
                ControlBackend.AUTO
            }
        }
        set(value) {
            prefs()?.edit()?.putString(KEY_BACKEND, value.name)?.apply()
        }

    /** True while the user wants the tunnel to come back after a reboot / service kill. */
    var autoConnect: Boolean
        get() = prefs()?.getBoolean(KEY_AUTO_CONNECT, false) ?: false
        set(value) {
            prefs()?.edit()?.putBoolean(KEY_AUTO_CONNECT, value)?.apply()
        }

    /** Keep the screen on while the tunnel is connected (FLAG_KEEP_SCREEN_ON). */
    var keepScreenOn: Boolean
        get() = prefs()?.getBoolean(KEY_KEEP_SCREEN_ON, true) ?: true
        set(value) {
            prefs()?.edit()?.putBoolean(KEY_KEEP_SCREEN_ON, value)?.apply()
        }
}
