package com.ispmanager.app.data

/**
 * The add-ons: extra rules the app puts on the router, each one switched on and off on its own.
 *
 * Everything an add-on makes is found again later by its comment (or its queue name), so the app can show
 * whether it is on, finish a half-made one, and remove it without touching anything else on the router.
 * The comments and names are the ones the owner already uses on his own routers, so rules he made by hand are recognised too.
 */

/** One firewall rule: the comment is its tag, the fields are what the router stores. */
class AddonRule(val comment: String, val fields: List<Pair<String, String>>)

/** Names the router must resolve itself, so their addresses end up in an address list the rules can match. */
class AddonDns(val list: String, val domains: List<String>)

/** A simple queue that matches one packet mark and has no target, with a 1G limit (so it never slows the traffic). */
class AddonQueue(val name: String, val mark: String)

class AddonSpec(
    val id: String,
    val dns: AddonDns? = null,
    val queue: AddonQueue? = null,
    val mangle: List<AddonRule> = emptyList(),
    val filter: List<AddonRule> = emptyList(),
    /** Needs the router to answer the customers' DNS itself (see [Addons.dnsSettings]). */
    val needsDns: Boolean = false,
    /** Another add-on that cannot be on at the same time. */
    val conflict: String? = null
) {
    /** How many things this add-on puts on the router (domains, rules and the queue), used for the on / partly / off state. */
    val itemCount: Int get() = (dns?.domains?.size ?: 0) + mangle.size + filter.size + (if (queue != null) 1 else 0)
}

enum class AddonState { OFF, PARTIAL, ON }

/** What the router has now, read in a few requests. */
class AddonSnapshot(
    /** address list name -> the domain names that are in it */
    val dns: Map<String, Set<String>>,
    val mangleComments: Set<String>,
    val filterComments: Set<String>,
    /** queue name -> its packet marks */
    val queues: Map<String, String>,
    val natComments: Set<String>,
    /** The interfaces the hotspot-sharing rule covers. */
    val ttlInterfaces: List<String>
)

object Addons {
    const val WHATSAPP = "whatsapp"
    const val PUBG = "pubg"
    const val SPEED_FREE = "speed-free"
    const val SPEED_BLOCK = "speed-block"
    const val PORN = "porn"
    const val TTL = "hotspot-ttl"

    const val DNS_TCP = "Force DNS to local router (TCP)"
    const val DNS_UDP = "Force DNS to local router (UDP)"
    const val TTL_COMMENT = "BLOCK: Hotspot sharing (TTL)"
    const val FALLBACK_DNS_SERVERS = "8.8.8.8,8.8.4.4"

    val ids = listOf(WHATSAPP, PUBG, SPEED_FREE, SPEED_BLOCK, PORN)

    private fun mark(comment: String, mark: String, vararg extra: Pair<String, String>) = AddonRule(
        comment,
        listOf("chain" to "forward", "action" to "mark-packet", "new-packet-mark" to mark, "passthrough" to "no") + extra
    )

    private fun drop(comment: String, list: String) = AddonRule(
        comment, listOf("chain" to "forward", "action" to "drop", "dst-address-list" to list)
    )

    private val whatsappDomains = listOf(
        "whatsapp.com", "whatsapp.net", "wa.me", "wl.co", "whatsapp.cc", "whatsappbrand.com",
        "whatsapp-plus.me", "whatsapp.org", "whatsapp-plus.info", "whatsapp-plus.net", "whatsapp.tv", "whatsapp.info"
    )

    private val pubgDomains = listOf(
        "pubgmobile.com", "igamecj.com", "proximabeta.net", "gpubgm.com", "pubg.com", "krafton.com", "gcloud.qq.com"
    )

