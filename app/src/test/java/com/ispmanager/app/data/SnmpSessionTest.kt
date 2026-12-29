package com.ispmanager.app.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SnmpSessionTest {
    private val report=SnmpReport(SnmpIdentity("radio","",null),emptyList(),false)
    @Test fun rejectsEvidenceFromOldOrOtherLan(){
        val a=DoctorSnmpEvidence(SnmpTarget("radio","10.0.0.1"),report,1000,true,7)
        val b=a.copy(target=SnmpTarget("other","10.0.0.2"),networkHandle=8)
        assertEquals(listOf(a),currentDoctorSnmp(listOf(a,b),2000,7))
        assertTrue(currentDoctorSnmp(listOf(a,b),2000,null).isEmpty())
        assertTrue(currentDoctorSnmp(listOf(a),122000,7).isEmpty())
    }
    @Test fun conflictsMatchAddressNotName(){
        val a=DoctorSnmpEvidence(SnmpTarget("radio","10.0.0.1"),report,1000,true,7)
        assertEquals(setOf("rx"),doctorSnmpConflicts(mapOf("rx" to DoctorReach.DOWN,"tx" to DoctorReach.DOWN),
            mapOf("rx" to "10.0.0.1","tx" to "10.0.0.2"),listOf(a)))
    }
    @Test fun sharedCollectorUsesOnlyRequestedIdentityOids()=runBlocking {
        var calls=0
        val r=collectSnmpReport(false,false,false,{}, {oids,next->
            calls++
            assertFalse(next)
            assertTrue(oids[0].contentEquals(SnmpGet.oids[0]))
            listOf(SnmpValue(oids[0],4,"device".toByteArray()),SnmpValue(oids[1],4,"AP".toByteArray()),SnmpValue(oids[2],0x43,byteArrayOf(100)))
        })
        assertEquals(1,calls)
        assertEquals("AP",r.identity.name)
        assertEquals(100L,r.identity.uptimeTicks)
    }
}
