package com.highclaws.phone

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore AES-256-GCM wrapper for secrets stored in SharedPreferences.
 * Values are stored as "enc:v1:<base64 iv>:<base64 ciphertext+tag>".
 * No androidx.security dependency is used on purpose.
 */
object SecretCipher {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "hcphone_prefs_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val PREFIX = "enc:v1:"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX)

    @Synchronized
    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = keyStore.getEntry(KEY_ALIAS, null)
        if (existing is KeyStore.SecretKeyEntry) return existing.secretKey
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    /** Returns null when the stored value cannot be decrypted (e.g. Keystore key lost). */
    fun decrypt(stored: String): String? {
        return try {
            val parts = stored.removePrefix(PREFIX).split(":", limit = 2)
            if (parts.size != 2) return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            if (iv.size != IV_BYTES) return null
            val encrypted = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Tiny SharedPreferences wrapper. Call [init] once with an application context
 * before reading/writing; every accessor is safe to call from any thread.
 *
 * Sensitive values (session endpoint with the SSH private key, SSH password,
 * WireGuard private key and preshared key) are encrypted with [SecretCipher]
 * before they hit disk. Plaintext values written by older versions are
 * migrated to ciphertext on first read.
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
    private const val KEY_ALLOW_ARBITRARY_SHELL = "allow_arbitrary_shell"
    private const val KEY_ACCESSIBILITY_CONSENT = "accessibility_consent"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    private fun prefs(): SharedPreferences? {
        val ctx = appContext ?: return null
        return ctx.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
    }

    private fun getSecret(key: String): String {
        val p = prefs() ?: return ""
        val stored = p.getString(key, "") ?: ""
        if (stored.isEmpty()) return ""
        if (!SecretCipher.isEncrypted(stored)) {
            // Legacy plaintext from an older version: migrate on first read.
            try {
                p.edit()?.putString(key, SecretCipher.encrypt(stored))?.commit()
            } catch (_: Throwable) {
            }
            return stored
        }
        val plain = SecretCipher.decrypt(stored)
        if (plain == null) {
            // Keystore key is gone (restored data / cleared keystore): drop the
            // undecryptable value instead of crashing or showing garbage.
            p.edit()?.remove(key)?.apply()
            return ""
        }
        return plain
    }

    private fun putSecret(key: String, value: String) {
        val p = prefs() ?: return
        if (value.isEmpty()) {
            p.edit()?.remove(key)?.apply()
            return
        }
        try {
            p.edit()?.putString(key, SecretCipher.encrypt(value))?.apply()
        } catch (_: Throwable) {
            // Keystore unavailable: never fall back to plaintext.
        }
    }

    var endpoint: String
        get() = getSecret(KEY_ENDPOINT)
        set(value) = putSecret(KEY_ENDPOINT, value)

    var password: String
        get() = getSecret(KEY_PASSWORD)
        set(value) = putSecret(KEY_PASSWORD, value)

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
        get() = getSecret(KEY_PROXY_PRESHARED_KEY)
        set(value) = putSecret(KEY_PROXY_PRESHARED_KEY, value)

    /** WireGuard egress proxy: Client Private Key (base64), generated on first start. */
    var proxyPrivateKey: String
        get() = getSecret(KEY_PROXY_PRIVATE_KEY)
        set(value) = putSecret(KEY_PROXY_PRIVATE_KEY, value)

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

    /**
     * When true the remote command policy is bypassed and the sandbox may run
     * any shell command with the selected backend. Off by default.
     */
    var allowArbitraryShell: Boolean
        get() = prefs()?.getBoolean(KEY_ALLOW_ARBITRARY_SHELL, false) ?: false
        set(value) {
            prefs()?.edit()?.putBoolean(KEY_ALLOW_ARBITRARY_SHELL, value)?.apply()
        }

    /**
     * User consent for the accessibility backend (screen reading, screenshots
     * and gesture injection). Off by default; the backend refuses commands
     * until the user explicitly enables it.
     */
    var accessibilityConsent: Boolean
        get() = prefs()?.getBoolean(KEY_ACCESSIBILITY_CONSENT, false) ?: false
        set(value) {
            prefs()?.edit()?.putBoolean(KEY_ACCESSIBILITY_CONSENT, value)?.apply()
        }
}
