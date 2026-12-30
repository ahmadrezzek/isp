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

/** Fixed addresses (networks or host names) the app keeps in a firewall address list. [comments] tag the entries it may remove. */
class AddonAddresses(val list: String, val entries: List<String>, val comments: Set<String>)

class AddonSpec(
    val id: String,
    val dns: AddonDns? = null,
    val queue: AddonQueue? = null,
    val mangle: List<AddonRule> = emptyList(),
    val filter: List<AddonRule> = emptyList(),
    /** Needs the router to answer the customers' DNS itself (see [Addons.dnsSettings]). */
    val needsDns: Boolean = false,
    /** Another add-on that cannot be on at the same time. */
    val conflict: String? = null,
    val addresses: AddonAddresses? = null,
    /** Rules and names an earlier version of this add-on made: still recognised, and removed. */
    val retired: List<AddonRule> = emptyList(),
    val retiredDns: AddonDns? = null
) {
    /** How many things this add-on puts on the router (domains, rules and the queue), used for the on / partly / off state. */
    val itemCount: Int get() = (dns?.domains?.size ?: 0) + mangle.size + filter.size + (addresses?.entries?.size ?: 0) + (if (queue != null) 1 else 0)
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
    val ttlInterfaces: List<String>,
    /** Hotspot card profiles with a speed limit whose customers' queues are put at the top of the queue list (above the exemption queues). */
    val profilesFirst: List<String> = emptyList(),
    /** address list name -> the fixed entries in it */
    val addresses: Map<String, Set<String>> = emptyMap()
)

object Addons {
    const val WHATSAPP = "whatsapp"
    const val PUBG = "pubg"
    const val SPEED_FREE = "speed-free"
    const val SPEED_BLOCK = "speed-block"
    const val PORN = "porn"
    const val TTL = "hotspot-ttl"
    const val TELEGRAM = "telegram"
    const val FREEFIRE = "freefire"
    const val SHAMCASH = "shamcash"
    const val TELEGRAM_LIST = "Telegram IPs"
    const val SHAMCASH_LIST = "ShamCash IPs"

    const val DNS_TCP = "ARAM-TEK - Force DNS TCP"
    const val DNS_UDP = "ARAM-TEK - Force DNS UDP"
    const val TTL_COMMENT = "ARAM-TEK - Prevent Hotspot Sharing"
    const val FALLBACK_DNS_SERVERS = "8.8.8.8,8.8.4.4"

    val ids = listOf(WHATSAPP, PUBG, FREEFIRE, TELEGRAM, SHAMCASH, SPEED_FREE, SPEED_BLOCK, PORN)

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

    /** Telegram's own published networks (core.telegram.org/resources/cidr.txt). */
    private val telegramNetworks = listOf(
        "91.105.192.0/23", "91.108.4.0/22", "91.108.8.0/22", "91.108.12.0/22", "91.108.16.0/22",
        "91.108.20.0/22", "91.108.56.0/22", "149.154.160.0/20", "185.76.151.0/24"
    )

    private val shamCashHosts = listOf("", "www.", "api.", "api-02.", "api-03.", "bank.", "payment.").map { it + "shamcash.sy" }

    private fun byList(id: String, name: String, list: String, entries: List<String>, extraComment: String? = null) = AddonSpec(
        id,
        queue = AddonQueue(name, name),
        addresses = AddonAddresses(list, entries, setOfNotNull("ARAM-TEK - $name Speed Bypass", extraComment)),
        mangle = listOf(
            mark("FREE: $name download", name, "src-address-list" to list),
            mark("FREE: $name upload", name, "dst-address-list" to list)
        )
    )

