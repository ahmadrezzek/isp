package com.ispmanager.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

/**
 * What the user did in the app (disable, speed change, payment...), newest first.
 * [id] is made on the phone so the server can ignore a batch it already has. [action] is a short code for the owner's
 * page, [router] says the action changed the router (so it is named in the backup note), [sent] says the server has it.
 */
data class ActivityEntry(
    val time: Long,
    val text: String,
    val id: String = "",
    val action: String = "",
    val router: Boolean = false,
    val sent: Boolean = false
)

class ActivityLog(context: Context) {
    private val prefs = context.getSharedPreferences(context.accountFile("activity_log"), Context.MODE_PRIVATE)

    /** Entries older than this were cleared by the person: they stay hidden even when the server sends them back. */
    private val clearedAt: Long get() = prefs.getLong("cleared_at", 0L)

    private fun read(): List<ActivityEntry> {
        val text = prefs.getString("items", null) ?: return emptyList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                val t = o.getLong("t")
                val x = o.optString("x")
                // Entries from before the sync existed get a stable id made from their time and text.
                val id = o.optString("i").ifBlank { "l" + java.lang.Long.toString(t, 36) + Integer.toHexString(x.hashCode()) }
                ActivityEntry(t, x, id, o.optString("a"), o.optInt("r") == 1, o.optInt("s") == 1)
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun write(list: List<ActivityEntry>) {
        val cleared = clearedAt
        val arr = JSONArray()
        list.filter { !(it.sent && it.time <= cleared) }.take(MAX).forEach {
            arr.put(
                JSONObject().put("t", it.time).put("x", it.text).put("i", it.id).put("a", it.action)
                    .put("r", if (it.router) 1 else 0).put("s", if (it.sent) 1 else 0)
            )
        }
        prefs.edit().putString("items", arr.toString()).apply()
    }

    /** What the person sees: newest first, without what they cleared. */
    @Synchronized
    fun all(): List<ActivityEntry> = read().filter { it.time > clearedAt }

    @Synchronized
    fun add(text: String, action: String = "app.change", router: Boolean = false) {
        val id = "a" + java.util.UUID.randomUUID().toString().replace("-", "").take(20)
        write(listOf(ActivityEntry(System.currentTimeMillis(), text, id, action, router, false)) + read())
    }

    /** Entries the server does not have yet, oldest first, at most [max]. */
    @Synchronized
    fun unsent(max: Int): List<ActivityEntry> = read().filter { !it.sent }.sortedBy { it.time }.take(max)

    @Synchronized
    fun markSent(ids: Set<String>) {
        if (ids.isEmpty()) return
        write(read().map { if (it.id in ids) it.copy(sent = true) else it })
    }

    /** Adds what the server holds and the phone does not (after a reinstall, or from another phone). */
    @Synchronized
    fun merge(remote: List<ActivityEntry>) {
        if (remote.isEmpty()) return
        val local = read()
        val remoteIds = remote.map { it.id }.toHashSet()
        val have = local.map { it.id }.toHashSet()
        val cleared = clearedAt
        val fresh = remote.filter { it.id !in have && it.time > cleared }
        val merged = (local.map { if (it.id in remoteIds) it.copy(sent = true) else it } + fresh).sortedByDescending { it.time }
        write(merged)
    }

    /** Hides everything so far. What the server has not received yet is still sent. */
    @Synchronized
    fun clear() {
        prefs.edit().putLong("cleared_at", System.currentTimeMillis()).apply()
        write(read())
    }

    private companion object { const val MAX = 500 }
}

/**
 * Daily data usage per subscriber, collected by the background service from the PPPoE
 * interface counters. Stored in a small file: day -> user -> [download bytes, upload bytes].
 */
class UsageStore(context: Context) {
    private val file = File(context.filesDir, context.accountFile("usage")+".json")

    @Synchronized
    private fun read(): JSONObject = try {
        if (file.exists()) JSONObject(file.readText()) else JSONObject()
    } catch (e: Exception) {
        JSONObject()
    }

