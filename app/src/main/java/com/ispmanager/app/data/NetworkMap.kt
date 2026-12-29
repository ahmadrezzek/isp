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
    val entries = mutableListOf(MapNode(MAP_ROOT, rootName, MapKind.ROOT, null, 0f, 0f))
    val valid = towers.distinctBy { it.id }.filter { mapParentAllowed(towers, it.id, it.parent) }
    valid.forEach { t ->
        entries += MapNode("tx:${t.id}", t.txName, MapKind.TX, if (t.parent == MAP_ROOT) MAP_ROOT else "tower:${t.parent}", 0f, 0f)
        entries += MapNode("rx:${t.id}", t.rxName, MapKind.RX, "tx:${t.id}", 0f, 0f)
        entries += MapNode("tower:${t.id}", t.name, MapKind.TOWER, "rx:${t.id}", 0f, 0f)
    }
    sectors.distinctBy { it.key }.sortedBy { it.key }.forEach { s ->
        val tower = valid.firstOrNull { s.key in it.sectors }
        entries += MapNode("sector:${s.key}", s.name, MapKind.SECTOR, tower?.let { "tower:${it.id}" } ?: MAP_ROOT, 0f, 0f)
    }
    val sectorKeys = sectors.map { it.key }.toSet()
    val linkHosts = valid.flatMap { listOf(it.txIp,it.rxIp,it.towerIp) }.toSet()
    receivers.distinctBy { it.key }.filterNot { it.host in linkHosts }.forEach { r ->
        entries += MapNode("receiver:${r.key}", r.name, MapKind.RECEIVER,
            r.sectorKey?.takeIf { it in sectorKeys }?.let { "sector:$it" } ?: MAP_ROOT, 0f, 0f)
    }
    return layoutMapForest(entries)
}

/** Align parents above their own children; separate unrelated roots without fabricating links. */
internal fun layoutMapForest(entries: List<MapNode>): MapLayout {
    val rows = entries.distinctBy { it.id }
    val children = rows.groupBy { it.parent }
    val nodes = mutableListOf<MapNode>()
    val seen = mutableSetOf<String>()
    var leaf = 0
    var depthMax = 0
    fun place(e: MapNode, depth: Int): Float {
        seen.add(e.id)
        depthMax = maxOf(depthMax, depth)
        val xs = children[e.id].orEmpty().filter { it.id !in seen }.map { place(it, depth + 1) }
        val x = if (xs.isEmpty()) 90f + 180f * leaf++ else (xs.first() + xs.last()) / 2f
        nodes += e.copy(x = x, y = 54f + depth * 126f)
        return x
    }
    val ids = rows.map { it.id }.toSet()
    rows.filter { it.parent == null || it.parent !in ids }.forEach { place(it, 0) }
    return MapLayout(nodes, maxOf(180f, leaf * 180f), 108f + depthMax * 126f)
}

internal data class MapTreeRow(val node: MapNode, val depth: Int, val childCount: Int)

/** Preorder for the accessible expandable list. Collapsed descendants are not rendered. */
internal fun mapTreeRows(layout: MapLayout, collapsed: Set<String>): List<MapTreeRow> {
    val children = layout.nodes.groupBy { it.parent }
    val rows = mutableListOf<MapTreeRow>()
    val seen = mutableSetOf<String>()
    val ids = layout.nodes.map { it.id }.toSet()
    fun visit(n: MapNode, depth: Int) {
        if (!seen.add(n.id)) return
        val kids = children[n.id].orEmpty()
        rows += MapTreeRow(n, depth, kids.size)
        if (n.id !in collapsed) kids.forEach { visit(it, depth + 1) }
    }
    layout.nodes.filter { it.parent == null || it.parent !in ids }.forEach { visit(it, 0) }
    return rows
}

/** Display-only folders prevent hundreds of sibling devices from stretching the mobile tree.
 * The original MapNode.parent stays unchanged; folders are never diagnostic/network nodes. */
internal data class MobileMapItem(
    val id:String,val displayParent:String?,val node:MapNode?,
    val folderKind:MapKind?=null,val folderCount:Int=0
)
internal data class MobileMapRow(
    val item:MobileMapItem,val depth:Int,val ancestorContinues:List<Boolean>,
    val lastSibling:Boolean,val childCount:Int,val expanded:Boolean
)