    private val speedTestDomains = listOf(
        "c.speedtest.net", "speedtest.turk.net", "st-atakoy-1.turksatkablo.com.tr", "speedtest.euronet.net.tr",
        "ookla.premierdc.com.tr", "speedtest.kapteyan.com.tr", "speedtest1.atlantisnet.com.tr", "spt-ist.edgeuno.com",
        "diy1speedtest.turktelekom.com", "speedtest-34-1g.mustafasevinc.com.tr", "mars-speedtest.guzel.net.tr",
        "tr-ist.orfi.net.tr", "wifiman.com", "check-host.net", "cli.speedtest.net", "fast.com", "icanhazip.com",
        "ifconfig.me", "ip-adress.eu", "ipchicken.com", "ipinfo.io", "iplocation.net", "measurementlab.net",
        "mxtoolbox.com", "myipaddress.com", "ookla.com", "speed.cloudflare.com", "speedof.me", "speedtestcustom.com",
        "speedtest.googlefiber.net", "speedtest.net", "speedsmart.net", "testmy.net", "testmyspeed.com",
        "whatismyip.net", "speedtest.euronet.net", "whatismyip.org", "whatismyip.com", "whatismyipaddress.com",
        "whoer.net", "xmyip.com", "speedtest7.vodafone.com.tr", "speedtest7.vodafone.com", "yougetsignal.com",
        "ipinfodb.com", "ipaddress.my", "diy1speedtest.turktelekom.com.tr", "showmyip.com", "maxmind.com", "myip.ms",
        "browserleaks.com", "speedtest21.turk.net", "ipburger.com", "2ip.io", "iplocation.io"
    )

    /** The best-known adult sites. The owner can add more names to the same address list on the router. */
    private val pornDomains = listOf(
        "pornhub.com", "xvideos.com", "xnxx.com", "xhamster.com", "redtube.com", "youporn.com", "tube8.com",
        "spankbang.com", "brazzers.com", "chaturbate.com", "stripchat.com", "eporner.com", "beeg.com", "tnaflix.com",
        "motherless.com", "txxx.com", "hclips.com", "thumbzilla.com", "sex.com", "porn.com", "bongacams.com",
        "livejasmin.com", "cam4.com", "xhamsterlive.com", "pornhubpremium.com", "xvideos-cdn.com", "xnxx-cdn.com"
    )

    const val WA_LIST = "Whatsapp IPs"
    const val PUBG_LIST = "PUBG IPs"
    const val SPEED_LIST = "SpeedTest IPs"
    const val PORN_LIST = "Porn Sites"

    val specs: Map<String, AddonSpec> = listOf(
        AddonSpec(
            WHATSAPP, needsDns = true,
            dns = AddonDns(WA_LIST, whatsappDomains),
            queue = AddonQueue("Whatsapp", "WhatsApp"),
            mangle = listOf(
                mark("FREE: Whatsapp download", "WhatsApp", "src-address-list" to WA_LIST),
                mark("FREE: Whatsapp upload", "WhatsApp", "dst-address-list" to WA_LIST),
                mark("FREE: WhatsApp TCP ports", "WhatsApp", "protocol" to "tcp", "port" to "4244,5222,5223,5228"),
                mark("FREE: WhatsApp UDP ports", "WhatsApp", "protocol" to "udp", "port" to "3478,45395,50318,59234")
            )
        ),
        AddonSpec(
            PUBG, needsDns = true,
            dns = AddonDns(PUBG_LIST, pubgDomains),
            queue = AddonQueue("Game", "Game"),
            mangle = listOf(
                mark("FREE: PUBG download", "Game", "src-address-list" to PUBG_LIST),
                mark("FREE: PUBG upload", "Game", "dst-address-list" to PUBG_LIST),
                mark("FREE: PUBG UDP ports", "Game", "protocol" to "udp", "port" to "10000-10100,17500,20000-20002,11140,17000"),
                mark("FREE: PUBG TCP ports", "Game", "protocol" to "tcp", "port" to "8011,8085,8086,9030,10012,17500,15692,20371")
            )
        ),
        AddonSpec(
            SPEED_FREE, needsDns = true, conflict = SPEED_BLOCK,
            dns = AddonDns(SPEED_LIST, speedTestDomains),
            queue = AddonQueue("Speedtest", "Speedtest"),
            mangle = listOf(
                // The double space in the first comment is how the owner wrote it on his routers.
                mark("FREE: SpeedTest  download", "Speedtest", "src-address-list" to SPEED_LIST),
                mark("FREE: SpeedTest upload", "Speedtest", "dst-address-list" to SPEED_LIST)
            )
        ),
        AddonSpec(
            SPEED_BLOCK, needsDns = true, conflict = SPEED_FREE,
            dns = AddonDns(SPEED_LIST, speedTestDomains),
            filter = listOf(drop("BLOCK: SpeedTest", SPEED_LIST))
        ),
        AddonSpec(
            PORN, needsDns = true,
            dns = AddonDns(PORN_LIST, pornDomains),
            filter = listOf(drop("BLOCK: Porn sites", PORN_LIST))
        )
    ).associateBy { it.id }

