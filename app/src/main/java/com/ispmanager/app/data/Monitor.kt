package com.ispmanager.app.data

/** What the router looked like at one moment. */
data class Snapshot(
    val sectors: List<Sector>,
    val dishes: List<DishWatch>,
    /** PPP username -> (display label, sector number) */
    val subs: Map<String, Pair<String, Int?>>,
    val ports: List<Port>
)

object Monitor {
    suspend fun poll(api: RouterApi): Snapshot {
        val (sectors, dishes) = api.watchLists()
        val subs = api.secretComments().associate { (user, comment) ->
            val info = CommentCodec.parse(comment)
            user to (info.name.ifBlank { user } to info.sector)
        }
        val ports = api.listPorts().filter { it.type == "ether" || it.type == "sfp" }
        val rates = try {
            api.ethernetStatus(ports.filter { it.running }.map { it.name })
        } catch (e: Exception) {
            emptyMap()
        }
        return Snapshot(
            sectors, dishes, subs,
            ports.map { p -> rates[p.name]?.let { p.copy(rate = it.first, fullDuplex = it.second) } ?: p }
        )
    }

    /**
     * Compares two snapshots and returns what changed. One sector going down is one event,
     * not one event per subscriber behind it.
     */
    fun diff(prev: Snapshot?, cur: Snapshot, now: Long = System.currentTimeMillis()): List<AlertEvent> {
        if (prev == null) return emptyList()
        val out = mutableListOf<AlertEvent>()

        val prevSectors = prev.sectors.associateBy { it.num }
        val downNow = cur.sectors.filter { it.isDown }.map { it.num }.toSet()
        val downBefore = prev.sectors.filter { it.isDown }.map { it.num }.toSet()

        for (s in cur.sectors) {
            val before = prevSectors[s.num] ?: continue
            val title = "Sector ${s.num}" + if (s.name.isNotBlank() && s.name != "-") " · ${s.name}" else ""
            val affected = cur.subs.values.count { it.second == s.num }
            if (s.isDown && !before.isDown) {
                out += AlertEvent(now, "sector_down", "$title is down", "$affected subscribers affected · ${s.host}")
            } else if (s.isUp && before.isDown) {
                out += AlertEvent(now, "sector_up", "$title is back", "$affected subscribers should reconnect")
            }
        }

        val prevDishes = prev.dishes.associateBy { it.user }
        for (d in cur.dishes) {
            val before = prevDishes[d.user] ?: continue
            val (label, sector) = cur.subs[d.user] ?: (d.user to null)
            if (d.isDown && !before.isDown) {
                // Hidden when the whole sector is down: that is already one alert.
                if (sector == null || sector !in downNow) {
                    out += AlertEvent(now, "dish_down", "$label: dish stopped replying", d.host)
                }
            } else if (d.isUp && before.isDown) {
                if (sector == null || sector !in downBefore) {
                    out += AlertEvent(now, "dish_up", "$label: dish is replying again", d.host)
                }
            }
        }

        val prevPorts = prev.ports.associateBy { it.name }
        for (p in cur.ports) {
            val before = prevPorts[p.name] ?: continue
            if (p.disabled) continue
            if (!p.running && before.running) {
                out += AlertEvent(now, "port_down", "${p.name} lost link", p.comment)
            } else if (p.running && !before.running) {
                out += AlertEvent(now, "port_up", "${p.name} is up again", p.rate)
            } else if (p.running && before.rate.isNotBlank() && p.rate.isNotBlank() && p.rate != before.rate &&
                speedValue(p.rate) < speedValue(before.rate)
            ) {
                out += AlertEvent(now, "port_rate", "${p.name} slowed down", "${before.rate} -> ${p.rate}")
            }
        }
        return out
    }

    /** "1Gbps" -> 1000, "100Mbps" -> 100, "10Gbps" -> 10000 (in Mbps). */
    fun speedValue(rate: String): Int {
        val n = rate.takeWhile { it.isDigit() || it == '.' }.toDoubleOrNull() ?: return 0
        return when {
            rate.contains("G", ignoreCase = true) -> (n * 1000).toInt()
            else -> n.toInt()
        }
    }
}
