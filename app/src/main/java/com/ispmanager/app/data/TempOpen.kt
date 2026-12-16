package com.ispmanager.app.data

import java.security.SecureRandom

/** One device inside the router's network that is open to the phone's tunnel for a while. */
data class TempOpening(
    /** Short id that ties together the three router rules of this opening. */
    val token: String,
    /** The port on the router's tunnel address that leads to the device. */
    val listenPort: Int,
    val deviceIp: String,
    val devicePort: Int
)

/**
 * Temporary opening of a device (a dish, a radio) to a phone that comes in through the tunnel.
 *
 * The phone opens http(s)://<router's tunnel address>:<listenPort>. On the router, three rules make that reach the device:
 * a destination NAT from the tunnel interface, a source NAT so the device answers through the router, and a forward accept.
 * Each rule carries the comment `aramtek-temp:<token> until=<router time>`. The end time is worked out ON the router
 * from its own clock, and a small script that runs every minute removes the rules whose time has passed, so the opening
 * closes by itself even if the phone is switched off. A rule with a comment that cannot be understood is removed too:
 * when in doubt it closes.
 */
object TempOpen {
    const val PREFIX = "ARAM-TEK - Temporary Device Access: "
    const val LEGACY = "aramtek-temp:"
    val prefixes = listOf(PREFIX,LEGACY)
    const val SWEEP = "aramtek-temp-sweep"
    const val MIN_PORT = 20000
    const val MAX_PORT = 29999

    private val random = SecureRandom()

    fun newToken(): String {
        val chars = "abcdefghijkmnpqrstuvwxyz23456789"
        return buildString { repeat(6) { append(chars[random.nextInt(chars.length)]) } }
    }

    fun scriptName(token: String) = "aramtek-open-$token"

    fun isIp(s: String): Boolean {
        val m = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""").matchEntire(s.trim()) ?: return false
        return m.groupValues.drop(1).all { it.toInt() in 0..255 }
    }

    /** A random port in the range that is free according to [used], or null when every try was taken. */
    fun pickPort(used: Set<Int>): Int? {
        repeat(40) {
            val p = MIN_PORT + random.nextInt(MAX_PORT - MIN_PORT + 1)
            if (p !in used) return p
        }
        return null
    }

    /**
     * Runs every minute on the router. Removes the rules of an opening whose time has passed, or whose comment has no
     * readable time. The same pattern as the hotspot expiry monitor: the end time is stored with `:tostr` and read with `:totime`.
     */
    fun sweepSource(): String {
        fun block(path: String, prefix:String) = listOf(
            ":foreach r in=[$path find where comment~\"^$prefix\"] do={",
            ":do {",
            ":local c [$path get \$r comment]",
            ":local f [:find \$c \"until=\"]",
            ":if ([:typeof \$f] = \"nil\") do={ $path remove \$r } else={",
            ":local us [:pick \$c (\$f + 6) [:len \$c]]",
            ":if (\$now >= [:totime \$us]) do={ $path remove \$r }",
            "}",
            "} on-error={ :do { $path remove \$r } on-error={} }",
            "}",
        )
        val speed = """:foreach q in=[/queue simple find where name~"^free-[uh]-" and comment~"^ARAM-TEK - Unlimited Speed - .* until="] do={
:do {
:local note [/queue simple get ZZq comment]
:local start [:find ZZnote " until="]
:local endTime [:totime [:pick ZZnote (ZZstart + 7) [:len ZZnote]]]
:local qname [/queue simple get ZZq name]
:local who [:pick ZZqname 7 [:len ZZqname]]
:local addr [:tostr [/queue simple get ZZq target]]
:local found false
:if ([:pick ZZqname 0 7] = "free-u-") do={
:foreach a in=[/ppp active find where name=ZZwho] do={ :if (([/ppp active get ZZa address] . "/32") = ZZaddr) do={ :set found true } }
} else={
:foreach a in=[/ip hotspot active find where user=ZZwho] do={ :if (([/ip hotspot active get ZZa address] . "/32") = ZZaddr) do={ :set found true } }
}
:if ((ZZnow >= ZZendTime) || (ZZfound = false)) do={ /queue simple remove ZZq }
} on-error={ :do { /queue simple remove ZZq } on-error={} }
}""".replace("ZZ","\$")
        return (listOf(":local now [:timestamp]") + prefixes.flatMap { block("/ip firewall nat",it) + block("/ip firewall filter",it) } + speed).joinToString("\n")
    }

    /** The script that opens one device. [minutes] is turned into an end time by the router itself. */
    fun openSource(token: String, deviceIp: String, devicePort: Int, listenPort: Int, minutes: Int, phone: String, hubRouter: String): String {
        require(Regex("^[a-z0-9]{4,12}$").matches(token)) { "bad token" }
        require(isIp(deviceIp)) { "bad address" }
        require(devicePort in 1..65535 && listenPort in MIN_PORT..MAX_PORT) { "bad port" }
        require(minutes in 1..240) { "bad time" }
        require(isIp(phone) && phone.startsWith("10.99.200.") && phone.substringAfterLast('.').toInt() in 2..251)
        require(isIp(hubRouter) && hubRouter.startsWith("10.99.") && !hubRouter.startsWith("10.99.200."))
        require(devicePort == 443 || devicePort == 80)
        val net = "$phone/32"
        val tif = RouterSetup.TUNNEL_IF
        val forward = "/ip firewall filter add chain=forward action=accept in-interface=$tif src-address=$net connection-nat-state=dstnat protocol=tcp dst-address=$deviceIp dst-port=$devicePort comment=\$cm"
        return listOf(
            ":local until [:tostr ([:timestamp] + [:totime \"${minutes}m\"])]",
            ":local cm (\"$PREFIX$token until=\" . \$until)",
            ":do { $forward place-before=0 } on-error={ $forward }",
            "/ip firewall nat add chain=srcnat action=masquerade src-address=$net dst-address=$deviceIp protocol=tcp dst-port=$devicePort comment=\$cm",
            "/ip firewall nat add chain=dstnat action=dst-nat in-interface=$tif src-address=$net dst-address=$hubRouter protocol=tcp dst-port=$listenPort to-addresses=$deviceIp to-ports=$devicePort comment=\$cm",
        ).joinToString("\n")
    }
}
