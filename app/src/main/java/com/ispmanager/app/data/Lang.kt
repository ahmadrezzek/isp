package com.ispmanager.app.data

import java.util.Locale

enum class Lang(val code: String) {
    EN("en"), AR("ar");

    companion object {
        fun from(code: String?) = entries.firstOrNull { it.code == code } ?: EN
    }
}

/** The language the app is showing right now (also read by the background service). */
object I18n {
    @Volatile
    var current: Lang = Lang.EN
}

/**
 * Translates an English UI text. The English text is the key; texts with values use
 * plain %s placeholders, so the Arabic version must keep the values in the same order.
 */
fun translate(lang: Lang, en: String, vararg args: Any?): String {
    val base = if (lang == Lang.AR) ArabicStrings.map[en] ?: en else en
    if (args.isEmpty()) return base
    return try {
        String.format(Locale.US, base, *args)
    } catch (e: Exception) {
        base
    }
}

fun tr(en: String, vararg args: Any?): String = translate(I18n.current, en, *args)

class AppPrefs(context: android.content.Context) {
    private val prefs = context.getSharedPreferences("app_prefs", android.content.Context.MODE_PRIVATE)

    var language: Lang
        get() = Lang.from(prefs.getString("lang", "en"))
        set(v) = prefs.edit().putString("lang", v.code).apply()

    /** Name of the WAN interface chosen by the user. Empty means "detect it from the default route". */
    var wanPort: String
        get() = prefs.getString("wan", "") ?: ""
        set(v) = prefs.edit().putString("wan", v).apply()
}
