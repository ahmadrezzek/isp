package com.ispmanager.app.data

internal data class RadioRow(val ip:String,val mac:String,val label:String,val registered:Boolean)

private fun ipv4(s:String):Long? {
    val parts=s.split('.')
    if(parts.size!=4)return null
    var n=0L
    for(part in parts){
        val b=part.toIntOrNull() ?: return null
        if(b !in 0..255 || b.toString()!=part)return null
        n=n*256+b
    }
    return n
}

internal fun validRadioRange(text:String):Boolean {
    val bits=text.substringAfter('/',"").toIntOrNull() ?: return false
    return bits in 0..32 && ipv4(text.substringBefore('/'))!=null
}

// Bulk password change for radios picked by address. These keys never clash with subscriber user names.
private const val RADIO_KEY="radio-ip:"
internal fun radioKey(ip:String)=RADIO_KEY+ip

/** The address behind [key], only if it is one of the radios the user picked from the list. */
internal fun radioHost(key:String,picked:Set<String>):String? =
    key.takeIf{it.startsWith(RADIO_KEY)}?.removePrefix(RADIO_KEY)?.takeIf{it in picked && ipv4(it)!=null}

// Filter the existing router inventory only. Conflicting addresses need manual review.
internal fun radioRows(range:String,devices:List<RouterDevice>,sectors:List<Sector>):List<RadioRow> {
    require(validRadioRange(range))
    val shift=32-range.substringAfter('/').toInt()
    val network=ipv4(range.substringBefore('/'))!! shr shift
    val registered=sectors.filter{it.brand.equals("ubiquiti",true)||it.brand.equals("ubnt",true)}.associateBy{it.host}
    return devices.groupBy{it.ip}.mapNotNull{(ip,entries)->
        val address=ipv4(ip) ?: return@mapNotNull null
        if((address shr shift)!=network)return@mapNotNull null
        val d=entries.distinctBy{it.mac}.singleOrNull() ?: return@mapNotNull null
        val sector=registered[ip]
        if(sector==null && !d.looksLikeDish)return@mapNotNull null
        RadioRow(ip,d.mac,sector?.name?.ifBlank{d.host} ?: d.host,sector!=null)
    }.sortedBy{ipv4(it.ip)}
}
