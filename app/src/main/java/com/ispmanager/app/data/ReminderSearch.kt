package com.ispmanager.app.data

internal fun matchesReminder(query:String,label:String,user:String,phone:String,international:String):Boolean {
    fun normal(value:String)=value.map{it.digitToIntOrNull()?.digitToChar() ?: it}.joinToString("")
    val needle=normal(query.trim())
    if(normal(label).contains(needle,true) || normal(user).contains(needle,true))return true
    val digits=needle.filter{it.isDigit()}
    return digits.isNotEmpty() && needle.none{it.isLetter()} &&
        (international.contains(digits) || normal(phone).filter{it.isDigit()}.contains(digits))
}
