package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test

class MonitorReliabilityTest {
    private fun snapshot(users:List<String>)=Snapshot(emptyList(),emptyList(),
        users.associateWith { it to null },emptyList(),users)
    private fun sector(status:String,host:String="10.0.0.2")=
        Sector("*1",host,1,"AP","","","",null,10,"10s",status,"","")
    @Test fun unknownOrChangedWatchIsNotAnOutage(){
        val base=snapshot(emptyList()).copy(sectors=listOf(sector("up")))
        val down=base.copy(sectors=listOf(sector("down")))
        assertEquals(listOf("sector_down"),Monitor.diff(base,down).map{it.kind})
        assertTrue(Monitor.diff(base.copy(sectors=listOf(sector("unknown"))),down).isEmpty())
        assertTrue(Monitor.diff(base.copy(sectors=listOf(sector("disabled"))),down).isEmpty())
        assertTrue(Monitor.diff(base,base.copy(sectors=listOf(sector("down","10.0.0.3")))).isEmpty())
        assertEquals(listOf("sector_up"),Monitor.diff(down,base).map{it.kind})
    }
    @Test fun massDropCountsUniqueStillEnabledAccounts(){
        val users=(1..20).map{"u$it"}
        val base=snapshot(users)
        val duplicates=base.copy(activeNames=users+users)
        assertTrue(Monitor.diff(duplicates,base).isEmpty())
        val lost=base.copy(activeNames=users.take(10))
        assertEquals(listOf("mass_drop"),Monitor.diff(base,lost).map{it.kind})
        assertTrue(Monitor.diff(base,lost.copy(disabledUsers=users.drop(10).toSet())).isEmpty())
        assertTrue(Monitor.diff(base,lost.copy(activeKnown=false)).isEmpty())
    }
    @Test fun failedReadsAreNotNewDuplicateOrDhcpEvents(){
        val base=snapshot(listOf("a"))
        val cur=base.copy(activeNames=listOf("a","a"),rogueDhcp=listOf(RogueDhcp("ether1","AA","")))
        assertEquals(setOf("dup_session","rogue_dhcp"),Monitor.diff(base,cur).map{it.kind}.toSet())
        assertTrue(Monitor.diff(base.copy(activeKnown=false,rogueKnown=false),cur).isEmpty())
    }
    @Test fun invalidRateIsNotARealDegradation(){
        val base=snapshot(emptyList()).copy(ports=listOf(Port("ether1","ether",true,false,"","1Gbps")))
        assertEquals(1000,Monitor.speedValue("1Gbps"))
        assertEquals(2500,Monitor.speedValue("2.5Gbps"))
        assertEquals(100,Monitor.speedValue("100Mbps"))
        assertTrue(Monitor.diff(base,base.copy(ports=listOf(base.ports.single().copy(rate="unknown")))).isEmpty())
        assertEquals(listOf("port_rate"),Monitor.diff(base,base.copy(ports=listOf(base.ports.single().copy(rate="100Mbps")))).map{it.kind})
    }
}
