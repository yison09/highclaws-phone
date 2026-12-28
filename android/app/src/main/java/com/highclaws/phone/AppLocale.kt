package com.highclaws.phone

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * In-app language selection: follow system / English / Simplified Chinese.
 *
 * - The selection is always persisted in [Prefs.language].
 * - On Android 13+ it is also written to the platform per-app locale
 *   ([LocaleManager]), so the system "App languages" settings and the app agree;
 *   at startup the platform value is treated as the source of truth there.
 * - On Android 12 and below the fallback is the stored preference plus a
 *   configuration-wrapped Context ([localize]), applied in MainActivity
 *   attachBaseContext and by [str] for non-Activity callers.
 *
 * Resource folders: default values/strings.xml is English, values-zh-rCN is
 * Simplified Chinese.
 */
object AppLocale {
    const val TAG_SYSTEM = ""
    const val TAG_EN = "en"
    const val TAG_ZH_CN = "zh-CN"

    /** All selectable options, in display order. */
    val choices = listOf(TAG_SYSTEM, TAG_EN, TAG_ZH_CN)

    /** Maps any incoming BCP-47 tag onto one of the three supported values. */
    fun normalize(tag: String?): String {
        val t = tag?.replace('_', '-')?.lowercase() ?: return TAG_SYSTEM
        return when {
            t.isEmpty() || t == "system" -> TAG_SYSTEM
            t.startsWith("zh") -> TAG_ZH_CN
            t.startsWith("en") -> TAG_EN
            else -> TAG_SYSTEM
        }
    }

    /** The currently selected tag ("" = follow system). */
    fun currentTag(context: Context): String {
        val stored = Prefs.language
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val system = Api33.systemTag(context)
            if (system != stored) {
                // Changed from the system settings page: mirror it locally.
                Prefs.language = system
                return system
            }
        }
        return stored
    }

    /** Stores the choice and, on Android 13+, updates the platform per-app locale. */
    fun setLanguage(context: Context, tag: String) {
        val normalized = normalize(tag)
        Prefs.language = normalized
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Api33.setLocales(context, normalized)
        }
    }

    private fun localeFor(tag: String): Locale? = when (tag) {
        TAG_EN -> Locale.ENGLISH
        TAG_ZH_CN -> Locale.SIMPLIFIED_CHINESE
        else -> null
    }

    /** Context whose resources resolve in the selected language (system -> unchanged). */
    fun localize(context: Context): Context {
        val locale = localeFor(currentTag(context)) ?: return context
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return context.createConfigurationContext(config)
    }

    /** Resolves a string resource in the selected language for non-Activity callers. */
    fun str(context: Context, resId: Int, vararg args: Any): String =
        localize(context).getString(resId, *args)

    /** Platform per-app language API (Android 13+), kept in its own class. */
    @android.annotation.TargetApi(Build.VERSION_CODES.TIRAMISU)
    private object Api33 {
        fun systemTag(context: Context): String {
            val lm = context.getSystemService(Context.LOCALE_SERVICE) as? LocaleManager
                ?: return TAG_SYSTEM
            val locales = lm.applicationLocales
            if (locales.isEmpty) return TAG_SYSTEM
            return normalize(locales.toLanguageTags())
        }

        fun setLocales(context: Context, tag: String) {
            val lm = context.getSystemService(Context.LOCALE_SERVICE) as? LocaleManager ?: return
            lm.applicationLocales = if (tag == TAG_SYSTEM) {
                LocaleList.getEmptyLocaleList()
            } else {
                LocaleList.forLanguageTags(tag)
            }
        }
    }
}
