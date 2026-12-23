package com.ispmanager.app.data

internal fun widgetTotals(users:Set<String>,active:List<String>,known:Boolean,disabled:Set<String>):Pair<Int?,Int?> {
    if(!known)return null to null
    val sessions=active.toSet()
    return users.count{it in sessions} to users.count{it !in sessions && it !in disabled}
}

internal fun widgetPages(order:String,height:Int):List<List<Int>> {
    val fields=order.split(",").mapNotNull{it.toIntOrNull()}.filter{it in 0..5}.distinct()
    return fields.ifEmpty{listOf(0,1,2,3)}.chunked(((height-66)/25).coerceIn(1,6))
}

internal data class WidgetRate(val account:String,val router:String,val portSetting:String,
    val at:Long,val rate:Pair<Long,Long>) {
    fun current(scope:String,id:String,port:String,now:Long):Pair<Long,Long>? =
        rate.takeIf { account==scope && router==id && portSetting==port && now-at in 0L..20000L }
}
