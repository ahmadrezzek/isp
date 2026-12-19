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
        "rest-secure" in msg -> "secure"
        "13231" in msg -> "wgport"
        "10.99.0.0/16" in msg || "مسار آخر" in msg || "another route" in msg -> "network"
        "public key mismatch" in msg || "مفتاح النفق" in msg || "wg-isp" in msg -> "wgkey"
        "tls-id" in msg || "another router on this phone" in msg || "براوتر آخر" in msg -> "tlsconflict"
        "enrollment script" in msg || "توقيع سكربت" in msg -> "signature"
        "www-ssl" in msg -> "rest"
        "existing installation" in msg || "تثبيت سابق" in msg -> "existing"
        "licence" in msg || "ترخيص" in msg -> "licence"
        "dns" in msg || "resolving" in msg -> "dns"
        "certificate" in msg || "شهاد" in msg -> "certificate"
        "7.13" in msg -> "version"
        "401" in msg || "403" in msg || "permission" in msg || "صلاحي" in msg -> "permission"
        "timeout" in msg || "reach" in msg || "الوصول" in msg -> "reach"
        "serial" in msg || "تسلسلي" in msg || "http" in msg -> "input"
        else -> "other"
    }
}

// Compare only the shared prefix. A default route is not an interface address.
internal fun overlapsManagementAddress(cidr:String):Boolean {
    val prefix=cidr.substringAfter('/',"32").toIntOrNull() ?: return false
    if(prefix !in 1..32)return false
    val octets=cidr.substringBefore('/').split('.').map { it.toIntOrNull() ?: return false }
    if(octets.size!=4 || octets.any { it !in 0..255 })return false
    val shift=16-minOf(prefix,16)
    return ((octets[0]*256+octets[1]) shr shift)==((10*256+99) shr shift)
}

internal fun setupHttpsPorts(custom:Int?):List<Int> =
    if(custom==null) listOf(8443,443) else listOf(custom.also { require(it in 1..65535) })
