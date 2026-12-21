package com.ispmanager.app.data

internal fun widgetPages(order:String,height:Int):List<List<Int>> {
    val fields=order.split(",").mapNotNull{it.toIntOrNull()}.filter{it in 0..5}.distinct()
    return fields.ifEmpty{listOf(0,1,2,3)}.chunked(((height-66)/25).coerceIn(1,6))
}
