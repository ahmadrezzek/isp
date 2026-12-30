package com.ispmanager.app.data

import org.json.JSONObject

internal object RouterTags {
    fun scheduler(name: String) = "ARAM-TEK - " + when(name) {
        "aramtek-heartbeat" -> "Server Heartbeat"
        "aramtek-backup" -> "Automatic Backup"
        "aramtek-backup-bin" -> "Automatic Backup - Binary"
        "aramtek-traffic" -> "PPP Traffic Statistics"
        HotspotScripts.MONITOR -> "Hotspot Expiry Monitor"
        TempOpen.SWEEP -> "Temporary Device Access - Cleanup"
        else -> "Router Setup - $name"
    }
    fun queue(name:String) = "ARAM-TEK - " + when(name) {
        "Whatsapp" -> "WhatsApp Speed Bypass"
        "Game" -> "PUBG Speed Bypass"
        "Speedtest" -> "Speedtest Bypass"
        "FreeFire", "Telegram", "ShamCash" -> "$name Speed Bypass"
        "free-all" -> "Unlimited Speed All"
        else -> "Unlimited Speed - " + name.removePrefix("free-u-").removePrefix("free-h-")
    }
    fun dns(name:String) = "ARAM-TEK - DNS - $name"
    fun rule(old:String) = "ARAM-TEK - " + when(old) {
        "BLOCK: SpeedTest" -> "Block Speedtest"
        "BLOCK: Porn sites" -> "Adult Content Filter"
        else -> old.removePrefix("FREE: ").replace("Whatsapp","WhatsApp").replace("SpeedTest","Speedtest").replace("  "," ").let {
            it.substringBefore(" ")+" Speed Bypass - "+it.substringAfter(" ")
        }
    }
    fun matches(row:JSONObject,r:AddonRule):Boolean {
        if(row.optString("comment") !in setOf(r.comment,rule(r.comment)) || row.optBoolean("dynamic")) return false
        return r.fields.all { (k,v) ->
            val a=row.optString(k)
            a==v || (v=="no" && a=="false") || (k=="port" && v.split(',').sorted()==a.split(',').sorted())
        }
    }
    /** Whether [row] is one of the rules the add-on makes today, not one an earlier version made. */
    fun current(row:JSONObject):String? = Addons.specs.values.asSequence().flatMap { (it.mangle+it.filter).asSequence() }
        .firstOrNull { matches(row,it) }?.comment
    fun retired(row:JSONObject,spec:AddonSpec):Boolean = spec.retired.any { matches(row,it) }
    fun known(row:JSONObject):String? = Addons.specs.values.asSequence().flatMap { (it.mangle+it.filter+it.retired).asSequence() }
        .firstOrNull { matches(row,it) }?.comment

    // Refresh active IPs in RAM, never write a static entry for each login.
    val sources = listOf("/ppp active","/ip hotspot active").joinToString("\n") { path ->
        """:foreach client in=[$path print as-value] do={
:local clientIP (ZZclient->"address")
:if ([:typeof [:toip ZZclientIP]] = "ip") do={
:do { /ip firewall address-list add list="ARAMTEK-DNS-CLIENTS" address=ZZclientIP timeout=2m comment="ARAM-TEK - DNS Subscriber" } on-error={}
}
}""".replace("ZZ","\$")
    }
}
