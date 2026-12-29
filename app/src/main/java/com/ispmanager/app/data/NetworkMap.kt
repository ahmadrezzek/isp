package com.ispmanager.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal const val MAP_ROOT = "root"
internal const val MAX_MAP_TOWERS = 100

internal data class MapSector(val key: String, val name: String, val up: Boolean = false) {
    companion object {
        fun from(s: Sector) = MapSector("${s.num}|${s.host}", s.name.trim().takeUnless { it.isBlank() || it == "-" } ?: "Sector ${s.num}", s.isUp)
    }
}

internal data class MapReceiver(val key: String, val name: String, val host: String, val sectorKey: String?, val up: Boolean = false)

/** Include registered receivers, not PPP sessions. Netwatch is authoritative for reachability. */
internal fun mapReceivers(sectors: List<MapSector>, watches: List<DishWatch>, comments: List<Triple<String,String,Boolean>>): List<MapReceiver> {
    val accounts = comments.associate { (user, comment, _) -> user to CommentCodec.parse(comment) }
    val result = linkedMapOf<String, MapReceiver>()
    fun add(user: String, host: String, up: Boolean) {
        if (host.isBlank() || user.isBlank()) return
        val info = accounts[user]
        val parent = sectors.singleOrNull { it.key.substringBefore('|').toIntOrNull() == info?.sector }
        val key = "$user|$host"
        result[key] = MapReceiver(key, info?.name?.trim()?.takeIf { it.isNotBlank() } ?: user, host, parent?.key, up)
    }
    watches.forEach { add(it.user, it.host, it.isUp) }
    accounts.forEach { (user, info) ->
        if (info.dishIp.isNotBlank() && watches.none { it.user == user && it.host == info.dishIp }) add(user, info.dishIp, false)
    }
    return result.values.sortedBy { it.key }
}

internal data class MapTower(
    val id: String, val name: String, val parent: String,
    val txName: String, val txIp: String, val rxName: String, val rxIp: String,
    val towerIp: String = "", val sectors: Set<String> = emptySet()
)

internal fun mapIpv4(s: String): Boolean {
    val parts = s.split('.')
    return parts.size == 4 && parts.all { p ->
        p.isNotEmpty() && p.length <= 3 && p.all { it in '0'..'9' } &&
            (p.length == 1 || p.first() != '0') && (p.toIntOrNull() ?: -1) in 0..255
    } && s != "0.0.0.0" && s != "255.255.255.255"
}

/** Never allow a tower to become its own ancestor. */
internal fun mapParentAllowed(towers: List<MapTower>, id: String, candidate: String): Boolean {
    val byId = towers.associateBy { it.id }
    var at = candidate
    val seen = mutableSetOf<String>()
    while (at != MAP_ROOT) {
        if (at == id || !seen.add(at)) return false
        at = byId[at]?.parent ?: return false
    }
    return true
}

internal fun saveMapTower(towers: List<MapTower>, tower: MapTower): List<MapTower> {
    require(tower.id != MAP_ROOT && tower.id.isNotBlank())
    require(tower.name.isNotBlank() && tower.txName.isNotBlank() && tower.rxName.isNotBlank())
    require(mapIpv4(tower.txIp) && mapIpv4(tower.rxIp) && tower.txIp != tower.rxIp)
    require(tower.towerIp.isBlank() || mapIpv4(tower.towerIp))
    require(mapParentAllowed(towers, tower.id, tower.parent))
    require(towers.any { it.id == tower.id } || towers.size < MAX_MAP_TOWERS)
    return towers.filterNot { it.id == tower.id }.map { it.copy(sectors = it.sectors - tower.sectors) } + tower
}

