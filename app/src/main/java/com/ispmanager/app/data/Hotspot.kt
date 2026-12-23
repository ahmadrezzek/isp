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
    val hasOurScript: Boolean get() = HotspotScripts.VERSION in onLogin && HotspotScripts.END in onLogin
    /** True when the profile already runs some other login script. */
    val hasOtherScript: Boolean get() = HotspotScripts.strip(onLogin).isNotBlank()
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
    /** Original printed price, including its currency if provided. */
    val price: String,
    /** First login as the router wrote it (clock text), or empty while the card is unused. */
    val firstAt: String,
    val expired: Boolean,
    val uptime: String,
    val credentialsKnown: Boolean = true
) {
    val state: CardState
        get() = when {
            expired -> CardState.EXPIRED
            firstAt.isNotBlank() || "first" in CardCodec.tokens(comment) -> CardState.USED
            else -> CardState.NEW
        }

    val firstTime: java.time.LocalDateTime? get() = parseRosDateTime(firstAt.replace('_', ' '))

    /** When the card stops working: first login plus the validity chosen when the card was made. */
    val expiresAt: java.time.LocalDateTime?
        get() = firstTime?.let { start -> CardCodec.validitySeconds(validity)?.let { start.plusSeconds(it) } }
}

/** A deletion must refer to the same still-expired disabled card, not just a RouterOS id. */
internal fun expiredCardMatches(expected:HotspotCard,live:HotspotCard):Boolean =
    expected.id.isNotBlank() && expected.expired && expected.disabled && live.expired && live.disabled &&
        expected.id==live.id && expected.name==live.name && expected.profile==live.profile &&
        expected.comment==live.comment && expected.batch==live.batch && expected.validity==live.validity &&
        expected.price==live.price && expected.firstAt==live.firstAt

object CardCodec {
    const val SUFFIX = "@card.isp"
    private val nobind = Regex("([1-9][0-9]*)(h?)@nobind[.]com")
    fun isCard(email: String) = email.endsWith(SUFFIX) || nobind.matches(email)

    fun encode(validity: String): String {
        require(Regex("[1-9][0-9]*[hd]").matches(validity))
        return validity.removeSuffix("d") + "@nobind.com"
    }

    // Keep the accepted duration bounded and reject partially parsed legacy values.
    internal fun validitySeconds(value:String):Long? {
        if(!Regex("[1-9][0-9]*[hd]").matches(value)) return null
        val n=value.dropLast(1).toLongOrNull() ?: return null
        val multiplier=if(value.endsWith("d"))86400L else 3600L
        return n.takeIf { it<=36500L*86400L/multiplier }?.times(multiplier)
    }

    fun changePeriod(old:String,input:String,extend:Boolean):String {
        val v=input.trim().lowercase().let { if(it.lastOrNull()?.isDigit()==true) it+"d" else it }
        val seconds=requireNotNull(validitySeconds(v)) { "Invalid card validity" }
        if(!extend) return v
        val total=requireNotNull(validitySeconds(old)) + seconds
        require(total<=36500L*86400L) { "Card validity exceeds the supported limit" }
        return if(old.endsWith("d") && v.endsWith("d")) (total/86400).toString()+"d" else (total/3600).toString()+"h"
    }

    fun metadata(batch: String, price: String) = "<aram=" + batch + "_" + encodePrice(price) + ">"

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

    // Keep currency punctuation (e.g. ل.س). Reject ranges, negatives and multiple amounts.
    private val pricePattern=Regex("""([^\d+\-−–—]*?)([0-9]+(?:[.,٫٬][0-9]+)*)([^\d+\-−–—]*)""")
    private val grouped=Regex("""[0-9]{1,3}(?:,[0-9]{3})+(?:\.[0-9]+)?""")
    private val decimal=Regex("""[0-9]+(?:[.,][0-9]+)?""")

    internal fun parsePrice(text:String):Pair<Double,String>? {
        val match=pricePattern.matchEntire(westernDigits(text).trim()) ?: return null
        val (left,number,right)=match.destructured
        if(left.trimEnd().let { it=="." || it.endsWith(',') || it.endsWith('٫') } || right.trimStart().startsWith(',') ||
            (left.trimStart().startsWith('(') && right.trimEnd().endsWith(')'))) return null
        val normalized=number.replace('٫','.').replace('٬',',')
        val value=when {
            grouped.matches(normalized) -> normalized.replace(",","")
            '٬' !in number && decimal.matches(normalized) -> normalized.replace(',','.')
            else -> return null
        }.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        return value to (left.trim()+" "+right.trim()).trim()
    }

    fun priceNumber(text: String): Double? = parsePrice(text)?.first
    fun priceUnit(text: String): String = parsePrice(text)?.second.orEmpty()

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
    fun strip(onLogin: String): String =
        Regex("$BEGIN[\\s\\S]*?$END\\n?").replace(onLogin, "").trim()

    /** The login script with this app's part added, or replaced when it is already there. */
    fun withOurs(onLogin: String): String {
        val rest = strip(onLogin)
        return if (rest.isBlank()) ON_LOGIN else rest + "\n" + ON_LOGIN
    }
}
