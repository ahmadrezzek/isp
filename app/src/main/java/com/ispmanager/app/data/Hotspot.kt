package com.ispmanager.app.data

data class HotspotServer(val id: String, val name: String, val iface: String, val profile: String, val pool: String, val disabled: Boolean)

/** A hotspot user profile (a package). The price is kept in its comment as "price:5", like for PPP packages. */
data class HotspotProfile(
    val id: String,
    val name: String,
    val rateLimit: String,
    val sharedUsers: String,
    val price: Double?,
    val extraComment: String,
    val onLogin: String
) {
    /** True when the first-login script of this app is part of the profile's login script. */
    val hasOurScript: Boolean get() = HotspotScripts.hasOurs(onLogin)
    /** True when the profile already runs some other login script. */
    val hasOtherScript: Boolean get() = runCatching { HotspotScripts.strip(onLogin).isNotBlank() }.getOrDefault(true)
}

/** What the router already has for the hotspot. Nothing here is changed by reading it. */
data class HotspotInfo(
    val servers: List<HotspotServer>,
    val profiles: List<HotspotProfile>,
    val userCount: Int,
    val activeCount: Int
)

/** A hotspot IP binding. "bypassed" means the device does not need to log in. */
data class Binding(
    val id: String,
    val address: String,
    val mac: String,
    val server: String,
    val type: String,
    val comment: String,
    val disabled: Boolean
)

/** A DHCP alert on one interface: it warns when a DHCP server other than the valid ones answers. */
data class DhcpGuard(
    val id: String,
    val iface: String,
    val valid: String,
    val unknown: List<String>,
    val disabled: Boolean
)

/** A DHCP server nobody approved, with the port it sits behind when the bridge table says so. */
data class RogueDhcp(val iface: String, val mac: String, val port: String)

enum class CardState { NEW, USED, EXPIRED }

/** Card details from legacy email or nobind email and comment. */
data class HotspotCard(
    val id: String,
    val name: String,
    val password: String,
    val profile: String,
    val disabled: Boolean,
    val comment: String,
    val validity: String,
    val batch: String,
    /** Price of this card in USD, chosen when the card was made. Empty when none. */
    val price: String,
    /** First login as the router wrote it (clock text), or empty while the card is unused. */
    val firstAt: String,
    val expired: Boolean,
    val uptime: String,
    val email: String = "",
    val limitUptime: String = "",
    val limitBytes: String = "",
    val bytesIn: Long = 0,
    val bytesOut: Long = 0,
    val passwordReadable:Boolean=true
) {
    val state: CardState
        get() = when {
            expired -> CardState.EXPIRED
            firstAt.isNotBlank() || "first" in CardCodec.tokens(comment) ||
                uptime.any { it in '1'..'9' } || bytesIn > 0 || bytesOut > 0 -> CardState.USED
            else -> CardState.NEW
        }

    val firstTime: java.time.LocalDateTime? get() = parseRosDateTime(firstAt.replace('_', ' '))

    /** When the card stops working: first login plus the validity chosen when the card was made. */
    val expiresAt: java.time.LocalDateTime?
        get() = runCatching { cardDuration(validity)?.takeIf { it > 0 }?.let { seconds -> firstTime?.plusSeconds(seconds) } }.getOrNull()
}

object CardCodec {
    const val SUFFIX = "@card.isp"
    private val nobind = Regex("([1-9][0-9]*)(h?)@nobind[.]com")
    fun isCard(email: String) = Regex("[1-9][0-9]*[hd]_[^@]+@card[.]isp").matches(email) || nobind.matches(email)

    fun encode(validity: String): String {
        require(Regex("[1-9][0-9]*[hd]").matches(validity) && (validity.dropLast(1).toIntOrNull() ?: 0) in 1..36500)
        return validity.removeSuffix("d") + "@nobind.com"
    }

    fun changePeriod(old:String,input:String,extend:Boolean):String {
        val v=input.trim().lowercase().let { if(it.lastOrNull()?.isDigit()==true) it+"d" else it }
        encode(v)
        require(v.dropLast(1).toInt() in 1..36500)
        if(!extend) return v
        val hours=(requireNotNull(cardDuration(old))+requireNotNull(cardDuration(v)))/3600
        val result=if(old.endsWith("d") && v.endsWith("d")) (hours/24).toString()+"d" else hours.toString()+"h"
        encode(result)
        return result
    }

    fun metadata(batch: String, price: String) = "<aram=" + batch + "_" + encodePrice(price) + ">"