/** Local to this phone, account and router; no router configuration or server writes. */
internal class NetworkMapStore(context: Context, routerId: String) {
    private val prefs = context.getSharedPreferences(context.accountFile("network_map_$routerId"), Context.MODE_PRIVATE)
    fun towers(): List<MapTower> = runCatching {
        val rows = JSONArray(prefs.getString("towers", "[]"))
        (0 until rows.length()).map { i ->
            val o = rows.getJSONObject(i)
            val s = o.optJSONArray("sectors") ?: JSONArray()
            MapTower(o.getString("id"), o.getString("name"), o.getString("parent"),
                o.getString("txName"), o.getString("txIp"), o.getString("rxName"), o.getString("rxIp"),
                o.optString("towerIp"), (0 until s.length()).map { s.getString(it) }.toSet())
        }
    }.getOrDefault(emptyList())
    fun save(towers: List<MapTower>) {
        val rows = JSONArray()
        towers.forEach { t ->
            rows.put(JSONObject().put("id", t.id).put("name", t.name).put("parent", t.parent)
                .put("txName", t.txName).put("txIp", t.txIp).put("rxName", t.rxName).put("rxIp", t.rxIp)
                .put("towerIp", t.towerIp).put("sectors", JSONArray(t.sectors.toList())))
        }
        prefs.edit().putString("towers", rows.toString()).apply()
    }
    fun sectors(): List<MapSector> = runCatching {
        val rows = JSONArray(prefs.getString("sectors", "[]"))
        (0 until rows.length()).map { i ->
            val o = rows.getJSONObject(i)
            MapSector(o.getString("key"), o.getString("name"))
        }
    }.getOrDefault(emptyList())
    fun receivers(): List<MapReceiver> = runCatching {
        val rows = JSONArray(prefs.getString("receivers", "[]"))
        (0 until rows.length()).map { i ->
            val o = rows.getJSONObject(i)
            MapReceiver(o.getString("key"), o.getString("name"), o.getString("host"), o.optString("sector").takeIf { it.isNotBlank() })
        }
    }.getOrDefault(emptyList())
    fun cacheReceivers(receivers: List<MapReceiver>) {
        val rows = JSONArray()
        receivers.forEach { rows.put(JSONObject().put("key", it.key).put("name", it.name).put("host", it.host).put("sector", it.sectorKey.orEmpty())) }
        prefs.edit().putString("receivers", rows.toString()).apply()
    }
    fun cacheSectors(sectors: List<MapSector>) {
        val rows = JSONArray()
        sectors.forEach { rows.put(JSONObject().put("key", it.key).put("name", it.name)) }
        prefs.edit().putString("sectors", rows.toString()).apply()
    }
}

internal enum class MapKind { ROOT, TX, RX, TOWER, SECTOR, RECEIVER }
internal data class MapNode(val id: String, val name: String, val kind: MapKind, val parent: String?, val x: Float, val y: Float)
internal data class MapLayout(val nodes: List<MapNode>, val width: Float, val height: Float)

/** Only topology determines placement. Status refreshes never move a node. */
internal fun networkMapLayout(rootName: String, towers: List<MapTower>, sectors: List<MapSector>, receivers: List<MapReceiver> = emptyList()): MapLayout {
    data class Entry(val id: String, val name: String, val kind: MapKind, val parent: String?)
    val entries = mutableListOf(Entry(MAP_ROOT, rootName, MapKind.ROOT, null))
    val valid = towers.distinctBy { it.id }.filter { mapParentAllowed(towers, it.id, it.parent) }
    valid.forEach { t ->
        entries += Entry("tx:${t.id}", t.txName, MapKind.TX, if (t.parent == MAP_ROOT) MAP_ROOT else "tower:${t.parent}")
        entries += Entry("rx:${t.id}", t.rxName, MapKind.RX, "tx:${t.id}")
        entries += Entry("tower:${t.id}", t.name, MapKind.TOWER, "rx:${t.id}")
    }
    sectors.distinctBy { it.key }.sortedBy { it.key }.forEach { s ->
        val tower = valid.firstOrNull { s.key in it.sectors }
        entries += Entry("sector:${s.key}", s.name, MapKind.SECTOR, tower?.let { "tower:${it.id}" } ?: MAP_ROOT)
    }
    val sectorKeys = sectors.map { it.key }.toSet()
    val linkHosts = valid.flatMap { listOf(it.txIp,it.rxIp,it.towerIp) }.toSet()
    receivers.distinctBy { it.key }.filterNot { it.host in linkHosts }.forEach { r ->
        entries += Entry("receiver:${r.key}", r.name, MapKind.RECEIVER,
            r.sectorKey?.takeIf { it in sectorKeys }?.let { "sector:$it" } ?: MAP_ROOT)
    }
    val children = entries.groupBy { it.parent }
    val nodes = mutableListOf<MapNode>()
    var leaf = 0
    var depthMax = 0
    fun place(e: Entry, depth: Int): Float {
        depthMax = maxOf(depthMax, depth)
        val kids = children[e.id].orEmpty()
        val x = if (kids.isEmpty()) 80f + 160f * leaf++ else {
            val xs = kids.map { place(it, depth + 1) }
            (xs.first() + xs.last()) / 2f
        }
        nodes += MapNode(e.id, e.name, e.kind, e.parent, x, 48f + depth * 96f)
        return x
    }
    place(entries.first(), 0)
    return MapLayout(nodes, maxOf(160f, leaf * 160f), 96f + depthMax * 96f)
}
