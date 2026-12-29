package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test

class NetworkMapTest {
    private fun tower(id: String, parent: String = MAP_ROOT, sectors: Set<String> = emptySet()) =
        MapTower(id,id,parent,"TX","10.0.0.1","RX","10.0.0.2",sectors=sectors)
    @Test fun rejectsCyclesAndUnknownParents() {
        val ts = listOf(tower("a"), tower("b","a"))
        assertFalse(mapParentAllowed(ts,"a","b"))
        assertFalse(mapParentAllowed(ts,"a","a"))
        assertFalse(mapParentAllowed(ts,"a","missing"))
        assertTrue(mapParentAllowed(ts,"b",MAP_ROOT))
    }
    @Test fun assignmentsAreExclusive() {
        val ts=saveMapTower(listOf(tower("a",sectors=setOf("1|x"))),tower("b",sectors=setOf("1|x")))
        assertTrue(ts.first{it.id=="a"}.sectors.isEmpty())
        assertEquals(setOf("1|x"),ts.first{it.id=="b"}.sectors)
    }
    @Test fun topologyIncludesChainedTowersAndUnassignedSectors() {
        val ts=listOf(tower("a"),tower("b","a",setOf("2|y")))
        val graph=networkMapLayout("root",ts,listOf(MapSector("1|x","one"),MapSector("2|y","two")))
        val byId=graph.nodes.associateBy{it.id}
        assertEquals(9,graph.nodes.size)
        assertEquals("tower:a",byId.getValue("tx:b").parent)
        assertEquals("rx:b",byId.getValue("tower:b").parent)
        assertEquals("tower:b",byId.getValue("sector:2|y").parent)
        assertEquals(MAP_ROOT,byId.getValue("sector:1|x").parent)
    }
    @Test fun receiverNamesAndParentsComeFromExistingRecords() {
        val sectors = listOf(MapSector("2|10.0.0.1","AP2"))
        val rows = mapReceivers(sectors, listOf(DishWatch("*1","10.0.0.9","ali","up","")), emptyList())
        assertEquals("ali",rows.single().name)
        assertTrue(rows.single().up)
        val named = mapReceivers(sectors, listOf(DishWatch("*1","10.0.0.9","ali","up","")),
            listOf(Triple("ali", CommentCodec.encode(PayInfo(name="Ali Dish",sector=2,dishIp="10.0.0.9")),false)))
        assertEquals("Ali Dish",named.single().name)
        assertEquals("2|10.0.0.1",named.single().sectorKey)
        val graph=networkMapLayout("root",emptyList(),sectors,named)
        assertEquals("sector:2|10.0.0.1",graph.nodes.single{it.kind==MapKind.RECEIVER}.parent)
    }
    @Test fun acceptsOnlyCanonicalIpv4() {
        assertTrue(mapIpv4("192.168.1.1"))
        assertFalse(mapIpv4("192.168.1.256"))
        assertFalse(mapIpv4("example.org"))
        assertFalse(mapIpv4("192.168.01.1"))
    }
    @Test fun treeCentersParentAndSupportsCollapse() {
        val layout=networkMapLayout("router",listOf(tower("a"),tower("b","a")),listOf(MapSector("1|x","sector")))
        val byId=layout.nodes.associateBy{it.id}
        val root=byId.getValue(MAP_ROOT)
        assertEquals((byId.getValue("tx:a").x+byId.getValue("sector:1|x").x)/2f,root.x,0.01f)
        layout.nodes.filter{it.parent!=null}.forEach{assertTrue(it.y>byId.getValue(it.parent!!).y)}
        val rows=mapTreeRows(layout,setOf("tower:a"))
        assertEquals(MAP_ROOT,rows.first().node.id)
        assertFalse(rows.any{it.node.id=="tx:b"})
        assertTrue(rows.any{it.node.id=="sector:1|x"})
    }
    @Test fun unknownReachabilityAndConflictingReadingsStayUnknown() {
        val hosts=mapOf("tx:a" to "10.0.0.1","rx:a" to "10.0.0.2")
        val read=DoctorSnmpEvidence(SnmpTarget("TX","10.0.0.1"),SnmpReport(SnmpIdentity("TX","",100),emptyList(),false),1,true,1)
        assertEquals(DoctorReach.UNKNOWN,mapNodeReach("tx:a",emptyMap(),emptySet(),hosts,emptyList()))
        assertEquals(DoctorReach.UP,mapNodeReach("tx:a",emptyMap(),emptySet(),hosts,listOf(read)))
        assertEquals(DoctorReach.UNKNOWN,mapNodeReach("tx:a",mapOf("tx:a" to DoctorReach.DOWN),emptySet(),hosts,listOf(read)))
        assertEquals(DoctorReach.DOWN,mapNodeReach("tower:a",mapOf("rx:a" to DoctorReach.DOWN),setOf("tower:a"),hosts,emptyList()))
    }
    @Test fun mobileTreeFoldsHundredsOfSameLevelReceiversWithoutLosingDevices() {
        val receivers=(1..500).map{n->MapReceiver("r"+n,"Dish "+n,"10.9.${n/250}.${n%250+1}",null)}
        val layout=networkMapLayout("router",emptyList(),emptyList(),receivers)
        val items=mobileMapItems(layout)
        val folder=items.single{it.folderKind==MapKind.RECEIVER}
        assertEquals(500,folder.folderCount)
        assertEquals(MAP_ROOT,folder.displayParent)
        assertEquals(501,layout.nodes.size)
        assertEquals(listOf(MAP_ROOT,folder.id),mobileMapRows(items).map{it.item.id})
        val rows=mobileMapRows(items,openFolders=setOf(folder.id))
        assertEquals(502,rows.size)
        assertEquals(500,rows.count{it.item.node?.kind==MapKind.RECEIVER})
        assertTrue(layout.nodes.filter{it.kind==MapKind.RECEIVER}.all{it.parent==MAP_ROOT})
        assertTrue(rows.last().lastSibling)
    }

