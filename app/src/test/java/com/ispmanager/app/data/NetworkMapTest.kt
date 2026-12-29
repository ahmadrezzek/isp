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
}
