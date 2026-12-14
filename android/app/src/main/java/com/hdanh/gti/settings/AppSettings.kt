package com.hdanh.gti.settings

import android.content.Context
import android.content.SharedPreferences

/**
 * User settings shared by the app UI and [com.hdanh.gti.bubble.BubbleService].
 *
 * The UI writes, the service listens with [SharedPreferences.OnSharedPreferenceChangeListener]
 * so bubble size, opacity, and default languages apply live.
 */
object AppSettings {

    data class LanguageOption(val code: String, val label: String)

    const val PREFS = "gti_settings"

    const val KEY_MODE = "mode"
    const val MODE_BUBBLE = "bubble"
    const val MODE_NOTIFICATION = "notification"

    const val KEY_CAPTURE_SCOPE = "capture_scope"
    const val SCOPE_FULL = "full"
    const val SCOPE_REGION = "region"

    const val KEY_BUBBLE_SIZE_DP = "bubble_size_dp"
    const val BUBBLE_SIZE_MIN_DP = 28
    const val BUBBLE_SIZE_MAX_DP = 64
    const val BUBBLE_SIZE_DEFAULT_DP = 40

    const val KEY_BUBBLE_ALPHA = "bubble_alpha"
    const val BUBBLE_ALPHA_MIN = 0.3f
    const val BUBBLE_ALPHA_MAX = 1f
    const val BUBBLE_ALPHA_DEFAULT = 0.75f

    const val KEY_SOURCE_LANG = "source_lang"
    const val KEY_TARGET_LANG = "target_lang"
    const val DEFAULT_SOURCE_LANG = "auto"
    const val DEFAULT_TARGET_LANG = "vi"

    const val KEY_MAX_IMAGE_DIM = "max_image_dim"
    const val MAX_IMAGE_DIM_DEFAULT = 1440
    const val JPEG_QUALITY = 85

    /** Longest-edge downscale cap in pixels; 0 means original resolution. */
    val IMAGE_DIM_OPTIONS: List<Pair<Int, String>> = listOf(
        480 to "480p",
        720 to "720p",
        1080 to "1080p",
        1440 to "1440p",
        1920 to "1920p",
        0 to "Full",
    )

    val SOURCE_LANGUAGES: List<LanguageOption> = listOf(
        LanguageOption("auto", "Auto"),
        LanguageOption("en", "English"),
        LanguageOption("vi", "Tiếng Việt"),
        LanguageOption("ja", "日本語"),
        LanguageOption("ko", "한국어"),
        LanguageOption("zh-CN", "中文 (简体)"),
        LanguageOption("zh-TW", "中文 (繁體)"),
        LanguageOption("th", "ไทย"),
        LanguageOption("fr", "Français"),
        LanguageOption("de", "Deutsch"),
        LanguageOption("es", "Español"),
        LanguageOption("ru", "Русский"),
        LanguageOption("id", "Indonesia"),
    )

    val TARGET_LANGUAGES: List<LanguageOption> = SOURCE_LANGUAGES.filter { it.code != "auto" }

    fun languageLabel(code: String): String =
        SOURCE_LANGUAGES.firstOrNull { it.code == code }?.label ?: code

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun mode(context: Context): String =
        when (prefs(context).getString(KEY_MODE, MODE_BUBBLE)) {
            MODE_NOTIFICATION -> MODE_NOTIFICATION
            else -> MODE_BUBBLE
        }

    fun setMode(context: Context, mode: String) {
        prefs(context).edit().putString(KEY_MODE, mode).apply()
    }

    fun captureScope(context: Context): String =
        when (prefs(context).getString(KEY_CAPTURE_SCOPE, SCOPE_FULL)) {
            SCOPE_REGION -> SCOPE_REGION
            else -> SCOPE_FULL
        }

    fun setCaptureScope(context: Context, scope: String) {
        prefs(context).edit().putString(KEY_CAPTURE_SCOPE, scope).apply()
    }

    fun bubbleSizeDp(context: Context): Int =
        prefs(context).getInt(KEY_BUBBLE_SIZE_DP, BUBBLE_SIZE_DEFAULT_DP)
            .coerceIn(BUBBLE_SIZE_MIN_DP, BUBBLE_SIZE_MAX_DP)

    fun setBubbleSizeDp(context: Context, value: Int) {
        prefs(context).edit()
            .putInt(KEY_BUBBLE_SIZE_DP, value.coerceIn(BUBBLE_SIZE_MIN_DP, BUBBLE_SIZE_MAX_DP))
            .apply()
    }

    fun bubbleAlpha(context: Context): Float =
        prefs(context).getFloat(KEY_BUBBLE_ALPHA, BUBBLE_ALPHA_DEFAULT)
            .coerceIn(BUBBLE_ALPHA_MIN, BUBBLE_ALPHA_MAX)

    fun setBubbleAlpha(context: Context, value: Float) {
        prefs(context).edit()
            .putFloat(KEY_BUBBLE_ALPHA, value.coerceIn(BUBBLE_ALPHA_MIN, BUBBLE_ALPHA_MAX))
            .apply()
    }

    fun sourceLanguage(context: Context): String =
        prefs(context).getString(KEY_SOURCE_LANG, DEFAULT_SOURCE_LANG)
            ?.takeIf { code -> SOURCE_LANGUAGES.any { it.code == code } }
            ?: DEFAULT_SOURCE_LANG

    fun setSourceLanguage(context: Context, code: String) {
        prefs(context).edit().putString(KEY_SOURCE_LANG, code).apply()
    }

    fun targetLanguage(context: Context): String =
        prefs(context).getString(KEY_TARGET_LANG, DEFAULT_TARGET_LANG)
            ?.takeIf { code -> TARGET_LANGUAGES.any { it.code == code } }
            ?: DEFAULT_TARGET_LANG

    fun setTargetLanguage(context: Context, code: String) {
        prefs(context).edit().putString(KEY_TARGET_LANG, code).apply()
    }

    fun maxImageDimension(context: Context): Int {
        val value = prefs(context).getInt(KEY_MAX_IMAGE_DIM, MAX_IMAGE_DIM_DEFAULT)
        return if (IMAGE_DIM_OPTIONS.any { it.first == value }) value else MAX_IMAGE_DIM_DEFAULT
    }

    fun setMaxImageDimension(context: Context, maxDim: Int) {
        prefs(context).edit().putInt(KEY_MAX_IMAGE_DIM, maxDim).apply()
    }
}
