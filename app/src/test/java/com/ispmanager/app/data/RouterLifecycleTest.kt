package com.ispmanager.app.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RouterLifecycleTest {
    @Test fun neverMatchAnotherRouterByTunnelAddress() {
        val r=JSONObject().put("serial","46870483C662").put("tunnel_ip","10.99.0.2").put("public_key","old")
        assertFalse(RouterLifecycle.sameRegistration(r,"HH70A4ETEN6","old"))
        assertFalse(RouterLifecycle.sameRegistration(r,"46870483C662","new"))
        assertTrue(RouterLifecycle.sameRegistration(r,"46870483C662","old"))
    }
    @Test fun tunnelNeedsNameAndTag() {
        val w=JSONObject().put("comment","ARAM-TEK")
        for(n in listOf("JOUD-TECH-1","JOUD-TECH-2"))
            assertFalse(RouterLifecycle.owned("/interface/wireguard",w.put("name",n)))
        assertTrue(RouterLifecycle.owned("/interface/wireguard",w.put("name","wg-isp")))
        assertFalse(RouterLifecycle.owned("/interface/wireguard",w.put("comment","private")))
    }
    @Test fun preserveThirdPartyEntries() {
        for(n in listOf("netShare","Hotspot_Validity","pppoe_validity","netcut","aramtek-heartbeat"))
            assertFalse(RouterLifecycle.owned("/system/scheduler",JSONObject().put("name",n).put("on-event","private")))
        assertFalse(RouterLifecycle.owned("/user",JSONObject().put("name","admin").put("group","full")))
        assertFalse(RouterLifecycle.owned("/ip/route",JSONObject().put("comment","ARAM-TEK return").put("gateway","JOUD-TECH-1")))
    }
    @Test fun removalFingerprintDetectsChangedFieldsButNotCounters() {
        val row=JSONObject().put("name","test").put("comment","owned").put("bytes","10")
        val fields=listOf("comment","name")
        val before=RouterLifecycle.fingerprint(row,fields)
        assertEquals(before,RouterLifecycle.fingerprint(row.put("bytes","50"),fields))
        assertNotEquals(before,RouterLifecycle.fingerprint(row.put("comment","changed"),fields))
    }
}
