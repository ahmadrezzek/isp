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
    val hasOurScript: Boolean get() = HotspotScripts.BEGIN in onLogin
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

/** A card is a hotspot user whose email field starts with "card": the details are there (validity, batch, price). The comment keeps only the first login time. Printed on paper, it is the login the customer types. */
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
    val uptime: String
) {
    val state: CardState
        get() = when {
            expired -> CardState.EXPIRED
            firstAt.isNotBlank() -> CardState.USED
            else -> CardState.NEW
        }

    val firstTime: java.time.LocalDateTime? get() = parseRosDateTime(firstAt.replace('_', ' '))

    /** When the card stops working: first login plus the validity chosen when the card was made. */
    val expiresAt: java.time.LocalDateTime?
        get() = firstTime?.plusSeconds(rosSeconds(validity))
}

object CardCodec {
    /** The router only accepts a real e-mail address in that field, so the card details are written as one: validity_batch_price@card.isp. */
    const val SUFFIX = "@card.isp"

    fun isCard(email: String) = email.endsWith(SUFFIX)

    fun encode(validity: String, batch: String, price: String): String =
        validity + "_" + batch + "_" + price.ifBlank { "-" } + SUFFIX

    /** Validity, batch and price of a card, read back from its e-mail field. */
    fun details(email: String): Triple<String, String, String> {
        val p = email.removeSuffix(SUFFIX).split("_")
        return Triple(p.getOrElse(0) { "" }, p.getOrElse(1) { "" }, p.getOrElse(2) { "" }.let { if (it == "-") "" else it })
    }

    fun tokens(comment: String): Map<String, String> =
        comment.split(' ').mapNotNull { t -> val i = t.indexOf('='); if (i > 0) t.substring(0, i) to t.substring(i + 1) else null }.toMap()
}

/** The scripts this app puts on the router. Everything between the markers belongs to the app. */
object HotspotScripts {
    const val BEGIN = "# isp-app:begin"
    const val END = "# isp-app:end"
    const val MONITOR = "isp-expiry"

    /** Runs when a card logs in. The first time, it writes the moment of the login into the card's comment. */
    val ON_LOGIN = """$BEGIN
:do {
:local u [/ip hotspot user find where name=${'$'}user]
:local e [/ip hotspot user get ${'$'}u email]
:local c [/ip hotspot user get ${'$'}u comment]
:if ([:typeof [:find ${'$'}e "@card.isp"]] != "nil" && [:typeof [:find ${'$'}c "first="]] = "nil") do={
/ip hotspot user set ${'$'}u comment=(${'$'}c . "first=" . [:tostr [:timestamp]] . " at=" . [/system clock get date] . "_" . [/system clock get time])
}
} on-error={}
$END"""

    /** Runs every minute: cards whose time since the first login passed their validity are disabled and kicked out. */
    val MONITOR_SOURCE = """:local now [:timestamp]
:foreach u in=[/ip hotspot user find where email~"@card.isp" and comment~"first=" and disabled=no] do={
:do {
:local c [/ip hotspot user get ${'$'}u comment]
:local em [/ip hotspot user get ${'$'}u email]
:if ([:typeof [:find ${'$'}c "expired"]] = "nil") do={
:local p [:find ${'$'}em "_"]
:local f [:find ${'$'}c "first="]
:if ([:typeof ${'$'}p] != "nil" && [:typeof ${'$'}f] != "nil") do={
:local vs [:pick ${'$'}em 0 ${'$'}p]
:local e
:local fs [:pick ${'$'}c (${'$'}f + 6) [:len ${'$'}c]]
:set e [:find ${'$'}fs " "]
:if ([:typeof ${'$'}e] != "nil") do={ :set fs [:pick ${'$'}fs 0 ${'$'}e] }
:if ((${'$'}now - [:totime ${'$'}fs]) >= [:totime ${'$'}vs]) do={
:local name [/ip hotspot user get ${'$'}u name]
/ip hotspot user set ${'$'}u disabled=yes comment=(${'$'}c . " expired=1")
:foreach a in=[/ip hotspot active find where user=${'$'}name] do={ /ip hotspot active remove ${'$'}a }
}
}
}
} on-error={}
}"""

    /** Test that runs on the router and writes its answers to the log, so the app can read what the router supports. */
    fun selfTest(token: String): String = """:do { :local t [:timestamp]; :local s [:tostr ${'$'}t]; :local b [:totime ${'$'}s]; :log info ("isp-test:$token:ts=" . ${'$'}s . " diff=" . (${'$'}t - ${'$'}b)) } on-error={ :log info "isp-test:$token:ts-fail" }
:do { :if ([:totime "1d"] > [:totime "12h"]) do={ :log info "isp-test:$token:cmp-ok" } else={ :log info "isp-test:$token:cmp-fail" } } on-error={ :log info "isp-test:$token:cmp-fail" }
:do { :local c "card v=1d first=1w1d11:28:19 at=x"; :log info ("isp-test:$token:find=" . [:find ${'$'}c " first="]) } on-error={ :log info "isp-test:$token:find-fail" }"""

    /** The login script without the part that belongs to this app. */
    fun strip(onLogin: String): String =
        Regex("$BEGIN[\\s\\S]*?$END\\n?").replace(onLogin, "").trim()

    /** The login script with this app's part added, or replaced when it is already there. */
    fun withOurs(onLogin: String): String {
        val rest = strip(onLogin)
        return if (rest.isBlank()) ON_LOGIN else rest + "\n" + ON_LOGIN
    }
}