    /** Adds the bytes of one sampling step to today. */
    @Synchronized
    fun add(deltas: Map<String, Pair<Long, Long>>, today: LocalDate = LocalDate.now()) {
        if (deltas.isEmpty()) return
        val root = read()
        val key = today.toString()
        val day = root.optJSONObject(key) ?: JSONObject().also { root.put(key, it) }
        for ((user, d) in deltas) {
            val cur = day.optJSONArray(user)
            val down = (cur?.optLong(0) ?: 0L) + d.first
            val up = (cur?.optLong(1) ?: 0L) + d.second
            day.put(user, JSONArray().put(down).put(up))
        }
        // Keep about two months.
        val limit = today.minusDays(62).toString()
        val old = root.keys().asSequence().filter { it < limit }.toList()
        old.forEach { root.remove(it) }
        try { file.writeText(root.toString()) } catch (e: Exception) { /* disk full: skip this sample */ }
    }

    /** The last [days] days for one user, oldest first, as (day, download, upload). */
    @Synchronized
    fun userDays(user: String, days: Int, today: LocalDate = LocalDate.now()): List<Triple<LocalDate, Long, Long>> {
        val root = read()
        return (days - 1 downTo 0).map { back ->
            val d = today.minusDays(back.toLong())
            val a = root.optJSONObject(d.toString())?.optJSONArray(user)
            Triple(d, a?.optLong(0) ?: 0L, a?.optLong(1) ?: 0L)
        }
    }

    /** Total of the current month per user: user -> (download, upload). */
    @Synchronized
    fun monthTotals(today: LocalDate = LocalDate.now()): Map<String, Pair<Long, Long>> {
        val root = read()
        val prefix = today.toString().take(7)
        val out = mutableMapOf<String, Pair<Long, Long>>()
        for (k in root.keys()) {
            if (!k.startsWith(prefix)) continue
            val day = root.getJSONObject(k)
            for (u in day.keys()) {
                val a = day.getJSONArray(u)
                val p = out[u] ?: (0L to 0L)
                out[u] = (p.first + a.optLong(0)) to (p.second + a.optLong(1))
            }
        }
        return out
    }

    @Synchronized
    fun hasData(): Boolean = file.exists() && file.length() > 5
}

/** Results of the quality tests run from the subscriber page. */
data class QualitySample(val time: Long, val avgMs: Double?, val lossPercent: Int)

class QualityStore(context: Context) {
    private val prefs = context.getSharedPreferences(context.accountFile("quality_log"), Context.MODE_PRIVATE)

    @Synchronized
    fun get(key: String): List<QualitySample> {
        val text = prefs.getString(key, null) ?: return emptyList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                QualitySample(o.getLong("t"), if (o.has("a")) o.getDouble("a") else null, o.optInt("l"))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun add(key: String, s: QualitySample) {
        val merged = (get(key) + s).takeLast(30)
        val arr = JSONArray()
        merged.forEach {
            val o = JSONObject().put("t", it.time).put("l", it.lossPercent)
            it.avgMs?.let { a -> o.put("a", a) }
            arr.put(o)
        }
        prefs.edit().putString(key, arr.toString()).apply()
    }
}

/** Numbers the home-screen widget shows; written by the app and the background service. */
class WidgetState(context: Context) {
    private val prefs = context.getSharedPreferences(context.accountFile("widget_state"), Context.MODE_PRIVATE)

    fun save(online: Int, total: Int, sectorsDown: Int) {
        prefs.edit().putInt("online", online).putInt("total", total).putInt("down", sectorsDown)
            .putLong("time", System.currentTimeMillis()).apply()
    }

    val online get() = prefs.getInt("online", 0)
    val total get() = prefs.getInt("total", 0)
    val sectorsDown get() = prefs.getInt("down", 0)
    val time get() = prefs.getLong("time", 0L)
}
