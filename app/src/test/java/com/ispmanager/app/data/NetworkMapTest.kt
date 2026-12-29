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
    @Test fun acceptsOnlyCanonicalIpv4() {
        assertTrue(mapIpv4("192.168.1.1"))
        assertFalse(mapIpv4("192.168.1.256"))
        assertFalse(mapIpv4("example.org"))
        assertFalse(mapIpv4("192.168.01.1"))
    }
}
