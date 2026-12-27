package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test

class RadioInventoryTest {
    private fun row(ip:String,mac:String="00:15:6D:01:02:03")=RouterDevice(ip,mac,"bridge","radio","reachable")
    @Test fun independentOfSubscribers(){
        val ip="192.168.48.9"
        assertEquals(listOf(ip),radioRows("192.168.48.1/24",listOf(row(ip),row("192.168.49.1")),emptyList()).map{it.ip})
        val sector=Sector("1",ip,1,"sector","","","UBNT",null,0,"","up","","")
        val list=radioRows("192.168.48.1/24",listOf(row(ip),row("192.168.49.1")),listOf(sector))
        assertEquals(listOf(ip),list.map{it.ip})
        assertTrue(list.single().registered)
        assertTrue(radioRows(ip+"/32",listOf(row(ip),row(ip,"00:00:00:00:00:02")),listOf(sector)).isEmpty())
    }
    @Test fun badRanges(){
        listOf("192.168.48.1","1.2.3.4/33","1.2.3.999/24","1..2.3/24").forEach{assertFalse(validRadioRange(it))}
    }

    @org.junit.Test fun onlyPickedRadiosResolveToAnAddress(){
        val picked=setOf("192.168.48.10")
        org.junit.Assert.assertEquals("192.168.48.10",radioHost(radioKey("192.168.48.10"),picked))
        org.junit.Assert.assertNull(radioHost(radioKey("192.168.48.11"),picked))
        org.junit.Assert.assertNull(radioHost("192.168.48.10",picked)) // a subscriber user name is not a radio key
        org.junit.Assert.assertNull(radioHost(radioKey("router.lan"),setOf("router.lan")))
    }
}