    internal fun issuanceComment(batch:String, price:String, name:String):String {
        val id=java.security.MessageDigest.getInstance("SHA-256")
            .digest((batch+"\n"+name).toByteArray(Charsets.UTF_8)).take(16).joinToString(""){"%02x".format(it)}
        return checkedCardComment(metadata(batch,price)+" cid=$id cycle=$id")
    }

    internal fun renewalComment(card:HotspotCard):String {
        require(!hasAmbiguousMetadata(card.comment)){"Card metadata needs review"}
        val id=cardIdentity(card.comment)?.first ?: java.util.UUID.randomUUID().toString().replace("-","")
        val cycle=java.util.UUID.randomUUID().toString().replace("-","")
        val beforeMeta=card.comment.substringBefore("<aram=")
        val original=if(parseRosDateTime(beforeMeta.replace('_',' '))!=null)card.comment.removePrefix(beforeMeta) else card.comment
        val rest=original
            .replace(Regex("<aram=[^>]*>"),"")
            .split(Regex("\\s+")).filter{it.isNotBlank() && it.substringBefore("=") !in setOf("first","at","expired","cid","cycle")}.joinToString(" ")
        return checkedCardComment((metadata(card.batch,card.price)+" cid=$id cycle=$cycle "+rest).trim())
    }

    // Reserve room for the first-login timestamp and expiry marker appended by RouterOS.
    private fun checkedCardComment(comment:String):String {
        require(comment.toByteArray(Charsets.UTF_8).size<=176){"Card comment is too long for safe first-login metadata"}
        return comment
    }

    /** The price is free text in any currency, so it is written as hex to stay a valid e-mail address. */
    fun encodePrice(text: String): String =
        if (text.isBlank()) "-" else "x" + text.trim().toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }

    fun decodePrice(code: String): String {
        if (code == "-" || code.isEmpty()) return ""
        if (!code.startsWith("x") || (code.length - 1) % 2 != 0) return code
        return try {
            val hex = code.substring(1)
            String(ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }, Charsets.UTF_8)
        } catch (e: Exception) { code }
    }

    private fun westernDigits(t: String) = t.map { ch -> when (ch) { in '\u0660'..'\u0669' -> '0' + (ch - '\u0660'); in '\u06F0'..'\u06F9' -> '0' + (ch - '\u06F0'); else -> ch } }.joinToString("")

    /** The number inside a price text such as "5000 SYP" or "2.5$", or null when there is none. */
    fun priceNumber(text: String): Double? = parsePrice(text)?.amount ?: legacyPrice(text)
    private fun legacyPrice(text:String):Double?=
        Regex("[0-9]+(\\.[0-9]+)?").find(westernDigits(text).replace(",", ""))?.value?.toDoubleOrNull()

    /** What is left of a price text without its number, for example "SYP". */
    fun priceUnit(text: String): String = parsePrice(text,"¤")?.unit?.let{if(it=="¤")"" else it} ?: westernDigits(text).replace(Regex("[0-9.,]+"), "").trim()

    fun details(email: String, comment: String = ""): Triple<String, String, String> {
        nobind.matchEntire(email)?.let { m ->
            val v = m.groupValues[1] + m.groupValues[2].ifEmpty { "d" }
            val meta = comment.substringAfter("<aram=", "").substringBefore(">")
            return Triple(v, meta.substringBefore("_"), decodePrice(meta.substringAfter("_", "")))
        }
        val p = email.removeSuffix(SUFFIX).split("_")
        return Triple(p.getOrElse(0) { "" }, p.getOrElse(1) { "" }, decodePrice(p.getOrElse(2) { "" }))
    }

    fun tokens(comment: String): Map<String, String> {
        val fields = comment.split(' ').mapNotNull { t ->
            val i = t.indexOf('=')
            if (i > 0) t.substring(0,i) to t.substring(i+1) else null
        }.toMap()
        if ("at" in fields) return fields
        val date = comment.substringBefore('<').substringBefore(' ')
        return if (date.contains('_') && parseRosDateTime(date.replace('_',' ')) != null)
            fields + ("at" to date) else fields
    }
}

/** The scripts this app puts on the router. Everything between the markers belongs to the app. */
object HotspotScripts {
    const val BEGIN = "# isp-app:begin"
    const val END = "# isp-app:end"
    const val MONITOR = "isp-expiry"

