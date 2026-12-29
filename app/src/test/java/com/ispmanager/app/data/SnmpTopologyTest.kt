package com.ispmanager.app.data
import org.junit.Test
import org.junit.Assert.*

class SnmpTopologyTest {
    private fun row(ip:String,name:String,key:String?,neighbors:List<SnmpNeighbor> = emptyList()) =
        SnmpObservation(SnmpTarget(name,ip),SnmpReport(SnmpIdentity(name,"",null),emptyList(),false,neighbors=neighbors,localChassisKey=key))
    private fun neighbor(name:String,key:String?)=SnmpNeighbor(1,"eth1",name,"eth2","",key)
    @Test fun matchesChassisNotNameAndPreservesCycles() {
        val a=row("10.0.0.1","A","4:aa",listOf(neighbor("other","4:bb")))
        val b=row("10.0.0.2","B","4:bb",listOf(neighbor("A","4:aa")))
        val g=snmpTopology(listOf(a,b))
        assertEquals(2,g.nodes.size)
        assertEquals(2,g.edges.size)
        assertTrue(g.edges.any{it.from==a.target.host && it.to==b.target.host})
        assertEquals(2,snmpTopologyLayout(g).nodes.size)
    }
    @Test fun duplicateNamesAndAmbiguousChassisNeverGuess() {
        val a=row("10.0.0.1","A","4:aa",listOf(neighbor("B",null),neighbor("B","4:bb")))
        val b=row("10.0.0.2","B","4:bb")
        val c=row("10.0.0.3","B","4:bb")
        val g=snmpTopology(listOf(a,b,c))
        assertEquals(2,g.nodes.count{it.responded==null})
        assertTrue(g.edges.none{it.to==b.target.host || it.to==c.target.host})
    }
    @Test fun failedReadsAndUnprobedNeighborsAreDifferent() {
        val a=row("10.0.0.1","A","4:aa",listOf(neighbor("Other","4:cc")))
        val b=SnmpObservation(SnmpTarget("B","10.0.0.2"),null)
        val g=snmpTopology(listOf(a,b))
        assertEquals(false,g.nodes.single{it.id==b.target.host}.responded)
        assertNull(g.nodes.single{it.id=="chassis:4:cc"}.responded)
    }
    @Test fun treeSeparatesUnconnectedRootsAndRetainsCrossLinks() {
        val a=row("10.0.0.1","A","4:aa",listOf(neighbor("B","4:bb"),neighbor("C","4:cc")))
        val b=row("10.0.0.2","B","4:bb",listOf(neighbor("C","4:cc")))
        val c=row("10.0.0.3","C","4:cc")
        val d=row("10.0.0.4","D","4:dd")
        val graph=snmpTopology(listOf(a,b,c,d))
        val layout=snmpTopologyLayout(graph)
        assertEquals(2,layout.nodes.count{it.parent==null})
        assertEquals(a.target.host,layout.nodes.single{it.id==c.target.host}.parent)
        assertEquals(listOf(b.target.host to c.target.host),snmpCrossLinks(graph,layout))
    }
}