internal fun mobileMapItems(layout:MapLayout):List<MobileMapItem> {
    val nodes=layout.nodes.distinctBy{it.id}
    val byParent=nodes.groupBy{it.parent}
    val folderFor=mutableMapOf<String,String>()
    val folders=mutableListOf<MobileMapItem>()
    nodes.forEach{parent->
        val kids=byParent[parent.id].orEmpty()
        for(kind in listOf(MapKind.SECTOR,MapKind.RECEIVER)){
            val matching=kids.filter{it.kind==kind}
            // Keep small branches visible. Large sibling sets are folded into a display folder.
            val threshold=if(kind==MapKind.RECEIVER)4 else 7
            if(matching.size>=threshold){
                val id="mobile-folder:"+parent.id+":"+kind.name
                folders+=MobileMapItem(id,parent.id,null,kind,matching.size)
                matching.forEach{folderFor[it.id]=id}
            }
        }
    }
    return nodes.map{MobileMapItem(it.id,folderFor[it.id] ?: it.parent,it)}+folders
}

/** Vertical preorder, with branch continuation metadata and on-demand folder expansion.
 * A search exposes matching nodes and their ancestors even if the path was folded. */
internal fun mobileMapRows(items:List<MobileMapItem>,openFolders:Set<String> = emptySet(),
    closedDevices:Set<String> = emptySet(),query:String="",hosts:Map<String,String> = emptyMap()):List<MobileMapRow> {
    val byId=items.associateBy{it.id}
    val byParent=items.groupBy{it.displayParent}
    val term=query.trim()
    val searching=term.isNotEmpty()
    val included=if(searching){
        val ids=mutableSetOf<String>()
        items.filter{e->e.node?.name?.contains(term,ignoreCase=true)==true || hosts[e.id]?.contains(term,ignoreCase=true)==true}.forEach{e->
            var at:String?=e.id
            while(at!=null && ids.add(at))at=byId[at]?.displayParent
        }
        ids
    }else null
    val seen=mutableSetOf<String>()
    val rows=mutableListOf<MobileMapRow>()
    fun visit(e:MobileMapItem,depth:Int,continuations:List<Boolean>,last:Boolean){
        if(!seen.add(e.id))return
        val children=byParent[e.id].orEmpty()
        val visible=children.filter{included==null || it.id in included}
        val open=when{
            searching->true
            e.node==null->e.id in openFolders
            else->e.id !in closedDevices
        }
        rows+=MobileMapRow(e,depth,continuations,last,children.size,open && visible.isNotEmpty())
        if(open)visible.forEachIndexed{i,child->
            visit(child,depth+1,if(depth==0)emptyList() else continuations+!last,i==visible.lastIndex)
        }
    }
    val roots=items.filter{(it.displayParent==null || it.displayParent !in byId) && (included==null || it.id in included)}
    roots.forEachIndexed{i,root->visit(root,0,emptyList(),i==roots.lastIndex)}
    return rows
}

/** The canvas overview may need scrolling, never sub-readable text. */
internal data class MapZoomBounds(val fit:Float,val minimum:Float,val maximum:Float,val needsPan:Boolean)
internal fun mapZoomBounds(viewWidth:Float,viewHeight:Float,layoutWidth:Float,layoutHeight:Float,
    density:Float,fontScale:Float=1f):MapZoomBounds{
    val minimum=density.coerceAtLeast(.1f)*maxOf(1f,fontScale)
    val raw=minOf((viewWidth-24*density).coerceAtLeast(1f)/layoutWidth.coerceAtLeast(1f),
        (viewHeight-24*density).coerceAtLeast(1f)/layoutHeight.coerceAtLeast(1f),minimum*1.4f)
    return MapZoomBounds(maxOf(raw,minimum),minimum,minimum*5f,raw<minimum)
}

internal fun mapNodeHosts(rootHost: String?, towers: List<MapTower>, sectors: List<MapSector>, receivers: List<MapReceiver>): Map<String,String> = buildMap {
    rootHost?.takeIf { mapIpv4(it) }?.let { put(MAP_ROOT, it) }
    towers.forEach { t ->
        put("tx:"+t.id, t.txIp); put("rx:"+t.id, t.rxIp)
        if (t.towerIp.isNotBlank()) put("tower:"+t.id, t.towerIp)
    }
    sectors.forEach { put("sector:"+it.key, it.key.substringAfter('|')) }
    receivers.forEach { put("receiver:"+it.key, it.host) }
}

/** A successful local SNMP response is evidence, but does not conceal conflicting reachability. */
internal fun mapNodeReach(id: String, evidence: Map<String,DoctorReach>, groups: Set<String>,
    nodeHosts: Map<String,String>, snmp: List<DoctorSnmpEvidence>): DoctorReach {
    val key = if (id in groups) "rx:"+id.substringAfter(':') else id
    val reach = evidence[key] ?: DoctorReach.UNKNOWN
    val responded = nodeHosts[key]?.let { host -> snmp.any { it.target.host == host } } == true
    return if (!responded) reach else if (reach == DoctorReach.DOWN) DoctorReach.UNKNOWN else DoctorReach.UP
}