    /** The settings the router needs so it answers the customers' DNS itself and fills the address lists. */
    val dnsSettings = listOf(
        "address-list-extra-time" to "1d",
        "allow-remote-requests" to "yes",
        "cache-max-ttl" to "1d"
    )
    const val CACHE_SIZE_KIB = 10000L
    const val MAX_QUERIES = 1000L

    /** The rule that sends every customer's DNS question to the router itself. [wan] is how the traffic from the internet is left out. */
    fun forceDnsRule(protocol: String, wan: Pair<String, String>): List<Pair<String, String>> = listOf(
        "chain" to "dstnat", "action" to "redirect", "protocol" to protocol, "dst-port" to "53", wan
    )

    /**
     * On, partly set up, or off. The DNS names do not count by themselves: the speed-test exemption and the speed-test
     * block share one list, so names left by one of them must not make the other look half made.
     */
    fun state(spec: AddonSpec, snap: AddonSnapshot): AddonState {
        val ownFound = spec.mangle.count { it.comment in snap.mangleComments } +
            spec.filter.count { it.comment in snap.filterComments } +
            (if (spec.queue != null && snap.queues[spec.queue.name]?.split(',')?.contains(spec.queue.mark) == true) 1 else 0)
        if (ownFound == 0) return AddonState.OFF
        val dnsFound = spec.dns?.let { d -> d.domains.count { it in snap.dns[d.list].orEmpty() } } ?: 0
        return if (ownFound + dnsFound >= spec.itemCount) AddonState.ON else AddonState.PARTIAL
    }

    fun states(snap: AddonSnapshot): Map<String, AddonState> = ids.associateWith { state(specs.getValue(it), snap) }

    /** The address lists that stay on the router because another add-on that uses them is on or half made. */
    fun keepLists(id: String, states: Map<String, AddonState>): Set<String> {
        val mine = specs.getValue(id).dns?.list ?: return emptySet()
        return ids.filter { it != id && states[it] != AddonState.OFF && specs.getValue(it).dns?.list == mine }
            .map { mine }.toSet()
    }

    // ---- scripts: the domain lists are the only bulk part, so they go to the router as one small script ---------------

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")

    /** Adds the names that are missing. Names already there are left alone, and one failure does not stop the rest. */
    fun dnsAddScript(dns: AddonDns): String {
        val names = dns.domains.joinToString(";") { "\"" + esc(it) + "\"" }
        val l = esc(dns.list)
        return ":foreach d in={$names} do={\n" +
            "  :do {\n" +
            "    :if ([:len [/ip dns static find where name=\$d and address-list=\"$l\"]] = 0) do={\n" +
            "      /ip dns static add name=\$d type=FWD match-subdomain=yes address-list=\"$l\" comment=\"$l\"\n" +
            "    }\n" +
            "  } on-error={}\n" +
            "}\n"
    }

    /** Removes every name that carries the list's comment. */
    fun dnsRemoveScript(list: String): String {
        val l = esc(list)
        return ":do { /ip dns static remove [/ip dns static find where comment=\"$l\"] } on-error={}\n"
    }

    const val SCRIPT_NAME = "aramtek-addon"
    const val SCRIPT_POLICY = "read,write,policy,test"
}