    const val VERSION = "# aram-nobind-v1"
    val ON_LOGIN = """$BEGIN
$VERSION
:do {
:local u [/ip hotspot user find where name=${'$'}user]
:local e [/ip hotspot user get ${'$'}u email]
:local c [/ip hotspot user get ${'$'}u comment]
:local nb (${'$'}e ~ "^[1-9][0-9]*h?@nobind[.]com\${'$'}")
:local old (${'$'}e ~ "@card[.]isp\${'$'}")
:if ((${'$'}nb || ${'$'}old) && ([:typeof [:find ${'$'}c "first="]] = "nil")) do={
:local stamp ([/system clock get date] . "_" . [/system clock get time])
:local firstTime [:tostr [:timestamp]]
:if (${'$'}nb && (([:len ${'$'}c] = 0) || ([:pick ${'$'}c 0 1] = "<"))) do={
/ip hotspot user set ${'$'}u comment=(${'$'}stamp . ${'$'}c . " first=" . ${'$'}firstTime . " at=" . ${'$'}stamp)
}
:if (${'$'}old) do={
/ip hotspot user set ${'$'}u comment=(${'$'}c . " first=" . ${'$'}firstTime . " at=" . ${'$'}stamp)
}
}
} on-error={ :log warning "ARAM-TEK: could not register first login" }
$END"""

    val MONITOR_SOURCE = """$VERSION
:local now [:timestamp]
:foreach u in=[/ip hotspot user find where comment~"first=" and disabled=no] do={
:do {
:local c [/ip hotspot user get ${'$'}u comment]
:local em [/ip hotspot user get ${'$'}u email]
:local vs ""
:if (${'$'}em ~ "^[1-9][0-9]*h?@nobind[.]com\${'$'}") do={
:set vs [:pick ${'$'}em 0 [:find ${'$'}em "@"]]
:if ([:pick ${'$'}vs ([:len ${'$'}vs] - 1) [:len ${'$'}vs]] != "h") do={ :set vs (${'$'}vs . "d") }
}
:if (${'$'}em ~ "^[1-9][0-9]*[hd]_.*@card[.]isp\${'$'}") do={ :set vs [:pick ${'$'}em 0 [:find ${'$'}em "_"]] }
:if ([:len ${'$'}vs] > 0) do={
:local f [:find ${'$'}c "first="]
:local fs [:pick ${'$'}c (${'$'}f + 6) [:len ${'$'}c]]
:local stopAt [:find ${'$'}fs " "]
:if ([:typeof ${'$'}stopAt] != "nil") do={ :set fs [:pick ${'$'}fs 0 ${'$'}stopAt] }
:local started [:totime ${'$'}fs]
:local duration [:totime ${'$'}vs]
:if (([:typeof ${'$'}started] = "time") && ([:typeof ${'$'}duration] = "time") && ((${'$'}now - ${'$'}started) >= ${'$'}duration)) do={
:local cardName [/ip hotspot user get ${'$'}u name]
/ip hotspot user set ${'$'}u disabled=yes comment=(${'$'}c . " expired=1")
:foreach a in=[/ip hotspot active find where user=${'$'}cardName] do={ /ip hotspot active remove ${'$'}a }
}
}
} on-error={ :log warning "ARAM-TEK: expiry check failed" }
}"""

    /**
     * Test that runs on the router. Its answers go to the log and also to the comment of the test script itself,
     * so they can still be read when the router does not keep script messages in its log.
     */
    fun selfTest(token: String, scriptName: String = "isp-selftest"): String = """:local out ""
:do { :local t [:timestamp]; :local s [:tostr ${'$'}t]; :local b [:totime ${'$'}s]; :local a ("ts=" . ${'$'}s . " diff=" . (${'$'}t - ${'$'}b)); :set out (${'$'}out . ${'$'}a . "|"); :log info ("isp-test:$token:" . ${'$'}a) } on-error={ :set out (${'$'}out . "ts-fail|"); :log info "isp-test:$token:ts-fail" }
:do { :if ([:totime "1d"] > [:totime "12h"]) do={ :set out (${'$'}out . "cmp-ok|"); :log info "isp-test:$token:cmp-ok" } else={ :set out (${'$'}out . "cmp-fail|"); :log info "isp-test:$token:cmp-fail" } } on-error={ :set out (${'$'}out . "cmp-fail|"); :log info "isp-test:$token:cmp-fail" }
:do { :local c "card v=1d first=1w1d11:28:19 at=x"; :local a ("find=" . [:find ${'$'}c " first="]); :set out (${'$'}out . ${'$'}a . "|"); :log info ("isp-test:$token:" . ${'$'}a) } on-error={ :set out (${'$'}out . "find-fail|"); :log info "isp-test:$token:find-fail" }
:do { /system script set [find where name="$scriptName"] comment=("isp-test:$token:" . ${'$'}out) } on-error={}"""

