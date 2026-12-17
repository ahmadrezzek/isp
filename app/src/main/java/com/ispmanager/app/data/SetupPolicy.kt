package com.ispmanager.app.data

data class SetupPolicy(val revision:Int=0, val timeout:Int=4, val retries:Int=8) {
    init {
        require(revision>=0 && timeout in listOf(4,6,10,15) && retries in listOf(2,4,6,8))
    }
}

internal fun privateSetupHost(host:String):Boolean {
    val fields=host.trim().split('.')
    if(fields.size!=4 || fields.any { it.toIntOrNull()?.toString()!=it || it.toInt() !in 0..255 }) return false
    return fields[0]=="10" || (fields[0]=="172" && fields[1].toInt() in 16..31) ||
        (fields[0]=="192" && fields[1]=="168")
}

internal fun setupReason(note:String):String {
    val msg=note.lowercase()
    return when {
        "dns" in msg || "resolving" in msg -> "dns"
        "certificate" in msg || "شهاد" in msg -> "certificate"
        "7.13" in msg -> "version"
        "401" in msg || "403" in msg || "permission" in msg || "صلاحي" in msg -> "permission"
        "timeout" in msg || "reach" in msg || "الوصول" in msg -> "reach"
        "serial" in msg || "تسلسلي" in msg || "http" in msg -> "input"
        else -> "other"
    }
}
