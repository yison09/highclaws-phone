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
    private const val KEY_PROXY_ENDPOINT = "proxy_endpoint"
    private const val KEY_PROXY_SERVER_KEY = "proxy_server_key"
    private const val KEY_PROXY_PRESHARED_KEY = "proxy_preshared_key"
    private const val KEY_PROXY_PRIVATE_KEY = "proxy_private_key"
    private const val KEY_PROXY_CLIENT_KEY = "proxy_client_key"
    private const val KEY_AUTO_CONNECT = "auto_connect"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    private const val KEY_LANGUAGE = "language"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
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

    /**
     * WireGuard egress proxy (`hc-proxy serve`): Server WireGuard Endpoint as
     * host:port, exactly as printed by the HighClaws console.
     */
    var proxyEndpoint: String
        get() = prefs()?.getString(KEY_PROXY_ENDPOINT, "") ?: ""
        set(value) {
            prefs()?.edit()?.putString(KEY_PROXY_ENDPOINT, value)?.apply()
        }

    /** WireGuard egress proxy: Sandbox WireGuard Public Key (base64). */
    var proxyServerPublicKey: String
        get() = prefs()?.getString(KEY_PROXY_SERVER_KEY, "") ?: ""
        set(value) {
            prefs()?.edit()?.putString(KEY_PROXY_SERVER_KEY, value)?.apply()
        }

    /** WireGuard egress proxy: optional Preshared Key (base64, empty = none). */
    var proxyPresharedKey: String
        get() = prefs()?.getString(KEY_PROXY_PRESHARED_KEY, "") ?: ""
        set(value) {
            prefs()?.edit()?.putString(KEY_PROXY_PRESHARED_KEY, value)?.apply()
        }

    /** WireGuard egress proxy: Client Private Key (base64), generated on first start. */
    var proxyPrivateKey: String
        get() = prefs()?.getString(KEY_PROXY_PRIVATE_KEY, "") ?: ""
        set(value) {
            prefs()?.edit()?.putString(KEY_PROXY_PRIVATE_KEY, value)?.apply()
        }

    /** WireGuard egress proxy: Client Public Key (base64) to paste into the console. */
    var proxyClientPublicKey: String
        get() = prefs()?.getString(KEY_PROXY_CLIENT_KEY, "") ?: ""
        set(value) {
            prefs()?.edit()?.putString(KEY_PROXY_CLIENT_KEY, value)?.apply()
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

    /**
     * UI language tag: "" = follow system, "en", "zh-CN".
     * Mirrors the Android 13+ per-app locale (see AppLocale).
     */
    var language: String
        get() = prefs()?.getString(KEY_LANGUAGE, "") ?: ""
        set(value) {
            prefs()?.edit()?.putString(KEY_LANGUAGE, value)?.apply()
        }
}
