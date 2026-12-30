package com.ispmanager.app.data

import org.json.JSONObject
import kotlin.math.roundToInt

internal fun routerBoolean(value:String):Boolean?=when(value.trim().lowercase()){
    "true","yes"->true
    "false","no"->false
    else->null
}

/** Missing, invalid, duplicate, or unsolicited measurements are not zero traffic. */
internal fun trafficMeasurements(rows:List<JSONObject>,requested:List<String>):Map<String,Pair<Long,Long>> {
    val names=requested.filter{it.isNotBlank()}.toSet()
    return rows.groupBy{it.optString("name")}.mapNotNull{(name,entries)->
        if(name !in names || entries.size!=1)return@mapNotNull null
        val row=entries.single()
        val rx=row.optString("rx-bits-per-second").toLongOrNull()?.takeIf{it>=0} ?: return@mapNotNull null
        val tx=row.optString("tx-bits-per-second").toLongOrNull()?.takeIf{it>=0} ?: return@mapNotNull null
        name to (rx to tx)
    }.toMap()
}

/** A duration is valid only if the entire value is understood. */
internal fun routerRttMs(text:String):Double? {
    val value=text.trim()
    value.toDoubleOrNull()?.let{return it.takeIf{it.isFinite() && it>=0}}
    val regex=Regex("""([0-9]+(?:\.[0-9]+)?)(ms|us|µs|ns|s)""")
    val parts=regex.findAll(value).toList()
    if(parts.isEmpty() || parts.joinToString(""){it.value}!=value)return null
    return parts.sumOf{part->
        val n=part.groupValues[1].toDouble()
        when(part.groupValues[2]){"s"->n*1000;"ms"->n;"ns"->n/1_000_000;else->n/1000}
    }.takeIf{it.isFinite() && it>=0}
}

/** RouterOS returns a summary row; no/partial/malformed reply is unknown, not 100% loss. */
internal fun pingMeasurement(rows:List<JSONObject>,count:Int):PingResult {
    require(count>0)
    val summary=rows.lastOrNull() ?: throw RouterException("Ping result unavailable")
    val sent=summary.optString("sent").toIntOrNull()
    val received=summary.optString("received").toIntOrNull()
    if(sent!=count || received==null || received !in 0..count)throw RouterException("Ping result incomplete")
    val loss=((count-received)*100.0/count).roundToInt()
    val raw=summary.optString("packet-loss").trim().removeSuffix("%")
    if(raw.isNotBlank()){
        val reported=raw.toDoubleOrNull()
        if(reported==null || !reported.isFinite() || reported !in 0.0..100.0 ||
            kotlin.math.abs(reported-loss)>1)throw RouterException("Ping result inconsistent")
    }
    val avg=if(received==0)null else routerRttMs(summary.optString("avg-rtt"))
    return PingResult(avg,loss,count,received)
}

/** Explicitly validate the route table rows rather than trusting RouterOS's query filter. */
internal fun defaultRouteRows(rows:List<JSONObject>):List<JSONObject> {
    val candidates=rows.filter{it.optString("dst-address")=="0.0.0.0/0" &&
        routerBoolean(it.optString("active"))==true && routerBoolean(it.optString("disabled"))!=true &&
        it.optString("routing-table").let{table->table.isBlank() || table=="main"}}
    val distances=candidates.map{it.optString("distance").toIntOrNull()?.takeIf{d->d>=0}}
    if(distances.any{it==null})return candidates // all possibilities must agree when a priority is unreadable
    val distance=distances.filterNotNull().minOrNull()
    return if(distance==null)candidates else candidates.filter{it.optString("distance").toIntOrNull()==distance}
}

internal fun <T> agreedMeasurement(values:List<T?>):T? =
    values.filterNotNull().distinct().singleOrNull()?.takeIf{values.all{v->v==it}}

internal fun widgetFresh(now:Long,at:Long,limit:Long):Boolean = at>0 && now-at in 0L..limit

internal fun monitoringInterval(value:Int)=value.coerceIn(15,300)


// Public connection identity only; no passwords or session tokens are stored in widget preferences.
internal fun widgetBinding(router:RouterConn):String =
    java.security.MessageDigest.getInstance("SHA-256").digest(
        listOf(router.id,router.host,router.port.toString(),router.username,router.certFingerprint.orEmpty(),
            router.tunnelHost.orEmpty(),router.useHttps.toString()).joinToString("\u0000").toByteArray()
    ).joinToString(""){"%02x".format(it.toInt() and 255)}