    private val speedTestDomains = listOf(
        "netflix.com", "netflix.net", "nflxvideo.net", "nflxext.com", "nflximg.net",
        "nflximg.com", "nflxso.net", "netflix.ca", "nflxsearch.net",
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
    ) + (0..10).map { "netflixdnstest$it.com" }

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
            WHATSAPP,
            queue = AddonQueue("Whatsapp", "WhatsApp"),
            mangle = listOf(
                mark("FREE: WhatsApp TCP ports", "WhatsApp", "protocol" to "tcp", "port" to "4244,5222-5228,5242,50318,59234"),
                mark("FREE: WhatsApp UDP ports", "WhatsApp", "protocol" to "udp", "port" to "3478-3497,34784,45395,50318,59234")
            ),
            retired = listOf(
                mark("FREE: Whatsapp download", "WhatsApp", "src-address-list" to WA_LIST),
                mark("FREE: Whatsapp upload", "WhatsApp", "dst-address-list" to WA_LIST),
                mark("FREE: WhatsApp TCP ports", "WhatsApp", "protocol" to "tcp", "port" to "4244,5222,5223,5228"),
                mark("FREE: WhatsApp UDP ports", "WhatsApp", "protocol" to "udp", "port" to "3478,45395,50318,59234")
            ),
            retiredDns = AddonDns(WA_LIST, whatsappDomains)
        ),
        AddonSpec(
            PUBG,
            queue = AddonQueue("Game", "Game"),
            mangle = listOf(
                mark("FREE: PUBG UDP ports", "Game", "protocol" to "udp", "port" to "7086-7995,8011,9030,10000-10100,10491,10612,11140,11455,12070-12460,13748,13894,13972,17000,17500,20000-20002,41182-41192"),
                mark("FREE: PUBG TCP ports", "Game", "protocol" to "tcp", "port" to "8011,8085,8086,9030,10012,13004,14000,15692,17000,17500,18081,20000-20002,20371")
            ),
            retired = listOf(
                mark("FREE: PUBG download", "Game", "src-address-list" to PUBG_LIST),
                mark("FREE: PUBG upload", "Game", "dst-address-list" to PUBG_LIST),
                mark("FREE: PUBG UDP ports", "Game", "protocol" to "udp", "port" to "10000-10100,17500,20000-20002,11140,17000"),
                mark("FREE: PUBG TCP ports", "Game", "protocol" to "tcp", "port" to "8011,8085,8086,9030,10012,17500,15692,20371")
            ),
            retiredDns = AddonDns(PUBG_LIST, pubgDomains)
        ),
        AddonSpec(
            FREEFIRE,
            queue = AddonQueue("FreeFire", "FreeFire"),
            mangle = listOf(
                mark("FREE: FreeFire TCP ports", "FreeFire", "protocol" to "tcp", "port" to "6006,6674,7006,7889,8001-8012,9006,10000-10012,11000-11019,12008,13006,39003,39006,39698,39779,39800"),
                mark("FREE: FreeFire UDP ports", "FreeFire", "protocol" to "udp", "port" to "6006,6008,7008,8008,9008,10000-10013,10100,11000-11019,12008,13008")
            )
        ),
        byList(TELEGRAM, "Telegram", TELEGRAM_LIST, telegramNetworks),
        byList(SHAMCASH, "ShamCash", SHAMCASH_LIST, shamCashHosts, "SHAM-CASH"),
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

    fun forceDnsRule(protocol: String): List<Pair<String, String>> {
        require(protocol in setOf("udp", "tcp"))
        return listOf("chain" to "dstnat", "action" to "redirect", "protocol" to protocol,
            "dst-port" to "53", "to-ports" to "53", "src-address-list" to "ARAMTEK-DNS-CLIENTS")
    }

    fun gatewayInterface(immediate: String, gateway: String): String? {
        for (value in listOf(immediate, gateway)) {
            val v = value.trim()
            if (v.isEmpty() || v.contains(',')) continue
            val name = v.substringAfterLast('%').trim()
            if (name.isNotEmpty() && !name.contains('@') && !name.contains(':') &&
                !name.startsWith("!") && !TempOpen.isIp(name)) return name
        }
        return null
    }

    fun limitedCard(rate: String): Boolean {
        val main = rate.trim().substringBefore(' ')
        return main.split('/').any { value -> value.any { it in '1'..'9' } }
    }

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
        val addressFound = spec.addresses?.let { a -> a.entries.count { it in snap.addresses[a.list].orEmpty() } } ?: 0
        return if (ownFound + dnsFound + addressFound >= spec.itemCount) AddonState.ON else AddonState.PARTIAL
    }

    fun states(snap: AddonSnapshot): Map<String, AddonState> = ids.associateWith { state(specs.getValue(it), snap) }

    /** The address lists that stay on the router because another add-on that uses them is on or half made. */
    fun keepLists(id: String, states: Map<String, AddonState>): Set<String> {
        val mine = specs.getValue(id).dns?.list ?: return emptySet()
        return ids.filter { it != id && states[it] != AddonState.OFF && specs.getValue(it).dns?.list == mine }
            .map { mine }.toSet()
    }
}
