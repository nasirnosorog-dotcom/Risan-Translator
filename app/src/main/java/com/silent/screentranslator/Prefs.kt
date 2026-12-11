package com.silent.screentranslator

import android.content.Context
import android.content.SharedPreferences
import com.google.mlkit.nl.translate.TranslateLanguage

object Prefs {
    const val FILE_NAME = "silent_translator_prefs"
    const val KEY_ENABLED = "enabled"
    const val KEY_AUTO_SCAN = "auto_scan"
    const val KEY_SOURCE_LANG = "source_lang"
    const val KEY_TARGET_LANG = "target_lang"
    const val KEY_OPACITY_PERCENT = "opacity_percent"
    const val KEY_DARK_OVERLAY = "dark_overlay"
    const val KEY_SKIP_EDITABLE = "skip_editable"

    fun get(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        get(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        get(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun isAutoScanEnabled(context: Context): Boolean =
        get(context).getBoolean(KEY_AUTO_SCAN, true)

    fun setAutoScanEnabled(context: Context, enabled: Boolean) {
        get(context).edit().putBoolean(KEY_AUTO_SCAN, enabled).apply()
    }

    fun getSourceLang(context: Context): String =
        get(context).getString(KEY_SOURCE_LANG, TranslateLanguage.ENGLISH)
            ?: TranslateLanguage.ENGLISH

    fun setSourceLang(context: Context, code: String) {
        get(context).edit().putString(KEY_SOURCE_LANG, code).apply()
    }

    fun getTargetLang(context: Context): String =
        get(context).getString(KEY_TARGET_LANG, TranslateLanguage.RUSSIAN)
            ?: TranslateLanguage.RUSSIAN

    fun setTargetLang(context: Context, code: String) {
        get(context).edit().putString(KEY_TARGET_LANG, code).apply()
    }

    fun getOpacityPercent(context: Context): Int =
        get(context).getInt(KEY_OPACITY_PERCENT, 92).coerceIn(50, 100)

    fun setOpacityPercent(context: Context, percent: Int) {
        get(context).edit().putInt(KEY_OPACITY_PERCENT, percent.coerceIn(50, 100)).apply()
    }

    fun isDarkOverlay(context: Context): Boolean =
        get(context).getBoolean(KEY_DARK_OVERLAY, true)

    fun setDarkOverlay(context: Context, dark: Boolean) {
        get(context).edit().putBoolean(KEY_DARK_OVERLAY, dark).apply()
    }

    fun isSkipEditable(context: Context): Boolean =
        get(context).getBoolean(KEY_SKIP_EDITABLE, true)

    fun setSkipEditable(context: Context, skip: Boolean) {
        get(context).edit().putBoolean(KEY_SKIP_EDITABLE, skip).apply()
    }
}
