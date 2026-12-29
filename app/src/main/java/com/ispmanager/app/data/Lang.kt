package com.ispmanager.app.data

import java.util.Locale

enum class Lang(val code: String) {
    EN("en"), AR("ar");

    companion object {
        fun resolve(saved:String?, phone:Locale):Lang =
            entries.firstOrNull { it.code == saved }
                ?: if (phone.language.equals("ar", ignoreCase=true)) AR else EN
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

private val wanSelectionLock=Any()

class AppPrefs(context: android.content.Context) {
    private val prefs = context.getSharedPreferences(context.accountFile("app_prefs"), android.content.Context.MODE_PRIVATE)

    // A missing preference follows the device. Keep explicit choices from older builds.
    var languageOverride: Lang?
        get() = prefs.getString("lang",null)?.let { code -> Lang.entries.firstOrNull { it.code == code } }
        set(v) = prefs.edit().putString("lang", v?.code).putBoolean("dirty:lang",true).apply()

    val language: Lang
        get() {
            val locales=android.content.res.Resources.getSystem().configuration.locales
            val primary=if(locales.isEmpty) Locale.getDefault() else locales[0]
            return Lang.resolve(languageOverride?.code,primary ?: Locale.getDefault())
        }

    /** Name of the WAN interface chosen by the user. Empty means "detect it from the default route". */
    internal fun wanPortFor(routerId:String?,knownIds:List<String>):String = synchronized(wanSelectionLock){
        if(routerId==null)return@synchronized ""
        val key="wan:$routerId"
        if(prefs.contains(key))return@synchronized prefs.getString(key,"").orEmpty()
        val legacy=prefs.getString("wan","").orEmpty()
        if(legacy.isBlank() || prefs.getBoolean("wan-legacy-unassigned",false))return@synchronized ""
        val owner=prefs.getString("wan-legacy-owner",null)
        if(owner!=null)return@synchronized if(owner==routerId)legacy else ""
        // Bind the legacy selection once, only when there is a unique possible owner.
        if(knownIds.distinct().singleOrNull()==routerId){
            if(prefs.edit().putString("wan-legacy-owner",routerId).commit())legacy else ""
        }else{
            prefs.edit().putBoolean("wan-legacy-unassigned",true).commit()
            ""
        }
    }

    internal fun setWanPortFor(routerId:String,value:String){
        synchronized(wanSelectionLock){prefs.edit().putString("wan:$routerId",value).apply()}
    }

    /** 0 = follow the phone, 1 = light, 2 = dark. */
    var theme: Int
        get() = prefs.getInt("theme", 0)
        set(v) = prefs.edit().putInt("theme", v).putBoolean("dirty:theme",true).apply()

    /** Text size: 0 = small, 1 = normal, 2 = large. */
    var fontSize: Int
        get() = prefs.getInt("font", 1)
        set(v) = prefs.edit().putInt("font", v).putBoolean("dirty:font",true).apply()

    var lockEnabled: Boolean
        get() = prefs.getBoolean("lock", false)
        set(v) = prefs.edit().putBoolean("lock", v).apply()

    /** Show the "inside or outside the network" question every time the app opens. */
    var askAtStart: Boolean
        get() = prefs.getBoolean("ask_at_start", true)
        set(v) = prefs.edit().putBoolean("ask_at_start", v).apply()

    /** The last answer to that question. The background monitor reads it too, to know which address to use. */
    var outsideNetwork: Boolean
        get() = prefs.getBoolean("outside_network", false)
        set(v) = prefs.edit().putBoolean("outside_network", v).apply()

    /** The fourth check on the main screen: a name and an address (IP or domain) the owner chooses to help find faults. */
    var monitorLabel: String
        get() = prefs.getString("monitor_label", "") ?: ""
        set(v) = prefs.edit().putString("monitor_label", v).apply()

    var monitorAddress: String
        get() = prefs.getString("monitor_address", "") ?: ""
        set(v) = prefs.edit().putString("monitor_address", v).apply()

    var autoBackup: Boolean
        get() = prefs.getBoolean("auto_backup", false)
        set(v) = prefs.edit().putBoolean("auto_backup", v).apply()

    /** Sales report notifications at the end of each day and month. */
    var salesReports: Boolean
        get() = prefs.getBoolean("sales_reports", true)
        set(v) = prefs.edit().putBoolean("sales_reports", v).putBoolean("dirty:sales_reports",true).apply()

    var lastDailyReport: String
        get() = prefs.getString("last_daily_report", "") ?: ""
        set(v) = prefs.edit().putString("last_daily_report", v).apply()

    var lastMonthlyReport: String
        get() = prefs.getString("last_monthly_report", "") ?: ""
        set(v) = prefs.edit().putString("last_monthly_report", v).apply()

    var lastBackup: Long
        get() = prefs.getLong("last_backup", 0L)
        set(v) = prefs.edit().putLong("last_backup", v).apply()

    /** Days after the payment day before a subscriber appears in the "to cut off" list. */
    var cutoffDays: Int
        get() = prefs.getInt("cutoff", 5)
        set(v) = prefs.edit().putInt("cutoff", v).putBoolean("dirty:cutoff",true).apply()

    /** Reminder text with {name}, {amount} and {day}. Empty means the built-in text. */
    var reminder: String
        get() = prefs.getString("reminder", "") ?: ""
        set(v) = prefs.edit().putString("reminder", v).putBoolean("dirty:reminder",true).apply()

    /** Name and phone of the network owner, printed on every receipt. */
    var networkName: String
        get() = prefs.getString("net_name", "") ?: ""
        set(v) = prefs.edit().putString("net_name", v).putBoolean("dirty:net_name",true).apply()

    var networkPhone: String
        get() = prefs.getString("net_phone", "") ?: ""
        set(v) = prefs.edit().putString("net_phone", v).putBoolean("dirty:net_phone",true).apply()

    /** Bluetooth address of the receipt printer chosen last time. */
    var printerAddress: String
        get() = prefs.getString("printer", "") ?: ""
        set(v) = prefs.edit().putString("printer", v).apply()

    /** Calling code of the owner's country, added to local numbers for WhatsApp. */
    var countryCode: String
        get() = prefs.getString("country", "963") ?: "963"
        set(v) = prefs.edit().putString("country", v).putBoolean("dirty:country",true).apply()
}
