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
    val sent: Boolean = false,
    val routerSerial:String?=null,
    val rejected:Boolean=false
)

class ActivityLog(context: Context) {
    private val identity=synchronized(Session::class.java){
        val session=Session(context)
        Triple(session.accountId,context.accountFile("activity_log"),session.token)
    }
    private val owner=identity.first
    private val scope=identity.second
    private val prefs = context.getSharedPreferences(scope, Context.MODE_PRIVATE)
    internal fun belongsTo(context:Context,session:Session,token:String)=
        owner>0 && owner==session.accountId && identity.third==token && session.token==token && context.accountFile("activity_log")==scope

    private val clearedAt: Long get() = prefs.getLong("cleared_at", 0L)
    private fun read(): List<ActivityEntry> {
        val text = prefs.getString("items", null) ?: return emptyList()
        val arr = JSONArray(text)
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            val t = o.getLong("t")
            val x = o.optString("x")
            val id = o.optString("i").ifBlank { "l" + java.lang.Long.toString(t, 36) + Integer.toHexString(x.hashCode()) }
            ActivityEntry(t,x,id,o.optString("a"),o.optInt("r")==1,o.optInt("s")==1,
                o.optString("serial").takeIf{it.isNotBlank()},o.optBoolean("rejected"))
        }
    }

    private fun write(list: List<ActivityEntry>,cleared:Long=clearedAt) {
        val arr = JSONArray()
        val kept=ActionReceipts.retain(list,cleared)
        kept.forEach {
            arr.put(JSONObject().put("t",it.time).put("x",it.text).put("i",it.id).put("a",it.action)
                .put("r",if(it.router)1 else 0).put("s",if(it.sent)1 else 0)
                .put("serial",it.routerSerial?:"").put("rejected",it.rejected))
        }
        check(prefs.edit().putString("items",arr.toString()).putLong("cleared_at",cleared).commit()) {"Activity log not saved"}
    }
    fun all(): List<ActivityEntry> = synchronized(lock){
        if(owner<=0)emptyList() else runCatching{read().filter{it.time>clearedAt}.take(500)}.getOrDefault(emptyList())
    }
    fun add(text:String,action:String="app.change",router:Boolean=false,serial:String?=null)=synchronized(lock){
        check(owner>0){"No verified activity account"}
        val local=read()
        check(local.count{!it.sent&&!it.rejected}<ActionReceipts.MAX_PENDING){"Activity log pending queue full"}
        val id="a"+java.util.UUID.randomUUID().toString().replace("-","")
        write(listOf(ActivityEntry(System.currentTimeMillis(),text.take(200),id,action,router,false,serial))+local)
    }
    fun unsent(max:Int):List<ActivityEntry> = synchronized(lock){
        check(owner>0)
        read().filter{!it.sent&&!it.rejected}.sortedBy{it.time}.take(max)
    }
    internal fun markResults(results:Map<String,String>)=synchronized(lock){
        write(read().map{e->
            when(results[e.id]){
                "accepted","duplicate"->e.copy(sent=true)
                "rejected","conflict"->e.copy(rejected=true)
                else->e
            }
        })
    }
    fun merge(remote:List<ActivityEntry>)=synchronized(lock){
        if(remote.isEmpty())return@synchronized
        val local=read()
        val have=local.map{it.id}.toHashSet()
        val fresh=remote.filter{it.id !in have && it.time>clearedAt}
        // GET is not a receipt; it never marks a pending local event as sent.
        write((local+fresh).sortedByDescending{it.time})
    }
    fun clear()=synchronized(lock){write(read(),System.currentTimeMillis())}
    private companion object{val lock=Any()}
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
