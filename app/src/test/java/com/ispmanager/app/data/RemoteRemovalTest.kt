package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test

class RemoteRemovalTest {
    private val plan=RemovalPlan("DEVICE123","test","192.168.1.1","A".repeat(43)+"=",listOf(
        RemovalItem("/system/scheduler","*1","aramtek-heartbeat"),
        RemovalItem("/interface/wireguard","*2","wg-isp"),
        RemovalItem("/ip/service","*3","www-ssl"),
        RemovalItem("/system/scheduler","*4","aramtek-dns-clients"),
        RemovalItem("/system/scheduler","*5",HotspotScripts.MONITOR),
        RemovalItem("/ip/firewall/filter","*6","ARAM-TEK - Protect DNS UDP")
    ),emptyList(),1)
    @Test fun fixedPlanOnly() {
        val code=RemoteRemoval.source(plan,"router","a".repeat(64))
        assertTrue(code.contains("remove-router"))
        assertFalse(code.contains("remove-account"))
        assertTrue(code.contains("check-certificate=yes"))
        assertFalse(code.contains(":parse"))
        assertFalse(code.contains("remove *3"))
        assertFalse(code.contains("remove *4"))
        assertFalse(code.contains("remove *5"))
        assertFalse(code.contains("remove *6"))
        assertTrue(code.indexOf("serial-number")<code.indexOf("remove *1"))
        assertTrue(code.indexOf("remove-router")<code.indexOf("remove *1"))
        assertTrue(code.indexOf("remove *2")>code.indexOf("remove *1"))
    }
    @Test fun rejectsMalformedIds() {
        val extra=RemovalItem("/ip/route","*42; bad","x")
        assertTrue(runCatching { RemoteRemoval.source(plan.copy(actions=plan.actions+extra),"account","a".repeat(64)) }.isFailure)
    }
}
