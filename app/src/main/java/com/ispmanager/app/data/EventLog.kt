package com.ispmanager.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Per-account, per-router history. The old unlabelled log is preserved without guessing its router. */
class EventLog(context: Context,routerId:String?) {
    private val prefs=context.getSharedPreferences(context.accountFile("event_log_v3_"+(routerId ?: "unselected")),Context.MODE_PRIVATE)
    private val selected=routerId!=null
    companion object {private val lock=Any()}

    private fun read():List<AlertEvent> {
        if(!selected)return emptyList()
        val text=prefs.getString("events",null) ?: return emptyList()
        val arr=JSONArray(text)
        return (0 until arr.length()).map {
            val o=arr.getJSONObject(it)
            val a=o.optJSONArray("a") ?: JSONArray()
            AlertEvent(o.getLong("t"),o.optString("k"),(0 until a.length()).map{i->a.optString(i)})
        }
    }
    fun all():List<AlertEvent> = synchronized(lock){runCatching{read()}.getOrDefault(emptyList())}
    fun add(events:List<AlertEvent>) = synchronized(lock) {
        if(!selected || events.isEmpty())return@synchronized
        // Never overwrite a damaged history with a new empty baseline.
        val merged=(events+read()).take(200)
        val arr=JSONArray()
        merged.forEach{arr.put(JSONObject().put("t",it.time).put("k",it.kind).put("a",JSONArray(it.args)))}
        check(prefs.edit().putString("events",arr.toString()).commit()){"Event history not saved"}
    }
    fun clear():Unit=synchronized(lock){if(selected)prefs.edit().remove("events").apply();Unit}
}