    @Test fun searchOpensFoldedAncestorsByNameOrAddress() {
        val sectors=(1..8).map{MapSector("$it|10.0.0.$it","AP $it")}
        val receivers=(1..20).map{MapReceiver("d"+it,"Dish "+it,"192.168.1.$it",sectors.first().key)}
        val layout=networkMapLayout("router",emptyList(),sectors,receivers)
        val items=mobileMapItems(layout)
        val targetId="receiver:d20"
        val hosts=mapNodeHosts("10.0.1.1",emptyList(),sectors,receivers)
        val path=mobileMapRows(items,closedDevices=setOf(MAP_ROOT),query="192.168.1.20",hosts=hosts)
        assertEquals(MAP_ROOT,path.first().item.id)
        assertEquals(targetId,path.last().item.id)
        assertEquals(listOf(MapKind.SECTOR,MapKind.RECEIVER),path.mapNotNull{it.item.folderKind})
        assertEquals("sector:"+sectors.first().key,path.last().item.node?.parent)
        assertEquals(path.map{it.item.id},mobileMapRows(items,query="Dish 20",hosts=hosts).map{it.item.id})
        assertTrue(mobileMapRows(items,query="no such device",hosts=hosts).isEmpty())
    }

    @Test fun mobileTreeRetainsBranchContinuationAndCollapse() {
        val ts=listOf(tower("a"),tower("b"),tower("c","a"))
        val layout=networkMapLayout("router",ts,emptyList())
        val entries=mobileMapItems(layout)
        val rows=mobileMapRows(entries)
        val first=rows.single{it.item.id=="tx:a"}
        val rx=rows.single{it.item.id=="rx:a"}
        assertFalse(first.lastSibling)
        assertEquals(listOf(true),rx.ancestorContinues)
        assertEquals(1,first.depth)
        assertEquals(2,rx.depth)
        val closed=mobileMapRows(entries,closedDevices=setOf("tx:a"))
        assertFalse(closed.any{it.item.id=="rx:a" || it.item.id=="tx:c"})
        assertTrue(closed.any{it.item.id=="tx:b"})
    }

    @Test fun veryWideOverviewNeverShrinksBelowReadableSize() {
        val bounds=mapZoomBounds(360f,650f,90_000f,108f,1f)
        assertTrue(bounds.needsPan)
        assertEquals(1f,bounds.fit,0.001f)
        assertEquals(1f,bounds.minimum,0.001f)
        val largeFont=mapZoomBounds(720f,1300f,90_000f,108f,2f,1.5f)
        assertEquals(3f,largeFont.fit,0.001f)
        assertEquals(3f,largeFont.minimum,0.001f)
        val small=mapZoomBounds(360f,650f,180f,108f,1f)
        assertFalse(small.needsPan)
        assertTrue(small.fit>=small.minimum)
    }
}
