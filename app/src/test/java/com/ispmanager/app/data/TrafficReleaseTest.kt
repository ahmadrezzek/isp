package com.ispmanager.app.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TrafficReleaseTest {
    @Test fun extensionPreservesUnits() {
        assertEquals("54h",CardCodec.changePeriod("1d","30h",true))
        assertEquals("3d",CardCodec.changePeriod("1d","2",true))
        assertEquals("30d",CardCodec.changePeriod("1d","30",false))
    }
    @Test fun repairPreservesOptOut() {
        val spec=SchedulerSpec("aramtek-traffic","10s","read,write,test","sample")
        val row=JSONObject().put("name",spec.name).put("disabled","true")
        assertTrue(SetupHealth.problems(listOf(spec),listOf(row),"token").isEmpty())
        assertEquals(1,SetupHealth.problems(listOf(spec),emptyList(),"token").size)
    }
    @Test fun checkLegacyTagAndShape() {
        val rule=Addons.specs.getValue(Addons.WHATSAPP).mangle.first()
        val row=JSONObject().put("comment",rule.comment)
        rule.fields.forEach { (k,v) -> row.put(k,v) }
        assertEquals(rule.comment,RouterTags.known(row))
        row.put("comment",RouterTags.rule(rule.comment))
        assertEquals(rule.comment,RouterTags.known(row))
        row.put("action","drop")
        assertNull(RouterTags.known(row))
        assertEquals("ARAM-TEK - Unlimited Speed All",RouterTags.queue("free-all"))
    }
    @Test fun temporaryAccessUsesBothGenerations() {
        val code=TempOpen.sweepSource()
        assertTrue(code.contains(TempOpen.LEGACY))
        assertTrue(code.contains(TempOpen.PREFIX))
        assertTrue(code.contains("free-[uh]-"))
    }
}
