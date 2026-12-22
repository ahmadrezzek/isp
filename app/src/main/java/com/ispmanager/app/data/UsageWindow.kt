package com.ispmanager.app.data

import java.time.LocalDate
import org.json.JSONObject

internal data class UsageWindow(val today:LocalDate,val rows:Map<String,JSONObject>,val stale:Boolean) {
    val days=(29 downTo 0).map {
        val date=today.minusDays(it.toLong())
        val row=rows[date.toString()]
        Triple(date,row?.optLong("down")?:0L,row?.optLong("up")?:0L)
    }
    val month=days.filter { it.first.month==today.month }
    val partialMonth=month.first().first.dayOfMonth!=1
}

internal fun usageWindow(snapshot:JSONObject?):UsageWindow? {
    val array=snapshot?.optJSONArray("days") ?: return null
    val today=try { LocalDate.parse(snapshot.optString("today")) }
        catch(_:java.time.DateTimeException){return null}
    val rows=mutableMapOf<String,JSONObject>()
    for(i in 0 until array.length()){
        val row=array.optJSONObject(i) ?: continue
        val date=try{LocalDate.parse(row.optString("date"))}catch(_:java.time.DateTimeException){continue}
        if(date>today || date<today.minusDays(29))continue
        rows[date.toString()]=row
    }
    return if(rows.isEmpty())null else UsageWindow(today,rows,snapshot.optBoolean("stale"))
}