    /** The login script without the part that belongs to this app. */
    private fun normalized(source:String)=source.replace("\r\n","\n").trim()
    fun hasOurs(onLogin:String):Boolean {
        val source=normalized(onLogin)
        return source.lines().count{it.trim()==BEGIN}==1 && source.lines().count{it.trim()==END}==1 &&
            source.contains(ON_LOGIN) && !source.replace(ON_LOGIN,"").contains(BEGIN) && !source.replace(ON_LOGIN,"").contains(END)
    }

    fun strip(onLogin: String): String {
        val source=normalized(onLogin)
        if(BEGIN !in source && END !in source)return source
        require(hasOurs(source)){"Modified or incomplete managed login script; review it on the router"}
        return source.replace(ON_LOGIN,"").trim()
    }

    /** The login script with this app's part added, or replaced when it is already there. */
    fun withOurs(onLogin: String): String {
        val rest = strip(onLogin)
        return if (rest.isBlank()) ON_LOGIN else rest + "\n" + ON_LOGIN
    }
}

internal fun remainingDraftCodes(codes:List<Pair<String,String>>,taken:Set<String>,
    live:List<HotspotCard>,batch:String,profile:String,expectation:CardExpectation?=null):List<Pair<String,String>>? {
    val matches=live.groupBy{it.name}
    val pending=mutableListOf<Pair<String,String>>()
    for(code in codes){
        val (name,pass)=code
        if(name !in taken){pending.add(code);continue}
        val card=matches[name]?.singleOrNull() ?: return null
        if(card.batch!=batch || card.profile!=profile || card.password!=pass ||
            card.disabled || card.state!=CardState.NEW || (expectation!=null && !expectation.matches(card,name,pass)))return null
    }
    return pending
}


// RouterOS emits either duration units or clock text. Do not silently treat bad input as zero.
internal fun cardDuration(text:String):Long? {
    val value=text.trim()
    if(value.isEmpty() || value=="0")return 0
    val m=Regex("(?:(\\d+)w)?(?:(\\d+)d)?(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+)s)?").matchEntire(value)
    val clock=Regex("(?:(\\d+)w)?(?:(\\d+)d)?(\\d+):([0-5]\\d):([0-5]\\d)").matchEntire(value)
    val parts=(m ?: clock)?.groupValues?.drop(1) ?: return null
    if(parts.all{it.isEmpty()})return null
    return runCatching {
        parts.zip(listOf(604800L,86400L,3600L,60L,1L)).fold(0L){total,(part,multiplier)->
            Math.addExact(total,Math.multiplyExact(if(part.isEmpty())0L else part.toLong(),multiplier))
        }
    }.getOrNull()
}

private val cardIdPattern=Regex("[a-f0-9]{32}")
internal fun cardIdentity(comment:String):Pair<String,String>? {
    val t=CardCodec.tokens(comment)
    val id=t["cid"] ?: return null
    val cycle=t["cycle"] ?: return null
    return (id to cycle).takeIf{ cardIdPattern.matches(id) && cardIdPattern.matches(cycle) && !hasAmbiguousMetadata(comment) }
}

internal fun hasAmbiguousMetadata(comment:String):Boolean {
    val keys=comment.split(Regex("\\s+")).map{it.substringBefore("=")}
    if(listOf("first","at","expired","cid","cycle").any{key->keys.count{it==key}>1})return true
    val metadata=Regex("<aram=").findAll(comment).count()
    if(metadata>1 || metadata==1 && !Regex("<aram=[^<>]*>").containsMatchIn(comment))return true
    val t=CardCodec.tokens(comment)
    if("cid" in t || "cycle" in t)
        return !cardIdPattern.matches(t["cid"].orEmpty()) || !cardIdPattern.matches(t["cycle"].orEmpty())
    return false
}

internal data class CardExpectation(val batch:String,val profile:String,val validity:String,val price:String,
    val uptime:String,val bytes:String) {
    fun matches(card:HotspotCard,name:String,password:String):Boolean =
        card.id.matches(Regex("[*][a-fA-F0-9]+")) && card.passwordReadable &&
            card.name==name && card.password==password && card.profile==profile && card.batch==batch &&
            card.validity==validity && card.email==CardCodec.encode(validity) &&
            card.price==price && !card.disabled && card.state==CardState.NEW &&
            card.comment==CardCodec.issuanceComment(batch,price,name) &&
            cardDuration(card.limitUptime)!=null && cardDuration(card.limitUptime)==cardDuration(uptime) &&
            (card.limitBytes.ifBlank{"0"}.toLongOrNull()?.takeIf{it>=0})==bytes.ifBlank{"0"}.toLongOrNull()
}
