package com.ispmanager.app.data

/** What the router looked like at one moment. */
data class Snapshot(
    val sectors: List<Sector>,
    val dishes: List<DishWatch>,
    /** PPP username -> (display label, sector number) */
    val subs: Map<String, Pair<String, Int?>>,
    val ports: List<Port>,
    /** Names of the PPP sessions that are connected right now (a repeated name = two sessions). */
    val activeNames: List<String> = emptyList(),
    /** False when the session list could not be read, so no conclusion may be drawn from it. */
    val activeKnown: Boolean = true,
    /** DHCP servers nobody approved, as reported by the DHCP alerts on the router. */
    val rogueDhcp: List<RogueDhcp> = emptyList(),
    /** Hotspot cards by name: (profile, state). */
    val cards: Map<String, Pair<String, CardState>> = emptyMap(),
    val cardsKnown: Boolean = false,
    val disabledUsers: Set<String> = emptySet(),
    val rogueKnown: Boolean = true
)

object Monitor {
    private suspend fun <T> optional(read:suspend ()->T):T? = try { read() }
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){null}

    suspend fun poll(api: RouterApi): Snapshot {
        val (sectors, dishes) = api.watchLists()
        val entries=api.secretComments()
        val subs = entries.associate { (user, comment) ->
            val info = CommentCodec.parse(comment)
            user to (info.name.ifBlank { user } to info.sector)
        }
        val ports = api.listPorts().filter { it.type == "ether" || it.type == "sfp" }
        val rates = optional { api.ethernetStatus(ports.filter { it.running }.map { it.name }) }.orEmpty()
        val active = optional { api.activeNames() }
        val rogue = optional { api.rogueDhcp(strict=true) }
        val cards = optional { api.cardStates() }
        return Snapshot(
            sectors, dishes, subs,
            ports.map { p -> rates[p.name]?.let { p.copy(rate = it.first, fullDuplex = it.second) } ?: p },
            active.orEmpty(), active!=null, rogue.orEmpty(), cards.orEmpty(), cards!=null,
            entries.filter{it.third}.map{it.first}.toSet(), rogue!=null
        )
    }

    /**
     * Compares two snapshots and returns what changed. One sector going down is one event,
     * not one event per subscriber behind it.
     */
    fun diff(prev: Snapshot?, cur: Snapshot, now: Long = System.currentTimeMillis()): List<AlertEvent> {
        if (prev == null) return emptyList()
        val out = mutableListOf<AlertEvent>()

        val prevSectors = prev.sectors.associateBy { it.id to it.host }
        val downNow = cur.sectors.filter { it.isDown }.map { it.num }.toSet()
        val downBefore = prev.sectors.filter { it.isDown }.map { it.num }.toSet()

        for (s in cur.sectors) {
            val before = prevSectors[s.id to s.host]?.takeIf { it.num==s.num } ?: continue
            val suffix = if (s.name.isNotBlank() && s.name != "-") " · ${s.name}" else ""
            val affected = cur.subs.values.count { it.second == s.num }.toString()
            if (s.isDown && before.isUp) {
                out += AlertEvent(now, "sector_down", listOf(s.num.toString(), suffix, affected, s.host))
            } else if (s.isUp && before.isDown) {
                out += AlertEvent(now, "sector_up", listOf(s.num.toString(), suffix, affected, s.host))
            }
        }

        val prevDishes = prev.dishes.associateBy { it.id to it.host }
        for (d in cur.dishes) {
            val before = prevDishes[d.id to d.host]?.takeIf { it.user==d.user } ?: continue
            val (label, sector) = cur.subs[d.user] ?: (d.user to null)
            if (d.isDown && before.isUp) {
                // Hidden when the whole sector is down: that is already one alert.
                if (sector == null || sector !in downNow) {
                    out += AlertEvent(now, "dish_down", listOf(label, d.host))
                }
            } else if (d.isUp && before.isDown) {
                if (sector == null || sector !in downBefore) {
                    out += AlertEvent(now, "dish_up", listOf(label, d.host))
                }
            }
        }

        val prevPorts = prev.ports.associateBy { it.name }
        for (p in cur.ports) {
            val before = prevPorts[p.name] ?: continue
            if (p.disabled || before.disabled) continue
            if (!p.running && before.running) {
                out += AlertEvent(now, "port_down", listOf(p.name, p.comment))
            } else if (p.running && !before.running) {
                out += AlertEvent(now, "port_up", listOf(p.name, p.rate))
            } else if (p.running && before.rate.isNotBlank() && p.rate.isNotBlank() && p.rate != before.rate &&
                speedValue(p.rate) > 0 && speedValue(p.rate) < speedValue(before.rate)
            ) {
                out += AlertEvent(now, "port_rate", listOf(p.name, before.rate, p.rate))
            }
        }

        // Many subscribers gone at once usually means a general fault, not one customer's problem.
        if (prev.activeKnown && cur.activeKnown && out.none { it.kind == "sector_down" }) {
            // Compare unique, still-configured subscribers. Intentional disabling/deletion
            // and duplicate sessions are not evidence of a general connectivity fault.
            val comparable=prev.subs.keys.intersect(cur.subs.keys)-prev.disabledUsers-cur.disabledUsers
            val before=prev.activeNames.toSet().intersect(comparable).size
            val current=cur.activeNames.toSet().intersect(comparable).size
            val dropped=before-current
            if (before>=8 && dropped>=maxOf(8, (before.toLong()*15+99).div(100).toInt())) {
                out += AlertEvent(now, "mass_drop", listOf(dropped.toString(),current.toString(),before.toString()))
            }
        }

        if(prev.rogueKnown && cur.rogueKnown){
            val knownRogue=prev.rogueDhcp.map { it.iface to it.mac }.toSet()
            for(r in cur.rogueDhcp.distinctBy { it.iface to it.mac })
                if((r.iface to r.mac) !in knownRogue) out += AlertEvent(now,"rogue_dhcp",listOf(r.mac,r.iface,r.port))
        }

        if (prev.cardsKnown && cur.cardsKnown) {
            for ((name, now2) in cur.cards) {
                val before = prev.cards[name]?.second ?: continue
                if (before == CardState.NEW && now2.second == CardState.USED) {
                    out += AlertEvent(now, "card_used", listOf(name, now2.first))
                } else if (before != CardState.EXPIRED && now2.second == CardState.EXPIRED) {
                    out += AlertEvent(now, "card_expired", listOf(name, now2.first))
                }
            }
        }

        if (!prev.activeKnown || !cur.activeKnown) return out
        val dupBefore = prev.activeNames.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        val dupNow = cur.activeNames.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        for (u in (dupNow - dupBefore).filter { it in cur.subs && it !in cur.disabledUsers }) {
            out += AlertEvent(now, "dup_session", listOf(cur.subs[u]?.first ?: u))
        }
        return out
    }

    /** "1Gbps" -> 1000, "100Mbps" -> 100, "10Gbps" -> 10000 (in Mbps). */
    fun speedValue(rate: String): Int {
        val match=Regex("""^([0-9]+(?:\.[0-9]+)?)\s*(G|M|K)?(?:bps|bit/s|b/s)$""",RegexOption.IGNORE_CASE)
            .matchEntire(rate.trim()) ?: return 0
        val n=match.groupValues[1].toDoubleOrNull()?.takeIf{it.isFinite()} ?: return 0
        return (n*when(match.groupValues[2].uppercase()){
            "G"->1000.0; "M"->1.0; "K"->0.001; else->0.000001
        }).toInt()
    }
}
